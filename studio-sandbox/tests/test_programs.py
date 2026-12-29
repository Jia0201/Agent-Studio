"""Synthetic data only. Docker tests require explicitly supplied local image ids."""
import base64
import hashlib
import json
import os
import zipfile
from pathlib import Path
from uuid import uuid4

import pytest
from pydantic import ValidationError

from studio_sandbox.app import LocalTestSpec
from studio_sandbox.contracts import ApprovedExecutionSpec, ExecutionSpec, FilePart
from studio_sandbox.executor import LocalTestExecutor
from studio_sandbox.gateway import SandboxRejected
from studio_sandbox.workspaces import Snapshot, TTL, reap_workspaces
from test_sandbox import specification


def program(path, code, key, image=None):
    spec = specification()
    data = code.encode()
    file = {"path": path, "sha256": hashlib.sha256(data).hexdigest()}
    digest = hashlib.sha256(json.dumps([file], separators=(",", ":")).encode()).hexdigest()
    spec.update(entrypoint=path, files=[{**file, "contentBase64": base64.b64encode(data).decode()}],
                packageHash=digest, workspaceKey=key, image=image or spec["image"],
                collectArtifacts=True, attachments=[], timeoutSeconds=30)
    spec["network"]["maxRequests"] = 0
    return spec


def test_program_contract():
    for entry in ["main.cjs", "main.sh", "Main.java", "main.py"]:
        body = program(entry, "x", "f"*64)
        assert ApprovedExecutionSpec.model_validate(body).entrypoint == entry
        with pytest.raises(ValidationError):
            ExecutionSpec.model_validate(body)
        for field, value in [("workspaceKey", "../workspace"), ("entrypoint", "run.sh"),
                             ("network", {**body["network"], "maxRequests": 1})]:
            with pytest.raises(ValidationError):
                ApprovedExecutionSpec.model_validate({**body, field: value})


def test_atomic_private_restart_and_expiry(tmp_path, monkeypatch):
    root = tmp_path / "store"
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(root))
    initial = Snapshot("1"*64, tmp_path / "before")
    initial.accept({"snapshotPath": "dir/报告.txt", "contentBase64": "YWJj"})
    with pytest.raises(SandboxRejected):
        initial.commit()
    initial.accept({"snapshotComplete": True})
    initial.commit()
    target = root / ("1"*64)
    assert target.stat().st_mode & 0o077 == 0
    resumed = Snapshot("1"*64, tmp_path / "after")
    assert json.loads((tmp_path / "after").read_bytes()) == {"dir/报告.txt": "YWJj"}
    Snapshot("2"*64, tmp_path / "other")
    assert (tmp_path / "other").read_bytes() == b"{}"
    for path in ("../host", "/host", "dir//x", "d/./e", "x\\y", "a\n"):
        with pytest.raises(SandboxRejected):
            resumed.accept({"snapshotPath": path, "contentBase64": "YQ=="})
    with pytest.raises(SandboxRejected):
        resumed.accept({"snapshotPath": "too-big", "contentBase64": base64.b64encode(b'a'*(1048577)).decode()})
    earlier = target.stat().st_mtime - TTL - 1
    os.utime(target, (earlier, earlier))
    reap_workspaces()
    assert not target.exists()


def test_snapshot_is_private_file_archive(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    root = tmp_path / "store"
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(root))
    key = "c" * 64
    snapshot = Snapshot(key, tmp_path / "new")
    snapshot.accept({"snapshotPath": "scripts/demo.py", "contentBase64": "YWJj"})
    snapshot.accept({"snapshotComplete": True})
    snapshot.commit()
    with zipfile.ZipFile(root / key) as files:
        assert files.namelist() == ["scripts/demo.py"]
        assert files.read("scripts/demo.py") == b"abc"
    (root / key).chmod(0o644)
    with pytest.raises(SandboxRejected):
        Snapshot(key, tmp_path / "leaked")
    assert not (tmp_path / "leaked").exists()


def test_invalid_snapshot_is_never_staged(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(tmp_path))
    key = "d" * 64
    with zipfile.ZipFile(tmp_path / key, "w") as files:
        files.writestr("../outside", b"test")
    (tmp_path / key).chmod(0o600)
    with pytest.raises(SandboxRejected):
        Snapshot(key, tmp_path / "staged")
    assert not (tmp_path / "staged").exists()


async def docker_run(image, entry, source, key, inputs=None, *, aliases=False):
    body = program(entry, source, key, image)
    body["attachments"] = inputs or []
    spec = LocalTestSpec.model_validate(body)
    spec._program = aliases
    outputs = []

    async def receive(frame):
        part = FilePart.from_guest(frame)
        outputs.append(part.content())
        return {"bytes": part.size, "sha256": part.sha256}

    async def report(_):
        pass

    result = await LocalTestExecutor({image}).execute(spec, report, receive)
    assert result["status"] == "succeeded", result
    return result["stdout"].strip(), outputs


