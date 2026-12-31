"""Check a packaged runtime against its reviewed inputs and assemble offline notices."""

import argparse
import csv
import hashlib
import json
import re
import shutil
import tempfile
from pathlib import Path
from zipfile import ZipFile

HERE = Path(__file__).resolve().parent
MODULE = HERE.parent
ROOT = MODULE.parent
CONTRACTS = "studio-contracts-0.1.0.jar"
LICENSE = re.compile(r"(?:licen[sc]es?|copying|copyright)(?:[.-].*)?", re.I)


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def check_file(path: Path, expected: str) -> None:
    if path.is_symlink() or not path.is_file() or digest(path) != expected:
        raise ValueError(f"Missing or changed distribution input: {path.name}")


def read_table(path: Path) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", newline="") as table:
        rows = list(csv.DictReader(table, delimiter="\t"))
    if not rows:
        raise ValueError(f"Empty table: {path.name}")
    return rows


def check_java(libs: Path, materials: set[str]) -> int:
    records = read_table(HERE / "java.tsv")
    expected = {Path(row["maven_path"]).name for row in records}
    if len(records) != len(expected):
        raise ValueError("Duplicate Maven file name")
    actual = {path.name for path in libs.iterdir() if path.suffix.lower() == ".jar"}
    if diff := actual ^ (expected | {CONTRACTS}):
        raise ValueError(f"Runtime JAR set differs from java.tsv: {sorted(diff)}")
    for row in records:
        path = libs / Path(row["maven_path"]).name
        check_file(path, row["sha256"])
        for item in row["license"].split(","):
            if item.startswith("jar:"):
                with ZipFile(path) as jar:
                    if not jar.read(item[4:]).strip():
                        raise ValueError(f"Empty license in {path.name}")
            elif item != "Apache-2.0" and item not in materials:
                raise ValueError(f"Missing license reference for {path.name}")
    return len(records)


def installed_modules(root: Path) -> set[Path]:
    result = set()
    modules = root / "node_modules"
    if modules.is_symlink():
        raise ValueError("Unexpected node_modules symlink")
    if modules.is_dir():
        for child in modules.iterdir():
            if child.name.startswith("."):
                continue
            if child.is_symlink():
                raise ValueError("Unexpected linked dependency")
            for package in child.iterdir() if child.name.startswith("@") else [child]:
                if package.is_symlink() or not (package / "package.json").is_file():
                    raise ValueError(f"Invalid installed package: {package.name}")
                result.add(package)
                result.update(installed_modules(package))
    return result


def npm_license(path: Path, name: str, license_id: str, materials: set[str]) -> str:
    names = sorted(item.name for item in path.iterdir()
                   if LICENSE.fullmatch(item.name) and item.is_file() and item.stat().st_size)
    if names:
        return ",".join(f"package:{item}" for item in names)
    if license_id == "Apache-2.0":
        return "Apache-2.0"
    fallback = "pi" if name.startswith("@earendil-works/pi-") else {
        "data-uri-to-buffer": "data-uri-to-buffer",
        "proxy-agent-negotiate": "proxy-agents",
    }.get(name)
    if license_id != "MIT" or not fallback or fallback not in materials:
        raise ValueError(f"Missing license for {name}")
    return fallback


def check_npm(sdk: Path, materials: set[str]) -> list[str]:
    packages = json.loads((sdk / "package-lock.json").read_text(encoding="utf-8"))["packages"]
    installed = {path.relative_to(sdk).as_posix() for path in installed_modules(sdk)}
    if not installed or installed != set(packages) - {""}:
        raise ValueError("Installed Pi dependencies differ from package-lock.json")
    result = []
    for rel in sorted(installed):
        path = sdk / rel
        lock = packages[rel]
        info = json.loads((path / "package.json").read_text(encoding="utf-8"))
        name = rel.split("node_modules/")[-1]
        if (name != info["name"] or lock["version"] != info["version"]
                or not lock.get("integrity") or lock["license"] != info.get("license")):
            raise ValueError(f"Unexpected Pi package metadata: {name}")
        source = npm_license(path, name, lock["license"], materials)
        result.append("\t".join([rel, lock["version"], lock["license"], source]))
    return result


def assemble(module: Path, node_license: Path | None) -> None:
    target = module / "target"
    materials = set()
    for row in read_table(HERE / "sources.tsv"):
        path = HERE / "licenses" / row["file"]
        if path.parent != HERE / "licenses" or path.suffix != ".txt":
            raise ValueError("Invalid license file")
        check_file(path, row["sha256"])
        materials.add(path.stem)
    count = check_java(target / "runtime-libs", materials)
    npm = []
    if node_license:
        if b"Node.js contributors" not in node_license.read_bytes():
            raise ValueError("Missing Node.js attribution")
        npm = check_npm(module / "pi-native", materials)
    out = target / "notices"
    if out.exists():
        raise FileExistsError("Use a clean build directory for target/notices")
    with tempfile.TemporaryDirectory(dir=target) as temp:
        stage = Path(temp) / "notices"
        (stage / "licenses").mkdir(parents=True)
        for file in [ROOT / "LICENSE", ROOT / "NOTICE", ROOT / "THIRD_PARTY_NOTICES.md",
                     HERE / "java.tsv", HERE / "sources.tsv", HERE / "README.md"]:
            shutil.copyfile(file, stage / file.name)
        for key in materials:
            name = key + ".txt"
            shutil.copyfile(HERE / "licenses" / name, stage / "licenses" / name)
        if node_license:
            shutil.copyfile(node_license, stage / "NODE-LICENSE")
            (stage / "npm.tsv").write_text("package\tversion\tlicense\ttext\n" +
                                           "\n".join(npm) + "\n", encoding="utf-8")
        stage.rename(out)
    print(f"Runtime notices ready: {count} third-party JARs, {len(npm)} npm packages")


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--node-license", type=Path, help="Include installed Pi SDK and Node.js LICENSE")
    assemble(MODULE, cli.parse_args().node_license)
