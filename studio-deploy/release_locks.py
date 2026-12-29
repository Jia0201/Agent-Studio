"""Offline npm/PyPI inputs for review, including dev and platform-specific packages.

Python 3.11+. This inventory describes lock files, not the contents of a build or image.
Older guest launchers supply direct pins only. Never execute their Dockerfile.
"""
import argparse
import csv
import json
import re
import sys
import tomllib
from collections import Counter, defaultdict
from collections.abc import Callable, Iterator
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
GUEST = "studio-sandbox/guest-launcher"
DOCKERFILE = "studio-sandbox/Dockerfile.program"
DIRECT = {DOCKERFILE, f"{GUEST}/requirements.txt"}
VERSION = {"npm": r"\d+\.\d+\.\d+(?:[-+][\w.-]+)?", "PyPI": r"\d+(?:\.\d+)*(?:\.post\d+)?"}
INTEGRITY = {"npm": r"sha512-[A-Za-z0-9+/]{86}==", "PyPI": r"sha256:[0-9a-f]{64}"}
Coordinate = tuple[str, str, str]
Inventory = dict[Coordinate, set[str]]
# Artifact names are scoped to one package version. pip's hash list has no filenames.
Entry = tuple[str, str, dict[str, str]]
Reader = Callable[[str], Iterator[Entry]]


def require(condition: object, message: str) -> None:
    if not condition:
        raise ValueError(message)


def npm(text: str) -> Iterator[Entry]:
    def unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
        result = dict(pairs)
        require(len(result) == len(pairs), "duplicate npm key")
        return result

    lock = json.loads(text, object_pairs_hook=unique)
    require(lock["lockfileVersion"] == 3, "expected npm lockfile v3")
    packages = lock["packages"]
    for group in ("dependencies", "devDependencies"):
        for name in packages[""].get(group, {}):
            require(f"node_modules/{name}" in packages, "missing direct npm dependency")
    for path, package in packages.items():
        if path == "":
            continue
        require(path.startswith("node_modules/"), "unexpected npm package path")
        name = package.get("name", path.rsplit("node_modules/", 1)[-1])
        yield name, package["version"], {"tarball": package["integrity"]}


def pnpm(text: str) -> Iterator[Entry]:
    """Read the repository's generated pnpm v9 subset, reject unknown resolutions."""
    require(text.startswith("lockfileVersion: '9.0'\n"), "expected pnpm lockfile v9")
    _, body = text.split("\npackages:\n")
    packages, snapshots = body.split("\nsnapshots:\n")
    seen = set()
    prefix, *blocks = re.split(r"(?m)^  (?=\S)", packages)
    require(not prefix.strip(), "unknown pnpm packages syntax")
    for block in blocks:
        key, resolution, *_ = block.splitlines()
        require(key.endswith(":"), "invalid pnpm package key")
        key = key[:-1].strip("'")
        require(key not in seen, "duplicate pnpm package")
        seen.add(key)
        if key == "@agent-studio/contracts@file:../studio-contracts":
            require(resolution == "    resolution: {directory: ../studio-contracts, type: directory}",
                    "unexpected local contract resolution")
            continue
        match = re.fullmatch(r"    resolution: \{integrity: ([^}]+)\}", resolution)
        if not match:
            raise ValueError("unsupported pnpm resolution")
        name, version = key.rsplit("@", 1)
        yield name, version, {"tarball": match[1]}
    # Peer and patch suffixes create multiple snapshots of the same registry package.
    keys = re.findall(r"(?m)^  (\S+):(?: \{\})?$", snapshots)
    require(len(seen) == packages.count("    resolution:") and
            seen == {key.split("(", 1)[0].strip("'") for key in keys},
            "incomplete pnpm packages or snapshots")


def uv(text: str) -> Iterator[Entry]:
    lock = tomllib.loads(text)
    require(lock["version"] == 1, "expected uv lockfile v1")
    for package in lock["package"]:
        if package["source"] == {"virtual": "."} and package["name"] == "agent-studio-sandbox":
            continue
        require("registry" in package["source"], "unsupported uv source")
        artifacts = list(package.get("wheels", []))
        if "sdist" in package:
            artifacts.append(package["sdist"])
        require(artifacts, "missing uv artifacts")
        for artifact in artifacts:
            filename = urlsplit(artifact["url"]).path.rsplit("/", 1)[-1]
            require(filename, "missing uv filename")
            yield package["name"], package["version"], {filename: artifact["hash"]}


def requirements(text: str, *, locked: bool = True) -> Iterator[Entry]:
    for line in text.replace("\\\n", " ").splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        pin, *hashes = line.split()
        name, version = pin.split("==")
        require(bool(hashes) == locked and all(re.fullmatch("--hash=" + INTEGRITY["PyPI"], h)
                                              for h in hashes), "invalid requirements hashes")
        yield re.sub(r"[-_.]+", "-", name.lower()), version, {}


