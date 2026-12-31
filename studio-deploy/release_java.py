"""Check actual Java release files and collect their third-party notices, offline."""
import argparse
import csv
from dataclasses import dataclass
from hashlib import file_digest, sha256
from io import BytesIO
import os
from pathlib import Path, PurePosixPath
import re
from tempfile import TemporaryDirectory
from zipfile import BadZipFile, ZipFile, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parents[1]
AGENT = "studio-agent-java"
WORKER = "studio-session-probe"
WORKER_DIR = ROOT / "studio-sandbox/session-worker"
AGENT_JAR = f"{AGENT}-0.1.0.jar"
RUNTIME = ROOT / AGENT / "distribution"
SERVICES = ROOT / "studio-deploy/notices"
BOOT = {"studio-platform-java", "studio-knowledge-java", "studio-eval-java",
        "studio-mcp", "studio-observability"}
INTERNAL = {"studio-model-gateway-0.1.0.jar", "studio-contracts-0.1.0.jar"}
LEGAL = re.compile(r"(licen[sc]es?|notice|copying|copyright|dependencies|third-party)([._-].*)?", re.I)
MAX_JAR = 128 << 20


@dataclass(frozen=True)
class Library:
    path: str
    digest: str
    texts: tuple[str, ...]


def table(path: Path, fields: str) -> list[dict[str, str]]:
    with path.open(encoding="utf-8", newline="") as source:
        reader = csv.DictReader(source, delimiter="\t")
        rows = list(reader)
        if not rows or reader.fieldnames != fields.split() or any(
                None in row or not all(row.values()) for row in rows):
            raise ValueError(f"Malformed table: {path.name}")
        return rows


def materials(directory: Path) -> dict[str, bytes]:
    result = {}
    for row in table(directory / "sources.tsv", "file sha256 source"):
        name = row["file"]
        if not re.fullmatch(r"[a-z0-9-]+\.txt", name) or name in result:
            raise ValueError("Invalid or duplicate license file")
        src = directory / "licenses" / name
        if src.is_symlink() or not row["source"].startswith("https://"):
            raise ValueError(f"Review source of {name}")
        data = src.read_bytes()
        if not data.strip() or sha256(data).hexdigest() != row["sha256"]:
            raise ValueError(f"Missing or changed license text: {name}")
        result[name] = data
    return result


def catalog(*, include_worker: bool = False) -> tuple[dict[str, Library], dict[str, set[str]], dict[str, bytes]]:
    libraries: dict[str, Library] = {}
    expected: dict[str, set[str]] = {module: set() for module in BOOT}
    expected[AGENT] = {"studio-contracts-0.1.0.jar"}
    texts: dict[str, bytes] = {}
    inputs = [RUNTIME, SERVICES]
    if include_worker:
        inputs.append(WORKER_DIR)
        expected[WORKER] = {AGENT_JAR}
    for directory in inputs:
        files = {} if directory == WORKER_DIR else materials(directory)
        if texts.keys() & files.keys():
            raise ValueError("Duplicate material name across sources")
        texts.update(files)
        for row in table(directory / "java.tsv", "maven_path sha256 license"):
            path = row["maven_path"]
            name = PurePosixPath(path).name
            if (not re.fullmatch(r"[\w.+-]+\.jar", name) or name in libraries or name in INTERNAL or name == AGENT_JAR
                    or not re.fullmatch(r"[a-f0-9]{64}", row["sha256"])):
                raise ValueError(f"Review duplicate or invalid library: {name}")
            refs = row["license"].split(",")
            # The standalone gateway only has access to its own distribution directory.
            for ref in refs:
                if ref != "Apache-2.0" and not ref.startswith("jar:") and ref + ".txt" not in texts:
                    raise ValueError(f"Missing license reference: {ref}")
            libraries[name] = Library(path, row["sha256"], tuple(refs))
            if directory == RUNTIME:
                expected[AGENT].add(name)
            elif directory == WORKER_DIR:
                expected[WORKER].add(name)
    for row in table(SERVICES / "services.tsv", "jar modules"):
        name = row["jar"]
        for module in row["modules"].split(","):
            if module not in BOOT or name in expected[module]:
                raise ValueError(f"Unexpected service or duplicate mapping: {module}")
            expected[module].add(name)
    if include_worker:
        # Maven resolves several SDK dependencies differently in the optional reactor.
        expected[WORKER].update(expected[AGENT])
        for row in table(WORKER_DIR / "gateway-delta.tsv", "action jar"):
            name = row["jar"]
            if (row["action"] == "remove" and name in expected[AGENT] and name in expected[WORKER]
                    and name not in INTERNAL):
                expected[WORKER].remove(name)
            elif (row["action"] == "add" and name in libraries and name not in expected[AGENT]
                  and name not in expected[WORKER]):
                expected[WORKER].add(name)
            else:
                raise ValueError(f"Invalid session worker dependency change: {name}")
    internal = INTERNAL | ({AGENT_JAR} if include_worker else set())
    if (set.union(*expected.values()) != libraries.keys() | internal or not all(expected.values())
            or len({lib.digest for lib in libraries.values()}) != len(libraries)):
        raise ValueError("Service inventory differs from reviewed dependencies")
    return libraries, expected, texts