@pytest.mark.skipif(not os.getenv("STUDIO_CHECK_SHELL"), reason="Requires independent local sandbox images")
async def test_local_docker(tmp_path, monkeypatch):
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(tmp_path / "store"))
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true")
    monkeypatch.setenv("STUDIO_ENV", "test")
    key = uuid4().hex*2
    a, b = os.environ["STUDIO_CHECK_SHELL"], os.environ["STUDIO_CHECK_NODE"]
    assert await docker_run(a, "main.sh", """
set -eu
for c in npm pip apk dpkg apt python node java; do if command -v "$c"; then exit 2; fi; done
printf 'data' > temporary.txt
printf 'hello' > /tmp/outputs/check.txt
echo success
""", key) == ("success", [b"hello"])
    assert await docker_run(b, "main.cjs", """
const fs = require('fs');
for (const lib of ['exceljs','docx','csv-parse','pdf-lib']) require(lib);
console.log(fs.readFileSync('temporary.txt','utf8'), fs.readdirSync('scripts').length, fs.readFileSync('outputs/check.txt','utf8'))
""", key) == ("data 2 hello", [])
    assert await docker_run(a, "main.sh", "test ! -f temporary.txt && echo private", "9"*64) == ("private", [])
    if os.getenv("STUDIO_CHECK_PYTHON"):
        assert await docker_run(os.environ["STUDIO_CHECK_PYTHON"], "main.py", """
import pandas,numpy,scipy,matplotlib,openpyxl,xlsxwriter,docx,pdfplumber,reportlab,PIL,cv2,importlib.util
from io import BytesIO
from reportlab.pdfgen.canvas import Canvas
assert importlib.util.find_spec('pymupdf') is None
assert importlib.util.find_spec('fitz') is None
pdf = BytesIO()
writer = Canvas(pdf)
writer.drawString(30, 30, "sandbox")
writer.save()
pdf.seek(0)
with pdfplumber.open(pdf) as doc:
    assert doc.pages[0].extract_text().strip() == "sandbox"
assert importlib.util.find_spec('pip') is None
assert importlib.util.find_spec('ensurepip') is None
print(open('temporary.txt').read())
""", key) == ("data", [])
    if os.getenv("STUDIO_CHECK_JAVA"):
        assert await docker_run(os.environ["STUDIO_CHECK_JAVA"], "Main.java", """
import java.nio.file.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.pdfbox.pdmodel.PDDocument;
class Main {public static void main(String[] a)throws Exception {
  try(var book = new XSSFWorkbook(); var pdf = new PDDocument()){
    System.out.println(new ObjectMapper().writeValueAsString(Files.readString(Path.of("temporary.txt"))));
  }
}}
""", key) == ('"data"', [])


@pytest.mark.skipif(not os.getenv("STUDIO_CHECK_SHELL"), reason="Requires independent local sandbox images")
async def test_guest_references_across_disposable_containers(tmp_path, monkeypatch):
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(tmp_path / "store"))
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true")
    monkeypatch.setenv("STUDIO_ENV", "test")
    key = uuid4().hex * 2
    files = [{"id": str(uuid4()), "name": "values.txt", "size": 2,
              "sha256": hashlib.sha256(b"21").hexdigest(), "contentBase64": "MjE="}]
    assert await docker_run(os.environ["STUDIO_CHECK_SHELL"], "main.sh",
        'set -eu; cat "$STUDIO_INPUT_0" > "$STUDIO_OUTPUT_DIR/first.txt"', key, files, aliases=True) == ("", [b"21"])
    assert await docker_run(os.environ["STUDIO_CHECK_NODE"], "main.cjs", """
const fs = require("fs"), env = process.env;
if (env.STUDIO_INPUT_0) throw Error();
const n = Number(fs.readFileSync(env.STUDIO_HISTORY_DIR + "/first.txt", "utf8"));
fs.writeFileSync(env.STUDIO_OUTPUT_DIR + "/double.txt", String(n * 2));
""", key, aliases=True) == ("", [b"42"])
    if os.getenv("STUDIO_CHECK_PYTHON"):
        assert await docker_run(os.environ["STUDIO_CHECK_PYTHON"], "main.py", """
from pathlib import Path
import os
assert Path(os.environ["STUDIO_INPUT_0"]).read_text() == "21"
print((Path(os.environ["STUDIO_HISTORY_DIR"]) / "double.txt").read_text())
""", key, files, aliases=True) == ("42", [])
    if os.getenv("STUDIO_CHECK_JAVA"):
        assert await docker_run(os.environ["STUDIO_CHECK_JAVA"], "Main.java", """
import java.nio.file.*;
class Main {public static void main(String[] a)throws Exception {
    var n = Files.readString(Path.of(System.getenv("STUDIO_HISTORY_DIR"), "double.txt"));
    Files.writeString(Path.of(System.getenv("STUDIO_OUTPUT_DIR"), "final.txt"), n);
}}
""", key, aliases=True) == ("", [b"42"])


async def test_failed_docker_client_is_not_a_script_failure(monkeypatch):
    engine = LocalTestExecutor(set())
    state = {"Status": "exited", "Running": False, "Dead": False, "OOMKilled": False, "Error": "", "ExitCode": 1}

    async def inspect(*args):
        assert args == ("inspect", "fixture", "--format", "{{json .State}}")
        return json.dumps(state)

    monkeypatch.setattr(engine, "command", inspect)
    await engine.confirm_program_exit("fixture", 1)
    for key, value in (("Status", "running"), ("Running", True), ("OOMKilled", True),
                       ("Error", "engine unavailable"), ("ExitCode", 2), ("ExitCode", True)):
        old, state[key] = state[key], value
        with pytest.raises(SandboxRejected):
            await engine.confirm_program_exit("fixture", 1)
        state[key] = old
