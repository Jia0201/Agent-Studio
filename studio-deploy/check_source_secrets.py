"""Local publication guard. Report only relative paths, rule IDs and line numbers."""
import argparse
import hashlib
import ipaddress
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
RULES = {
    "public-infrastructure": rb"\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?=:[0-9]{2,5}\b)",
    "private-key": rb"-----BEGIN (?:[A-Z0-9]+ )*PRIVATE KEY-----",
    "provider-token": rb"\b(?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{23,}|AIza[A-Za-z0-9_-]{35}|AKIA[A-Z0-9]{16}|gh[pousr]_[A-Za-z0-9_]{32,}|github_pat_[A-Za-z0-9_]{60,})",
    "url-password": rb"(?i)\b(?:https?|mysql|postgres(?:ql)?|redis|amqps?)://[a-z0-9_-]{1,64}:[^\s\x22'@/$<>]{5,}@",
    "literal-credential": rb"""(?i)(?<![a-z0-9_-])(?:api[_-]?key|password|client[_-]?secret|secret[_-]?key|encryptionKey|access[_-]?token|(?-i:[A-Z][A-Z_0-9]*_(?:PASSWORD|SECRET|API_KEY|TOKEN)))["']?\s*[:=]\s*["']([a-z\d+._=/~-]{10,})["']""",
    "bearer-token": rb"(?i)\bbearer [A-Za-z0-9._~-]{24,}",
    "inline-env-secret": rb"""(?m)^[ \t]*(?:export[ \t]+)?[A-Z0-9_]*(?:PASSWORD|SECRET|API_KEY|ACCESS_TOKEN|PRIVATE_KEY|AUTH_TOKEN)[ \t]*=[ \t]*["']?[^\s"'$#]{6,}["']?[ \t]*(?:#[^\r\n]*)?\r?$""",
    "studio-access-token": rb"\basv2_[A-Za-z0-9_-]{36,}",
}
REVIEWED = frozenset(
    (ROOT / "studio-deploy/reviewed-fixtures.sha256").read_text().splitlines()
)
CHECKS = {name: re.compile(pattern) for name, pattern in RULES.items()}


def findings(content, relative=""):
    for name, pattern in CHECKS.items():
        for match in pattern.finditer(content):
            if name == "public-infrastructure":
                try:
                    if not ipaddress.ip_address(match.group().decode()).is_global:
                        continue
                except ValueError:
                    continue
            if relative and synthetic_fixture(relative, name, match.group()):
                continue
            yield name, content.count(b"\n", 0, match.start()) + 1


def synthetic_fixture(relative, rule, literal):
    # Only a previously reviewed literal in the same test file qualifies.
    if not any(part in f"/{relative}/" for part in ("/tests/", "/test/", "/__tests__/", "/fixtures/")):
        return False
    fingerprint = hashlib.sha256(relative.encode() + b"\0" + rule.encode() + b"\0" + literal).hexdigest()
    return fingerprint in REVIEWED


def candidates(include_dist):
    paths = subprocess.check_output(
        ["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"], cwd=ROOT
    ).decode().split("\0")
    files = {ROOT / p for p in paths if p}
    if include_dist:
        for service in ("studio-web", "studio-mobile"):
            files.update((ROOT / service / "dist").rglob("*"))
    return sorted(p for p in files if p.is_file() and not p.is_symlink() and ROOT in p.resolve().parents)


def private_file(path):
    """Check the name before opening a potential personal credential file."""
    name = path.name.lower()
    return (
        name.endswith((".pem", ".p12", ".key", ".pfx", ".jks", ".keystore", ".env.local", ".env.private"))
        or name.startswith(".env.") and not name.endswith((".example", ".sample", ".template"))
        or name in {
            ".env", "connections.json", "workbench-account.json", "accounts.json", "service-identity.json",
            "resource-key", "platform-resource-key", "web-identity.json", "official-integration.json",
            "preview-runtime-identity.json", "preview-isolated-integration.json", "preview-native-integration.json",
            "preview-sandbox.env",
            "principals.json", "id_ed25519", "id_rsa", "id_ecdsa", ".netrc", ".my.cnf", ".pgpass",
        }
    )


def staged_paths(root):
    """Scan precisely the new blobs being committed, including partially staged files."""
    names = subprocess.check_output(
        ["git", "diff", "--cached", "--no-renames", "--diff-filter=ACMT", "--name-only", "-z"],
        cwd=root,
    )
    return (Path(name) for name in names.decode().split("\0") if name)


def scan(root, paths, *, staged=False):
    checked = count = binary = 0
    for rel in paths:
        if private_file(rel):
            print(rel, "private-file")
            count += 1
            continue
        if staged:
            data = subprocess.check_output(["git", "cat-file", "blob", ":" + rel.as_posix()], cwd=root)
        else:
            data = (root / rel).read_bytes()
        if b"\0" in data[:8192]:
            binary += 1
            continue
        checked += 1
        for rule, line in findings(data, rel.as_posix()):
            print(f"{rel}:{line}", rule)
            count += 1
    print(f"text={checked} binary_skipped={binary} findings={count}")
    return int(count != 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    scope = parser.add_mutually_exclusive_group()
    scope.add_argument("--include-dist", action="store_true")
    scope.add_argument("--staged", action="store_true", help="Check added or changed Git index blobs only")
    args = parser.parse_args()
    if args.staged:
        return scan(ROOT, staged_paths(ROOT), staged=True)
    return scan(ROOT, (p.relative_to(ROOT) for p in candidates(args.include_dist)))


if __name__ == "__main__":
    raise SystemExit(main())
