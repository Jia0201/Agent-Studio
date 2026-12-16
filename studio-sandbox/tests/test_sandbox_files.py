"""Approved file exchange tests using synthetic bytes and an in-memory Docker transport."""

import asyncio
import base64
import hashlib
import io
import json
import runpy
import secrets
import sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock
from uuid import uuid4

import httpx
import pytest

from studio_sandbox.app import create_app
from studio_sandbox.executor import GVisorExecutor
from test_sandbox import specification


ROUTE = "/internal/sandbox/approved-executions"
CASES = json.loads((Path(__file__).resolve().parents[2] /
                    "studio-contracts/fixtures/sandbox-file-parts.json").read_text())


def file(name="附件.txt", data=b"abc"):
    return dict(name=name, size=len(data), sha256=hashlib.sha256(data).hexdigest(),
                contentBase64=base64.b64encode(data).decode())


def attachment(*args):
    return dict(id=str(uuid4()), **file(*args))


@pytest.fixture
async def client(monkeypatch):
    token = secrets.token_hex(32)
    monkeypatch.setenv("SKILL_SANDBOX_AUTH_KEY", token)
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", specification()["image"])
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "false")
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")

    async def no_docker(*args, **kwargs):
        pytest.fail("unexpected Docker command")

    monkeypatch.setattr(GVisorExecutor, "command", no_docker)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=create_app()),
                                 base_url="http://127.0.0.1", trust_env=False,
                                 headers={"Authorization": "Bearer " + token}) as client:
        yield client


async def test_approved_extension_is_explicit_and_legacy_wire_stays_unchanged(client, monkeypatch):
    called = []
    async def execute(self, spec, report, save_artifact=None):
        called.append(spec)
        return {"status":"succeeded", "exitCode":0, "stdout":"sample"}

    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    spec = specification()
    old = await client.post(ROUTE, json=spec)
    assert old.json() == {"status":"succeeded", "exitCode":0, "stdout":"sample"}
    for case in CASES:
        response = await client.post(ROUTE, json=dict(spec, collectArtifacts=True,
                                                     attachments=[dict(case["file"], id=str(uuid4()))]))
        if case["valid"]:
            assert response.json() == {**old.json(), "artifacts":[]}
        else:
            assert response.status_code == 422
    for extra in ({"attachments":[]}, {"collectArtifacts":True}, {"attachments":[], "collectArtifacts":False},
                  {"attachments":None, "collectArtifacts":True}, {"attachments":[], "collectArtifacts":1}):
        assert (await client.post(ROUTE, json={**spec, **extra})).status_code == 422
    assert len(called) == 2


def test_guest_exposes_only_node_assigned_metadata(monkeypatch):
    sample = dict(id=str(uuid4()), name="报告", size=0, sha256=hashlib.sha256(b"").hexdigest(),
                  path="/attachments/0.bin")
    envelope = dict(input={"demo": True}, entrypoint="main.py", attachments=[sample])
    monkeypatch.setattr(sys, "stdin", io.StringIO(json.dumps(envelope) + "\n"))
    monkeypatch.setattr(sys, "path", list(sys.path))
    monkeypatch.setattr(sys, "argv", ["runner.py"])
    original = runpy.run_path
    called = []
    monkeypatch.setattr(runpy, "run_path", lambda *args, **kwargs: called.append(kwargs))
    original(str(Path(__file__).resolve().parents[1] / "guest/runner.py"))
    assert called[0]["init_globals"] == {"STUDIO_INPUT": envelope["input"], "STUDIO_ATTACHMENTS":[sample]}


@pytest.fixture
def docker(monkeypatch):
    state = SimpleNamespace(mounts=[], frames=[], paths=[], events=[], envelope=None, writable=False)

    async def command(engine, *args, **kwargs):
        state.events.append(args[0])
        if args[0] == "info":
            return '{"runsc":{"path":"runsc"}}'
        if args[0] == "image":
            return "{}"
        if args[0] == "create":
            for i, arg in enumerate(args):
                if arg == "--mount":
                    spec = args[i+1].split(",")
                    assert "readonly" in spec
                    attrs = dict(f.split("=", 1) for f in spec if "=" in f)
                    state.mounts.append({"Type":"bind", "Source":attrs["source"],
                                         "Destination":attrs["target"], "RW":state.writable})
            return "a"*64
        if args[0] == "inspect":
            host = {"Runtime":"runsc", "NetworkMode":"none", "ReadonlyRootfs":True, "Privileged":False}
            return json.dumps({"HostConfig":host, "Mounts":state.mounts, "Id":args[1]}
                              if args[-1]=="{{json .}}" else host)
        if args[0] == "rm":
            return args[-1]
        raise AssertionError()

    async def start(*args, **kwargs):
        state.events.append("start")
        process = SimpleNamespace(stdin=Mock(drain=AsyncMock()), stdout=asyncio.StreamReader(limit=1500000),
            stderr=asyncio.StreamReader(), returncode=0, wait=AsyncMock(return_value=0))
        def write(data):
            if state.envelope is None:
                state.envelope = json.loads(data)
                for mount in state.mounts:
                    root = Path(mount["Source"])
                    state.paths.append(root)
                    if mount["Destination"] == "/attachments":
                        state.contents = {}
                        for path in root.iterdir():
                            assert not path.is_symlink() and path.stat().st_mode & 0o777 == 0o444
                            state.contents["/attachments/"+path.name] = path.read_bytes()
        process.stdin.write = write
        process.stdout.feed_data(b"ready\n")
        for frame in state.frames:
            body = frame if isinstance(frame, bytes) else json.dumps(frame).encode()
            process.stdout.feed_data(b"\x1eSTUDIO:" + body + b"\n")
        process.stdout.feed_eof()
        process.stderr.feed_eof()
        return process

    monkeypatch.setattr(GVisorExecutor, "command", command)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", start)
    return state