def legacy_node(text: str) -> Iterator[Entry]:
    commands = re.findall(r"(?m)^RUN npm install (.+)$", text)
    require(len(commands) == 1, "expected a guest npm lock or one pinned npm install")
    for token in commands[0].split():
        if token in {"--ignore-scripts", "--no-audit", "--no-fund", "--omit=dev"}:
            continue
        name, version = token.rsplit("@", 1)
        yield name, version, {}


def read(root: Path, path: str, parser: Reader) -> list[Entry]:
    source = root / path
    require(source.resolve().is_relative_to(root.resolve()), f"{path}: outside project")
    try:
        entries = list(parser(source.read_text(encoding="utf-8")))
    except (KeyError, TypeError, ValueError, AttributeError, OSError):
        raise ValueError(f"{path}: missing, malformed or unsupported input") from None
    require(entries, f"{path}: no third-party packages")
    return entries


def collect(root: Path) -> Inventory:
    inputs: list[tuple[str, str, Reader]] = [
        ("npm", "studio-web/pnpm-lock.yaml", pnpm),
        ("npm", "studio-mobile/pnpm-lock.yaml", pnpm),
        ("npm", "studio-contracts/package-lock.json", npm),
        ("npm", "studio-agent-java/pi-native/package-lock.json", npm),
        ("PyPI", "studio-sandbox/uv.lock", uv),
    ]
    direct = f"{GUEST}/requirements.txt"
    if any((root / GUEST / name).exists()
           for name in ("package.json", "package-lock.json", "requirements.lock")):
        inputs += [("npm", f"{GUEST}/package-lock.json", npm),
                   ("PyPI", f"{GUEST}/requirements.lock", requirements)]
        pins = read(root, direct, lambda text: requirements(text, locked=False))
    else:
        inputs += [("npm", DOCKERFILE, legacy_node),
                   ("PyPI", direct, lambda text: requirements(text, locked=False))]
        pins = []

    inventory: Inventory = defaultdict(set)
    checksums: dict[tuple[Coordinate, str], tuple[str, str]] = {}
    for ecosystem, source, parser in inputs:
        for name, version, digests in read(root, source, parser):
            require(isinstance(name, str) and re.fullmatch(r"(?:@[\w.-]+/)?[\w.-]+", name, re.ASCII)
                    and isinstance(version, str) and re.fullmatch(VERSION[ecosystem], version, re.ASCII),
                    f"{source}: invalid package coordinate")
            key = (ecosystem, name, version)
            for artifact, digest in digests.items():
                require(isinstance(digest, str) and re.fullmatch(INTEGRITY[ecosystem], digest),
                        f"{source}: invalid integrity for {name}@{version}")
                previous, origin = checksums.setdefault((key, artifact), (digest, source))
                require(previous == digest,
                        f"integrity conflict: {name}@{version} in {origin} and {source}")
            inventory[key].add(source)
    for name, version, _ in pins:
        require(f"{GUEST}/requirements.lock" in inventory.get(("PyPI", name, version), ()),
                f"{direct}: guest direct dependency missing from lock")
    return inventory


def write_tsv(inventory: Inventory, output: Path) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    temp = NamedTemporaryFile("w", dir=output.parent, newline="", encoding="utf-8", delete=False)
    try:
        with temp:
            writer = csv.writer(temp, delimiter="\t", lineterminator="\n")
            writer.writerow(("ecosystem", "name", "version", "modules", "inputs", "coverage"))
            for key, paths in sorted(inventory.items()):
                modules = {GUEST if path == DOCKERFILE else path.rsplit("/", 1)[0] for path in paths}
                coverage = {"direct-only" if path in DIRECT else "lock" for path in paths}
                writer.writerow((*key, ",".join(sorted(modules)), ",".join(sorted(paths)),
                                 ",".join(sorted(coverage))))
        Path(temp.name).replace(output)
    finally:
        Path(temp.name).unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="output/locks.tsv")
    output = parser.parse_args().output
    try:
        require(output.suffix == ".tsv" and output.resolve().is_relative_to(ROOT / "output"),
                "choose a .tsv file under output/")
        inventory = collect(ROOT)
        write_tsv(inventory, output)
    except (ValueError, OSError) as error:
        print(error, file=sys.stderr)
        return 1
    if any(paths & DIRECT for paths in inventory.values()):
        print("warning: guest-launcher direct pins only, transitive versions unknown", file=sys.stderr)
    counts = Counter(key[0] for key in inventory)
    print(f"lock inputs only, not build artifacts: npm={counts['npm']} PyPI={counts['PyPI']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
