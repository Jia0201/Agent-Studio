"""Check a clean checkout and optionally export its committed source without Git history.

    python3 studio-deploy/release_source.py --ref HEAD
    python3 studio-deploy/release_source.py --ref HEAD --output output/ai-studio-source.zip

For a tag or commit ID, first check out that revision. This does not audit earlier commits,
third-party licenses or build artifacts. It never modifies the index or publishes remotely.
"""

import argparse
import hashlib
import io
import os
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
from tempfile import TemporaryDirectory
import unicodedata
import zipfile

import check_source_secrets as guard


ROOT = Path(__file__).resolve().parents[1]
REQUIRED = {"LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md", "README.md", "pom.xml"}
# Reproducible single-frame fixture documented in THIRD_PARTY_NOTICES.md.
VIDEO = "studio-platform-java/src/test/resources/media/video.mp4"
VIDEO_SHA256 = "791e5d0f310cb14358687f29527ef99a2fb4982634aa8f3cf4a784b76feac882"
PRIVATE = {
    ".git", ".gitmodules", ".local", ".ssh", ".aws", ".gnupg", ".idea", ".ds_store",
    "output", "target", "dist", "build", "node_modules", "__pycache__", ".venv",
    "runtime-data", "model-pins", ".npmrc", ".pypirc", "credentials.json", ".git-credentials",
    ".kube", ".docker", ".azure", ".config", "secrets.json", "secrets.yaml", "secrets.yml",
}
RESERVED = re.compile(r"(?:con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?")
HOME = re.compile(
    rb"(?:file://|(?<![\w./}\]-]))(?:/(?:users|home)/|[/]root/(?!\.m2\b)"
    rb"|[a-z]:[\\/]+(?:users|documents and settings)[\\/]+)"
    rb"""[^\\/\s'"<>]+""", re.I,
)
ENV_TEMPLATE = re.compile(
    r"studio-[\w-]+/config/(?:[\w-]+/)?(?:development|test|production)\.env"
    r"|studio-observability/integrations/java/otel-javaagent\.env"
)


def git(*args: str, data: bytes | None = None) -> bytes:
    env = {k: os.environ[k] for k in ("PATH", "SYSTEMROOT") if k in os.environ}
    env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1",
               GIT_CEILING_DIRECTORIES=str(ROOT.resolve().parent))
    return subprocess.check_output(
        ["git", "--no-optional-locks", "--no-replace-objects", *args], cwd=ROOT,
        input=data, env=env, stderr=subprocess.DEVNULL, timeout=60,
    )


def require_clean(commit: bytes) -> None:
    if git("rev-parse", "--verify", "HEAD") != commit:
        raise ValueError("Check out the requested commit as HEAD first")
    if git("status", "--porcelain=v1", "-z", "--untracked-files=all", "--ignore-submodules=none"):
        raise ValueError("A clean checkout is required, including the index and untracked files")


def check_path(name: str, seen: set[str]) -> None:
    parts = unicodedata.normalize("NFC", name).casefold().split("/")
    if (re.search(r'[\x00-\x1f\x7f\\:*?"<>|]', name)
            or parts[0] in {"home", "users", "root"}
            or (parts[-1].endswith(".env") and not ENV_TEMPLATE.fullmatch(name))
            or any(not p or p.endswith((" ", ".")) or p in PRIVATE or RESERVED.fullmatch(p)
                   or guard.private_file(PurePosixPath(p)) for p in parts)
            or HOME.search(name.encode()) or next(guard.findings(name.encode()), None)):
        raise ValueError("Unsafe or private archive path")
    key = "/".join(parts)
    parents = {"/".join(parts[:i]) for i in range(1, len(parts))}
    if key in seen or key + "/" in seen or parents & seen:
        raise ValueError("Conflicting archive paths")
    seen.add(key)
    seen.update(parent + "/" for parent in parents)


def check_content(name: str, data: bytes) -> None:
    if name == VIDEO:
        if hashlib.sha256(data).hexdigest() != VIDEO_SHA256:
            raise ValueError(f"{name}: changed binary fixture")
        return
    try:
        data.decode("utf-8")
    except UnicodeDecodeError:
        raise ValueError(f"{name}: unreviewed binary") from None
    if re.search(rb"[\x00-\x08\x0b\x0e-\x1f\x7f]", data):
        raise ValueError(f"{name}: unreviewed binary")
    if data.startswith(b"version https://git-lfs.github.com/spec/"):
        raise ValueError(f"{name}: unreviewed Git LFS pointer")
    if match := HOME.search(data):
        line = data.count(b"\n", 0, match.start()) + 1
        raise ValueError(f"{name}:{line} personal-directory")
    if finding := next(guard.findings(data, name), None):
        rule, line = finding
        raise ValueError(f"{name}:{line} {rule}")


