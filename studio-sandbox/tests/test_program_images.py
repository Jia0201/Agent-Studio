"""Program build regressions. No image engine, network or host credentials."""
import hashlib
import json
import re
import runpy
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
GUEST = ROOT / "guest-launcher"
BUILD = ROOT / "build-programs.sh"
DOCKERFILE = (ROOT / "Dockerfile.program").read_text()
INVENTORY = runpy.run_path(str(GUEST / "inventory.py"))


def test_python_wheel_lock() -> None:
    pins = {}
    for entry in (GUEST / "requirements.lock").read_text().replace("\\\n", " ").splitlines():
        package, *hashes = entry.split()
        name, version = package.split("==")
        assert name not in pins and re.fullmatch(r"[0-9][\w.]*", version)
        assert hashes and all(re.fullmatch(r"--hash=sha256:[0-9a-f]{64}", h) for h in hashes)
        pins[name] = version
    direct = (GUEST / "requirements.txt").read_text().splitlines()
    for line in direct:
        name, version = line.split("==")
        assert pins[re.sub(r"[-_.]+", "-", name.lower())] == version
    assert len(pins) > len(direct)
    assert {"pdfplumber", "reportlab", "pypdfium2"} <= pins.keys()
    assert not {"pymupdf", "pymupdfb", "fitz"} & pins.keys()
    for required in ["--require-hashes", "--only-binary=:all:", "-r /python-doc/requirements.lock",
                     "python -m pip check", "/python-doc/install.json"]:
        assert required in DOCKERFILE


def test_node_integrity_and_registry(tmp_path: Path) -> None:
    path = GUEST / "package-lock.json"
    lock = json.loads(path.read_text())
    packages = lock["packages"]
    direct = json.loads((GUEST / "package.json").read_text())["dependencies"]
    assert packages[""]["dependencies"] == direct
    for name, version in direct.items():
        assert packages[f"node_modules/{name}"]["version"] == version
    assert len(packages) > len(direct) + 1
    INVENTORY["check_node_lock"](path)
    candidate = tmp_path / path.name
    transitive = packages["node_modules/unzipper"]
    for field in ("integrity", "resolved"):
        saved = transitive.pop(field)
        candidate.write_text(json.dumps(lock))
        with pytest.raises(ValueError):
            INVENTORY["check_node_lock"](candidate)
        transitive[field] = saved
    assert "npm ci --ignore-scripts" in DOCKERFILE
    overrides = json.loads((GUEST / "package.json").read_text())["overrides"]["exceljs"]
    for name, version in overrides.items():
        assert packages[f"node_modules/{name}"]["version"] == version
        assert f"node_modules/exceljs/node_modules/{name}" not in packages
    assert "node_modules/buffers" not in packages
    assert packages["node_modules/saxes"]["version"] == "5.0.1"
    assert "saxes-LICENSE.txt" in DOCKERFILE and "node_modules/saxes/saxes.js" in DOCKERFILE
    assert "saxes-LICENSE.txt" in BUILD.read_text()
    notice = (GUEST / "saxes-LICENSE.txt").read_text().encode()
    assert hashlib.sha256(notice).hexdigest() == "0fac2374380621b22e6b50451057721a9c52935b02d16d106a9f04897f061d0e"
    assert "RUN --network=none node --test exceljs.test.cjs" in DOCKERFILE


def test_java_runtime_lock_and_notices(tmp_path: Path) -> None:
    lock = GUEST / "java-libraries.sha256"
    entries = lock.read_text().splitlines()
    assert entries and all(re.fullmatch(r"[a-f0-9]{64}  [\w.-]+\.(jar|pom)", row) for row in entries)
    names = {row.split()[1] for row in entries}
    assert len(entries) == len(names)
    assert {n[:-4] for n in names if n.endswith(".jar")} == {n[:-4] for n in names if n.endswith(".pom")}
    assert DOCKERFILE.count("guest-launcher/java-libraries.sha256") == 2
    assert DOCKERFILE.count("guest-launcher/curvesapi-LICENSE.txt") == 2
    assert "studio-deploy/notices/licenses/curves.txt" in BUILD.read_text()
    assert "Copyright (c) 2005, Graph Builder" in (ROOT.parent / "studio-deploy/notices/licenses/curves.txt").read_text()

    runtime = tmp_path / "lib"
    runtime.mkdir()
    for suffix in ("jar", "pom"):
        (runtime / f"test.{suffix}").write_bytes(b"test")
    test_lock = tmp_path / "test.sha256"
    digest = hashlib.sha256(b"test").hexdigest()
    test_lock.write_text(f"{digest}  test.jar\n{digest}  test.pom\n")
    check = INVENTORY["check_java_lock"]
    check(runtime, test_lock)
    for suffix in ("jar", "pom"):
        path = runtime / f"test.{suffix}"
        path.write_bytes(b"changed")
        with pytest.raises(ValueError):
            check(runtime, test_lock)
        path.write_bytes(b"test")
    (runtime / "other.jar").write_bytes(b"test")
    with pytest.raises(ValueError):
        check(runtime, test_lock)


@pytest.mark.parametrize(("env", "args"), [
    ({"GOARCH": "arm64"}, []),
    ({"GOOS": "windows"}, []),
    ({"DOCKER_DEFAULT_PLATFORM": "linux/arm64"}, []),
    ({}, ["--platform=linux/arm64"]),
    ({}, ["--build-arg", "TARGETPLATFORM=linux/arm64"]),
    ({}, ["--file", "other"]),
])
def test_conflicting_build_inputs_fail_before_build(env: dict[str, str], args: list[str]) -> None:
    result = subprocess.run(["/bin/sh", str(BUILD), *args], env={"PATH": "/usr/bin:/bin", **env},
                            capture_output=True, timeout=5, text=True, check=False)
    assert result.returncode != 0
    assert "linux/amd64" in result.stderr or "Supported options" in result.stderr


def test_rejects_mixed_or_invalid_binaries(tmp_path: Path) -> None:
    binary = tmp_path / "launch"
    prefix = b"\x7fELF\x02\x01" + bytes(12)
    binary.write_bytes(prefix + b"\x3e\x00")
    INVENTORY["check_amd64"](binary)
    for content in [b"", b"not-elf", prefix + b"\xb7\x00"]:
        binary.write_bytes(content)
        with pytest.raises(ValueError):
            INVENTORY["check_amd64"](binary)
    script = BUILD.read_text()
    assert "GOOS=linux GOARCH=amd64 GOAMD64=v1" in script
    assert "docker build \"$@\" --platform=linux/amd64" in script
    assert 'test "$TARGETPLATFORM" = linux/amd64' in DOCKERFILE


def test_distribution_materials_follow_runtime_stages() -> None:
    assert "go version -m launch" in BUILD.read_text()
    for path in ("$goroot/LICENSE", "$goroot/PATENTS", "../LICENSE"):
        assert path in BUILD.read_text()
    for artifact in ("debian-packages.tsv", "common-licenses", "shell.sha256", "LICENSE.txt",
                     "node-LICENSE", "mdep.copyPom=true", "node-doc", "python-doc", "java-doc"):
        assert artifact in DOCKERFILE
    for target in ("shell", "python", "node", "java", "java-offline"):
        assert f"FROM base AS {target}\n" in DOCKERFILE
    assert DOCKERFILE.count("python /build/inventory.py java /java-doc") == 2
    assert "USER 10001:10001" in DOCKERFILE
