"""Build-time checks and component inventories for the scratch program images."""
import hashlib
import json
import re
import shutil
import sys
from collections.abc import Iterable
from pathlib import Path


def check_amd64(binary: Path) -> None:
    with binary.open("rb") as stream:
        header = stream.read(20)
    if header[:6] != b"\x7fELF\x02\x01" or header[18:20] != b"\x3e\x00":
        raise ValueError(f"Expected Linux x86-64 ELF executable: {binary.name}")


def hashes(output: Path, files: Iterable[Path]) -> None:
    with output.open("w", encoding="utf-8") as manifest:
        for path in sorted(files):
            if path.is_file() and not path.is_symlink():
                with path.open("rb") as content:
                    digest = hashlib.file_digest(content, "sha256").hexdigest()
                manifest.write(f"{digest}  {path}\n")
    if not output.stat().st_size:
        raise ValueError(f"Empty manifest: {output.name}")


def check_node_lock(lock: Path) -> None:
    packages = json.loads(lock.read_text(encoding="utf-8"))["packages"]
    for path, package in packages.items():
        if not path:
            continue
        if not (package.get("resolved", "").startswith("https://registry.npmjs.org/")
                and re.fullmatch(r"sha512-[A-Za-z0-9+/]{86}==", package.get("integrity", ""))):
            raise ValueError("Unverified npm artifact")


def system_inventory(out: Path) -> None:
    launcher = Path("/opt/studio/launch")
    check_amd64(launcher)
    hashes(out / "go/launch.sha256", [launcher])
    hashes(out / "system.sha256", Path("/usr/lib").rglob("*"))
    # Debian's slim packages may link to another package's copyright file.
    for copyright_file in Path("/usr/share/doc").glob("*/copyright"):
        target = out / "debian" / copyright_file.parent.name
        target.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(copyright_file, target / "copyright")
    for package in ["dash", "coreutils", "libc6"]:
        if not (out / "debian" / package / "copyright").is_file():
            raise ValueError(f"Missing Debian notice: {package}")


def check_java_lock(libraries: Path, lock: Path) -> None:
    expected = lock.read_text(encoding="utf-8").splitlines()
    actual = []
    for path in sorted(libraries.iterdir()):
        if path.is_symlink() or not path.is_file() or path.suffix not in (".jar", ".pom"):
            raise ValueError("Unexpected Java runtime file")
        with path.open("rb") as content:
            actual.append(f"{hashlib.file_digest(content, 'sha256').hexdigest()}  {path.name}")
    if not actual or actual != expected:
        raise ValueError("Runtime JARs or POMs do not match java-libraries.sha256")


def java_inventory(out: Path) -> None:
    jdk = Path("/opt/java/openjdk")
    check_amd64(jdk / "bin/java")
    check_amd64(jdk / "lib/server/libjvm.so")
    if not (jdk / "legal/java.base/LICENSE").is_file():
        raise ValueError("Missing JDK license")
    shutil.copyfile(jdk / "release", out / "jdk-release")
    libraries = Path("/opt/studio/lib")
    check_java_lock(libraries, out / "java-libraries.sha256")
    hashes(out / "jars.sha256", libraries.glob("*.jar"))
    hashes(out / "jdk-native.sha256", jdk.rglob("*.so*"))
    for jar in libraries.glob("*.jar"):
        if jar.is_symlink() or not jar.is_file():
            raise ValueError("Expected regular runtime JARs")
        pom = jar.with_suffix(".pom")
        if pom.is_symlink() or not pom.is_file():
            raise ValueError("Missing runtime POM, use -Dmdep.copyPom=true")
        shutil.move(pom, out / pom.name)


if __name__ == "__main__":
    action = sys.argv[1]
    destination = Path(sys.argv[2])
    if action == "system":
        system_inventory(destination)
    elif action == "node":
        check_node_lock(destination / "package-lock.json")
    elif action == "python":
        hashes(destination / "native.sha256", Path("/usr/local").rglob("*.so*"))
    elif action == "java":
        java_inventory(destination)
    else:
        raise ValueError("Unsupported inventory type")