def tree_files(tree: str) -> list[tuple[str, int, bytes, int]]:
    seen: set[str] = set()
    files = []
    size = 0
    for entry in git("ls-tree", "-lr", "-z", "--full-tree", tree).split(b"\0"):
        if not entry:
            continue
        info, raw_name = entry.split(b"\t", 1)
        mode, kind, oid, length = info.split()
        if kind != b"blob" or mode not in (b"100644", b"100755"):
            raise ValueError("Only regular files may be released")
        name = raw_name.decode("utf-8")
        check_path(name, seen)
        size += int(length)
        if len(files) >= 50000 or int(length) > 16 << 20 or size > 256 << 20:
            raise ValueError("Source snapshot exceeds review limits")
        files.append((name, int(mode, 8), oid, int(length)))
    return files


def check_notices(archive: zipfile.ZipFile) -> None:
    """Verify release inputs from this ZIP, never from the working copy."""
    names = set(archive.namelist())

    def required(name: str) -> bytes:
        if name not in names or not (data := archive.read(name)).strip():
            raise ValueError("Missing or empty required source or license file")
        return data

    for name in REQUIRED | {VIDEO}:
        required(name)
    notices = archive.read("THIRD_PARTY_NOTICES.md").decode()
    if VIDEO not in notices:
        raise ValueError("Missing required video notice")
    for name in re.findall(r"\]\((?:\./)?([^:)\s]+\.(?:txt|tsv))\)", notices):
        data = required(name)
        if PurePosixPath(name).name != "sources.tsv":
            continue
        header, *rows = data.decode().splitlines()
        if header != "file\tsha256\tsource" or not rows:
            raise ValueError(f"{name}: invalid license table")
        seen = set()
        for line, row in enumerate(rows, 2):
            fields = row.split("\t")
            if len(fields) != 3 or not all(fields) or fields[0] in seen:
                raise ValueError(f"{name}:{line} invalid license row")
            filename, digest, _ = fields
            seen.add(filename)
            if not re.fullmatch(r"[\w.-]+\.txt", filename):
                raise ValueError(f"{name}:{line} invalid license filename")
            path = PurePosixPath(name).parent / "licenses" / filename
            if hashlib.sha256(required(str(path))).hexdigest() != digest:
                raise ValueError(f"{name}:{line} license SHA-256 mismatch")


def export(revision: str, destination: Path | None) -> str:
    commit = git("rev-parse", "--verify", "--end-of-options", revision + "^{commit}")
    require_clean(commit)
    tree = git("rev-parse", "--verify", commit.decode().strip() + "^{tree}").decode().strip()
    files = tree_files(tree)
    # Read original blobs, bypassing export-ignore, export-subst and checkout filters.
    objects = io.BytesIO(git("cat-file", "--batch", data=b"".join(f[2] + b"\n" for f in files)))
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as archive:
        for name, mode, oid, size in files:
            if objects.readline().split() != [oid, b"blob", str(size).encode()]:
                raise ValueError("Git object metadata mismatch")
            content = objects.read(size)
            if objects.read(1) != b"\n":
                raise ValueError("Incomplete Git object")
            check_content(name, content)
            item = zipfile.ZipInfo(name)  # Fixed timestamp, no comments or Git metadata.
            item.create_system = 3
            item.external_attr = mode << 16
            archive.writestr(item, content, compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(output) as archive:
        check_notices(archive)
    require_clean(commit)
    if destination is not None:
        parts = destination.resolve().parts
        if destination.suffix.lower() != ".zip" or any(p.casefold() == ".git" for p in parts):
            raise ValueError("Choose a ZIP output outside Git metadata")
        destination.parent.mkdir(parents=True, exist_ok=True)
        # Publish atomically and never replace a previous artifact.
        with TemporaryDirectory(dir=destination.parent) as temp:
            path = Path(temp) / "snapshot.zip"
            path.write_bytes(output.getbuffer())
            os.link(path, destination)
    digest = hashlib.sha256(output.getbuffer()).hexdigest()
    action = "exported" if destination else "checked"
    return f"{action} files={len(files)} reviewed_binary=1 findings=0 sha256={digest}"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--ref", required=True, help="Reviewed commit, tag or HEAD matching this checkout")
    parser.add_argument("--output", type=Path, help="New ZIP file. Omit to check only")
    args = parser.parse_args()
    try:
        print(export(args.ref, args.output))
    except FileExistsError:
        print("Release blocked: output already exists", file=sys.stderr)
    except (OSError, UnicodeError, subprocess.SubprocessError, zipfile.BadZipFile):
        print("Release blocked: check Git revision, UTF-8 paths and output permissions", file=sys.stderr)
    except ValueError as error:
        print(f"Release blocked: {error}", file=sys.stderr)
    else:
        return 0
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