def save(part):
    return dict(id="1", outputKey=part["name"], sha256=part["sha256"], contentBase64=part["contentBase64"])


async def test_frozen_bytes_and_validated_artifacts_use_different_channels(client, docker):
    attachments = [attachment("用户文档.txt", b"sample"), attachment("empty.txt", b"")]
    outputs = [file("结果.bin", b"\xff\x00"), file("空.txt", b"")]
    docker.frames = [save(f) for f in outputs]
    spec = dict(specification(), collectArtifacts=True, attachments=attachments)
    result = await client.post(ROUTE, json=spec)
    assert result.json() == dict(status="succeeded", exitCode=0, stdout="ready\n", artifacts=outputs)
    assert [m["Destination"] for m in docker.mounts] == ["/skill", "/attachments"]
    entries = docker.envelope["attachments"]
    assert len(entries) == len(attachments) == len(docker.contents)
    for item, original in zip(entries, attachments):
        assert item["name"] not in item["path"] and Path(item["path"]).parent == Path("/attachments")
        assert {k:v for k,v in item.items() if k!="path"} == {k:v for k,v in original.items() if k!="contentBase64"}
        assert docker.contents[item["path"]] == base64.b64decode(original["contentBase64"])
    assert docker.events[-1]=="rm" and not any(p.exists() for p in docker.paths)


@pytest.mark.parametrize("key,value", [
    ("id","A"*36), ("name","../name"), ("name","a\\b"), ("name","a:b"), ("name",".hidden"),
    ("name","name."), ("name","bad "), ("name","ba\u202ede"), ("name","ba\nde"),
    ("name","e\u0301"), ("name","字"*81), ("name","a"*129), ("size",True), ("size",5),
    ("sha256","0"*64), ("contentBase64","YWJj="), ("path","/tmp/demo"), ("url","unused")])
async def test_attachment_must_match_policy_before_any_engine_call(client, key, value):
    bad = {**attachment(), key:value}
    assert (await client.post(ROUTE, json=dict(specification(), attachments=[bad], collectArtifacts=True))).status_code == 422


async def test_uniqueness_limits_and_empty_files(client):
    first = attachment("A.txt", b"")
    unit = b"q"*(1<<20)
    for files in ([first, dict(first, name="different")], [first, attachment("a.txt")],
                  [attachment(str(n)) for n in range(9)],
                  [attachment("big",unit+b"1")],
                  [attachment("A",unit), attachment("B",unit), attachment("C",b"1")]):
        response = await client.post(ROUTE, json=dict(specification(), attachments=files, collectArtifacts=True))
        assert response.status_code == 422


async def test_mount_mismatch_rejected_before_guest_start(client, docker):
    docker.writable = True
    spec = dict(specification(), attachments=[attachment()], collectArtifacts=True)
    assert (await client.post(ROUTE, json=spec)).status_code == 502
    assert "start" not in docker.events and docker.events[-1]=="rm"


@pytest.mark.parametrize("fault", ["name","duplicate","digest","encoding","count","total","repeated-key"])
async def test_artifact_failure_rejects_entire_batch_without_exposing_outputs(client, docker, fault):
    docker.frames = [save(file("A.txt"))]
    if fault=="name":
        docker.frames.append(save(file("../invalid")))
    elif fault=="duplicate":
        docker.frames.append(save(file("a.txt")))
    elif fault=="digest":
        docker.frames.append(dict(save(file("changed")), sha256="0"*64))
    elif fault=="encoding":
        docker.frames.append(dict(save(file("bad",b"a")), contentBase64="YR=="))
    elif fault=="count":
        docker.frames.extend(save(file(str(i))) for i in range(8))
    elif fault=="total":
        docker.frames.extend(save(file(str(i), b"a"*(1<<20))) for i in range(2))
    else:
        docker.frames.append(b'{"outputKey":"ignored",'+json.dumps(save(file("B.txt"))).encode()[1:])
    response = await client.post(ROUTE, json=dict(specification(), attachments=[], collectArtifacts=True))
    assert response.status_code==502 and "artifacts" not in response.json() and "ready" not in response.text
    assert docker.events[-1]=="rm" and not any(p.exists() for p in docker.paths)