def embedded(lib: Library, data: bytes) -> dict[str, bytes]:
    """Only inspect a nested archive after matching the reviewed binary."""
    if sha256(data).hexdigest() != lib.digest:
        raise ValueError(f"JAR digest differs: {lib.path}")
    names = {ref[4:] for ref in lib.texts if ref.startswith("jar:")}
    result = {}
    with ZipFile(BytesIO(data)) as jar:
        for info in jar.infolist():
            name = info.filename
            path = PurePosixPath(name)
            # License.class and Notice.class are application types, not notice files.
            if info.is_dir() or path.suffix.lower() == ".class":
                continue
            if name not in names and not LEGAL.fullmatch(path.name):
                continue
            if (path.is_absolute() or ".." in path.parts or "\\" in name or ":" in name
                    or name in result or info.file_size > 4_000_000):
                raise ValueError(f"Review embedded notice in {lib.path}")
            data_bytes = jar.read(info)
            if b"\0" in data_bytes:
                raise ValueError(f"Review binary notice in {lib.path}")
            result[name] = data_bytes
    if any(not result.get(name, b"").strip() for name in names):
        raise ValueError(f"Missing embedded license: {lib.path}")
    return result


def verify_set(module: str, expected: set[str], actual: list[str]) -> None:
    if len(set(actual)) != len(actual) or set(actual) != expected:
        diff = sorted(set(actual) ^ expected)
        raise ValueError(f"{module}: duplicate or changed JAR set: {diff}")


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return file_digest(stream, "sha256").hexdigest()


def assemble(targets: dict[str, Path], out: ZipFile, service: str | None = None) -> tuple[int, int, int]:
    libraries, expected, texts = catalog(include_worker=service == WORKER)
    if service is not None:
        if service not in BOOT | {WORKER}:
            raise ValueError(f"Unsupported service: {service}")
        expected = {service: expected[service]}
    for name in ("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"):
        out.write(ROOT / name, name)
    for name, data in texts.items():
        out.writestr("licenses/" + name, data)
    for directory, label in ((RUNTIME, "runtime"), (SERVICES, "services")):
        out.write(directory / "sources.tsv", f"{label}-sources.tsv")
    owners: dict[str, list[str]] = {}
    applications = ["module\tfile\tsha256"]

    def record(module: str, name: str, data: bytes) -> None:
        if name in INTERNAL or name == AGENT_JAR:
            if digest(targets[name.removesuffix("-0.1.0.jar")] / name) != sha256(data).hexdigest():
                raise ValueError(f"{module}: stale internal dependency: {name}")
            return
        lib = libraries[name]
        if name not in owners:
            for filename, text in embedded(lib, data).items():
                out.writestr(f"embedded/{name}/{filename}", text)
            owners[name] = []
        elif sha256(data).hexdigest() != lib.digest:
            raise ValueError(f"{module}: shared JAR differs: {name}")
        owners[name].append(module)

    for module in sorted(expected):
        target = targets[module]
        app = target / ("image/worker.jar" if module == WORKER else f"{module}-0.1.0.jar")
        if app.is_symlink() or not app.is_file():
            raise ValueError(f"Missing application or unexpected link: {module}")
        applications.append(f"{module}\t{app.name}\t{digest(app)}")
        if module in {AGENT, WORKER}:
            libs = target / ("image/lib" if module == WORKER else "runtime-libs")
            if libs.is_symlink():
                raise ValueError(f"Unexpected runtime library symlink: {module}")
            files = [p for p in libs.iterdir() if module == WORKER or p.suffix.lower() == ".jar"]
            verify_set(module, expected[module], [p.name for p in files])
            for file in files:
                if file.is_symlink() or not file.is_file() or file.stat().st_size > MAX_JAR:
                    raise ValueError("Review runtime library type or size")
                record(module, file.name, file.read_bytes())
        else:
            with ZipFile(app) as package:
                files_in_jar = [p for p in package.namelist() if p.lower().endswith(".jar")]
                verify_set(module, {"BOOT-INF/lib/" + n for n in expected[module]}, files_in_jar)
                for path in files_in_jar:
                    if package.getinfo(path).file_size > MAX_JAR:
                        raise ValueError(f"Review nested JAR size: {module}")
                    record(module, PurePosixPath(path).name, package.read(path))

    index = ["maven_path\tsha256\tlicense\tmodules"]
    for name in sorted(owners):
        lib = libraries[name]
        index.append("\t".join((lib.path, lib.digest, ",".join(lib.texts), ",".join(owners[name]))))
    out.writestr("java.tsv", "\n".join(index) + "\n")
    out.writestr("applications.tsv", "\n".join(applications) + "\n")
    return len(owners), sum(map(len, owners.values())), sum(len(v) > 1 for v in owners.values())


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-root", type=Path, help="Maven studio.build.directory, if set")
    parser.add_argument("--service", choices=sorted(BOOT | {WORKER}), help="Check one Spring Boot app or worker")
    parser.add_argument("--output", type=Path, required=True, help="New notices ZIP")
    args = parser.parse_args()
    dest = args.output.resolve()
    if (dest.suffix.lower() != ".zip" or not dest.is_relative_to(ROOT / "output")
            or dest.exists() or args.output.is_symlink()):
        parser.error("Choose a new ZIP under output/")
    targets = {m: (args.build_root / m if args.build_root else ROOT / m / "target")
               for m in BOOT | {AGENT, "studio-model-gateway", "studio-contracts"}}
    if args.service == WORKER:
        targets[WORKER] = args.build_root / WORKER if args.build_root else WORKER_DIR / "target"
    try:
        dest.parent.mkdir(parents=True, exist_ok=True)
        with TemporaryDirectory(dir=dest.parent) as tmp:
            archive = Path(tmp) / "notices.zip"
            with ZipFile(archive, "x", compression=ZIP_DEFLATED) as out:
                jars, uses, shared = assemble(targets, out, args.service)
            os.link(archive, dest)
    except (BadZipFile, ValueError) as exc:
        parser.error(str(exc))
    except OSError as exc:
        parser.error(f"Check build inputs and output ({exc.strerror})")
    print(f"services={1 if args.service else len(BOOT) + 1} third_party={jars} references={uses} shared={shared}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
