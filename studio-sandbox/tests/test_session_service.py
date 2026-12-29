"""Synthetic credentials, ASGI, Docker CLI and worker streams. Never start a daemon."""

import asyncio
import json
import os
import secrets
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import httpx
import pytest

from studio_sandbox import app as broker
from studio_sandbox.app import create_app
from studio_sandbox import session_service
from studio_sandbox.executor import GVisorExecutor
from test_sandbox import specification

IMAGE = "studio/demo@sha256:" + "a" * 64
LOCAL = "sha256:" + "b" * 64
READY = "/internal/sandbox/ready"
BASE = "/internal/sandbox/sessions/" + "d" * 64
STEP = BASE + "/step"
APPROVED = "/internal/sandbox/approved-executions"
PREVIEW = "X-Studio-Skill-Preview"
FRAMES = json.loads((Path(__file__).resolve().parents[2] / "studio-contracts/fixtures/session-sandbox.json").read_text())
TURN, MODEL, ANSWER, TOOL, RESULT, DONE, FAILED, INVALID = [entry["frame"] for entry in FRAMES]
JAVA = "/opt/java/openjdk/bin/java"
COMMAND = ["-XX:ActiveProcessorCount=1", "-Xmx256m", "-Duser.home=/tmp",
           "-cp", "/opt/studio/worker.jar:/opt/studio/lib/*", "io.agentstudio.sandbox.worker.ContainerSession"]


@pytest.fixture
def node(monkeypatch):
    state = SimpleNamespace(events=[], client="127.0.0.1", server="127.0.0.1", containers={},
                            starts=[], frames=[], replies=[], mutate=lambda row: None, fail_cleanup=False,
                            token=secrets.token_hex(32), skill=secrets.token_hex(32))
    monkeypatch.setenv("STUDIO_ENV", "production")
    monkeypatch.delenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", raising=False)
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_TOKEN", state.token)
    monkeypatch.setenv("SKILL_SANDBOX_AUTH_KEY", state.skill)
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_IMAGE", IMAGE)
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_APPROVED_IMAGES", IMAGE)
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    monkeypatch.setattr("studio_sandbox.executor.shutil.which", lambda name: "/test/docker")

    async def command(engine, *args, **kwargs):
        state.events.append(args)
        if args[0] == "info":
            return json.dumps({"runsc": {"path": "runsc"}, "runc": {"path": "runc"}})
        if args[0] == "image":
            return "{}"
        if args[0] == "create":
            cid = f"{len(state.containers) + 1:064x}"
            state.containers[cid] = args
            return cid
        if args[0] == "ps":
            assert {"--all", "--no-trunc", "--format", "{{.ID}}"} <= set(args)
            query = args[args.index("--filter") + 1]
            assert query.startswith("label=studio.sandbox.attempt=")
            return "\n".join(cid for cid, create in state.containers.items()
                             if create[create.index("--label") + 1] == query.removeprefix("label="))
        if args[0] == "inspect":
            args0 = state.containers[args[1]]
            runtime = "runc" if "--runtime=runc" in args0 else "runsc"
            row = {"Id": args[1], "Config": {"Image": args0[-len(COMMAND)-1], "User": "10001:10001",
                "Entrypoint": [JAVA], "Cmd": COMMAND, "OpenStdin": True, "Tty": False,
                "Healthcheck": {"Test": ["NONE"]}, "Env": ["HOME=/tmp"]}, "Mounts": [],
                "HostConfig": {"Runtime": runtime, "NetworkMode": "none", "Privileged": False,
                    "PidMode": "", "IpcMode": "private", "UTSMode": "", "UsernsMode": "",
                    "ReadonlyRootfs": True, "SecurityOpt": ["no-new-privileges:true"], "CapDrop": ["ALL"],
                    "Memory": 536870912, "MemorySwap": 536870912, "NanoCpus": 1000000000, "PidsLimit": 64,
                    "Ulimits": [{"Name": n, "Hard": v, "Soft": v} for n, v in [("core", 0), ("nofile", 512)]],
                    "Tmpfs": {"/tmp": "rw,nosuid,nodev,noexec,size=67108864,mode=1777"},
                    "LogConfig": {"Type": "none"}}}
            state.mutate(row)
            return json.dumps(row)
        if args[0] == "rm":
            return "" if state.fail_cleanup else args[-1]
        raise AssertionError()

    async def start(*args, **options):
        assert args[:2] == ("/test/docker", "--host") and args[2].startswith("unix://")
        assert args[-1] in state.containers
        assert options["env"] == {"PATH": os.defpath}
        proc = SimpleNamespace(returncode=None, stdin=Mock(drain=AsyncMock()), stdout=asyncio.StreamReader(),
                               wait=AsyncMock(return_value=-9))
        def write(data):
            state.frames.append(json.loads(data))
            reply = state.replies.pop(0)
            if reply is not None:
                proc.stdout.feed_data(reply if isinstance(reply, bytes) else json.dumps(reply).encode() + b"\n")
        proc.stdin.write = write
        proc.kill = lambda: setattr(proc, "returncode", -9)
        state.starts.append(proc)
        return proc

    monkeypatch.setattr(GVisorExecutor, "command", command)
    monkeypatch.setattr("asyncio.create_subprocess_exec", start)
    app = create_app()
    state.app = app

    def client(token=None):
        transport = httpx.ASGITransport(app=app, client=(state.client, 1234))
        return httpx.AsyncClient(transport=transport, base_url=f"http://{state.server}",
            headers={"Authorization": "Bearer " + (token or state.token)})
    state.http = client
    return state


async def test_ready_requires_distinct_service_identity_and_preflight(node, monkeypatch):
    async with node.http(node.skill) as client:
        for method, path in (("GET", READY), ("POST", STEP), ("DELETE", BASE)):
            assert (await client.request(method, path)).status_code == 401
    assert not node.events
    async with node.http() as client:
        assert (await client.get(READY)).json() == {"status": "ready", "runtime": "runsc"}
        assert [c[0] for c in node.events] == ["info", "image"]
        monkeypatch.setenv("STUDIO_SESSION_SANDBOX_TOKEN", node.skill)
        assert (await client.get(READY)).status_code == 503
        monkeypatch.delenv("STUDIO_SESSION_SANDBOX_TOKEN")
        assert (await client.get(READY)).status_code == 503
        assert len(node.events) == 2


def development(monkeypatch):
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true")
    monkeypatch.setenv("STUDIO_ENV", "test")
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Darwin")
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_IMAGE", LOCAL)
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_APPROVED_IMAGES", LOCAL)


@pytest.mark.parametrize("case", ["ok", "production", "remote", "forwarded", "listener", "no_opt_in", "unapproved"])
async def test_native_docker_only_for_explicit_local_testing(node, monkeypatch, case):
    development(monkeypatch)
    if case == "production":
        monkeypatch.setenv("STUDIO_ENV", "production")
    if case == "remote":
        node.client = "192.0.2.1"
    if case == "listener":
        node.server = "0.0.0.0"
    if case == "no_opt_in":
        monkeypatch.delenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER")
    if case == "unapproved":
        monkeypatch.setenv("STUDIO_SESSION_SANDBOX_APPROVED_IMAGES", IMAGE)
    async with node.http() as client:
        response = await client.get(READY, headers={"X-Forwarded-For": "127.0.0.1"} if case == "forwarded" else {})
        if case == "ok":
            assert response.json() == {"status": "ready", "runtime": "runc"}
        else:
            assert response.status_code >= 400 and not node.events


@pytest.mark.parametrize("local", [True, False])
async def test_whole_session_reuses_verified_container_until_deleted(node, monkeypatch, local):
    if local:
        development(monkeypatch)
    first = dict(TURN, init={**TURN["init"], "tools": [
        {"name": "lookup", "description": "demo", "parametersSchema": {}}]})
    next_turn = {"op": "turn", "runtime": "pi", "text": "next", "id": "c"*32}
    node.replies = [MODEL, TOOL, DONE, dict(DONE, id=next_turn["id"])]
    frames = [first, ANSWER, RESULT, next_turn]
    async with node.http() as client:
        rejected = await client.post(STEP, json=first, headers={"X-Required-Runtime": "runsc" if local else "runc"})
        assert rejected.status_code == 409 and not node.events
        client.headers["X-Required-Runtime"] = "runc" if local else "runsc"
        for frame, reply in zip(frames, node.replies.copy()):
            response = await client.post(STEP, json=frame)
            assert response.json() == reply
            assert response.headers["X-Sandbox-Runtime"] == client.headers["X-Required-Runtime"]
        assert node.frames == frames
        assert len(node.starts) == 1
        cid, args = next(iter(node.containers.items()))
        assert args[-len(COMMAND)-1:] == (LOCAL if local else IMAGE, *COMMAND)
        assert {"--runtime=runc" if local else "--runtime=runsc", "--pull=never", "--read-only",
                "--entrypoint=" + JAVA, "--network=none", "--cap-drop=ALL", "--log-driver=none"} <= set(args)
        assert not any(k.startswith(("--env", "--mount", "--volume")) for k in args)
        assert (await client.delete(BASE)).is_success
        assert node.events[-1] == ("rm", "--force", cid)
        assert not (await client.post(STEP, json=next_turn)).is_success
        assert len(node.starts) == 1


@pytest.mark.parametrize("local", [True, False])
async def test_approved_execution_is_opt_in_private_deny_only(node, monkeypatch, local):
    spec = specification()
    if local:
        development(monkeypatch)
        spec["image"] = LOCAL
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    monkeypatch.delenv("STUDIO_SKILL_SANDBOX_ENABLED", raising=False)
    executed = []

    async def execute(engine, validated, report, save_artifact=None):
        await engine.preflight(validated)
        assert save_artifact is None
        executed.append(engine.runtime)
        return {"status": "succeeded", "exitCode": 0, "stdout": "demo", "stderr": "sensitive"}

    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        assert (await client.post(APPROVED, json=spec)).status_code == 503
        monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
        async with node.http() as wrong:
            assert (await wrong.post(APPROVED, json=spec)).status_code == 401
        for body in (dict(spec, network=dict(spec["network"], mode="approved_https")),
                     dict(spec, image="unknown"), dict(spec, arbitrary="sensitive"),
                     dict(spec, image=IMAGE if local else LOCAL)):
            response = await client.post(APPROVED, json=body)
            assert not response.is_success and "sensitive" not in response.text
        assert not executed and not node.events
        success = await client.post(APPROVED, json=spec)
        assert success.json() == {"status": "succeeded", "exitCode": 0, "stdout": "demo"}
        assert executed == ["runc" if local else "runsc"]


@pytest.mark.parametrize("local", [True, False])
@pytest.mark.parametrize(("result", "error"), [
    ({"status": "failed", "exitCode": 1}, "SKILL_PREVIEW_SCRIPT_FAILED"),
    ({"status": "failed", "exitCode": 124}, "SKILL_PREVIEW_SCRIPT_FAILED"),
    ({"status": "timed_out", "errorCode": "SANDBOX_TIMEOUT"}, "SKILL_PREVIEW_TIMEOUT"),
    ({"status": "succeeded", "exitCode": 0}, None),
])
async def test_skill_preview_returns_only_confirmed_receipt_or_normal_success(node, monkeypatch, local, result, error):
    spec = specification()
    if local:
        development(monkeypatch)
        spec["image"] = LOCAL
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    execute = AsyncMock(return_value=dict(result, stdout="demo", stderr="private", executionId="untrusted"))
    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        response = await client.post(APPROVED, json=spec, headers={PREVIEW: "1"})
    execute.assert_awaited_once()
    assert response.headers.get_list("X-Sandbox-Runtime") == ["runc" if local else "runsc"]
    if error:
        assert response.status_code == 422
        assert response.json() == {"executionId": spec["executionId"], "error": error}
    else:
        assert response.status_code == 200
        assert response.json() == {"status": "succeeded", "exitCode": 0, "stdout": "demo"}


@pytest.mark.parametrize(("headers", "artifacts"), [
    ([], False), (["0"], False), (["1", "1"], False), (["1", "0"], False), (["1, 1"], False), (["1"], True),
])
@pytest.mark.parametrize("result", [
    {"status": "failed", "exitCode": 1}, {"status": "timed_out", "errorCode": "SANDBOX_TIMEOUT"},
])
async def test_skill_preview_needs_unique_opt_in_and_no_artifact_collection(node, monkeypatch, headers, artifacts, result):
    spec = specification()
    if artifacts:
        spec.update(collectArtifacts=True, attachments=[])
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    execute = AsyncMock(return_value=result)
    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        response = await client.post(APPROVED, json=spec, headers=[(PREVIEW, value) for value in headers])
    execute.assert_awaited_once()
    assert response.status_code == 502 and "X-Sandbox-Runtime" not in response.headers
    assert response.json() == {"detail": "SANDBOX_EXECUTION_FAILED"}


@pytest.mark.parametrize("result", [
    *({"status": "failed", "exitCode": code} for code in (None, False, True, 0, -1, 125, 137, 1.0, "1")),
    {"status": "timed_out"}, {"status": "timed_out", "errorCode": "OTHER"},
    {"status": "unknown", "exitCode": 1, "errorCode": "SANDBOX_TIMEOUT"},
    TimeoutError("private"), RuntimeError("private"),
])
async def test_skill_preview_never_attests_unknown_outcomes_or_node_exceptions(node, monkeypatch, result):
    spec = specification()
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    execute = AsyncMock(side_effect=[result])
    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        response = await client.post(APPROVED, json=spec, headers={PREVIEW: "1"})
    execute.assert_awaited_once()
    assert response.status_code == 502 and "X-Sandbox-Runtime" not in response.headers
    assert response.json() == {"detail": "SANDBOX_EXECUTION_FAILED"}


async def test_delete_during_wait_cancels_only_the_old_container(node):
    node.replies = [None, DONE]
    async with node.http() as client:
        waiting = asyncio.create_task(client.post(STEP, json=TURN))
        async with asyncio.timeout(1):
            while not node.frames:
                await asyncio.sleep(0)
        assert (await client.post(STEP, json=TURN)).status_code == 409
        assert (await client.delete(BASE)).is_success
        assert (await client.post(STEP, json=TURN)).is_success
        assert (await waiting).status_code == 409
        assert [c for c in node.events if c[0] == "rm"] == [("rm", "--force", f"{1:064x}")]
        assert node.starts[0].returncode == -9 and node.starts[1].returncode is None
        assert (await client.delete(BASE)).is_success


@pytest.mark.parametrize("pending", [True, False])
async def test_expired_session_is_destroyed_and_cannot_silently_restart(node, monkeypatch, pending):
    now = 10
    monkeypatch.setattr(session_service, "time", SimpleNamespace(monotonic=lambda: now))
    node.replies = [MODEL if pending else DONE]
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).is_success
        now += session_service.PENDING_TTL if pending else session_service.IDLE_TTL
        assert (await client.post(STEP, json=ANSWER if pending else TURN)).status_code == 409
        assert node.events[-1][0] == "rm" and len(node.starts) == 1


async def test_only_loopback_can_delete_local_session_even_when_unknown(node, monkeypatch):
    development(monkeypatch)
    node.client = "192.0.2.1"
    async with node.http() as client:
        assert (await client.delete(BASE)).status_code == 403


async def test_failed_cleanup_is_not_success_and_blocks_slot_until_confirmed(node):
    node.replies = [DONE]
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).is_success
        node.fail_cleanup = True
        assert (await client.delete(BASE)).status_code == 503
        assert (await client.post(STEP, json=TURN)).status_code == 409
        assert len(node.starts) == 1
        node.fail_cleanup = False
        assert (await client.delete(BASE)).is_success


async def test_misordered_id_runtime_and_unknown_fields_do_not_enter_worker(node):
    node.replies = [MODEL, DONE]
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).is_success
        for invalid in (INVALID, DONE, TURN, RESULT, dict(ANSWER, id="b"*32), dict(ANSWER, extra="sensitive"),
                        dict(ANSWER, value=dict(ANSWER["value"], endpoint="sensitive"))):
            reply = await client.post(STEP, json=invalid)
            assert reply.status_code in {409, 422} and "sensitive" not in reply.text
        assert node.frames == [TURN]
        assert (await client.post(STEP, json=ANSWER)).is_success
        for turn in (dict(TURN, id="b"*32), {**TURN, "init": None}, {k: v for k, v in TURN.items() if k != "init"},
                     {"op": "turn", "id": "b"*32, "runtime": "google-adk", "text": "different"}):
            assert (await client.post(STEP, json=turn)).status_code == 409
        assert node.frames == [TURN, ANSWER]
        assert (await client.delete(BASE)).is_success


@pytest.mark.parametrize("reply", [dict(DONE, id="0"*32), FAILED, INVALID, TOOL, {"op": "done"}, None,
                                 b"x"*(2**20+1), b'{"op":"done","op":"model"}\n', dict(DONE, token="sensitive")],
                         ids=["id", "failed", "op", "unbound-tool", "incomplete", "timeout", "limit", "duplicate", "extra"])
async def test_failed_exchange_destroys_worker_and_never_echoes_data(node, monkeypatch, reply):
    monkeypatch.setattr(session_service, "STEP_TIMEOUT", 0.05)
    node.replies = [reply]
    async with node.http() as client:
        result = await client.post(STEP, json=TURN)
        assert result.status_code == 502 and "sensitive" not in result.text
        assert node.events[-1][0] == "rm"
        assert node.starts[0].returncode == -9


async def test_container_settings_verified_before_start_and_no_runtime_fallback(node):
    node.mutate = lambda row: row["HostConfig"].update(Runtime="runc")
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).status_code == 502
        assert not node.starts and node.events[-1][0] == "rm"


@pytest.mark.parametrize("profile", ["development", "test", "production"])
def test_node_entrypoint_uses_existing_port_one_worker_and_no_forwarding(node, monkeypatch, profile):
    config = Path(__file__).resolve().parents[1] / "config" / (profile + ".env")
    settings = dict(line.split("=", 1) for line in config.read_text().splitlines()
                    if line and not line.startswith("#"))
    for name, value in settings.items():
        monkeypatch.setenv(name, value)
    monkeypatch.setenv("STUDIO_ENV", profile)
    monkeypatch.setenv("WEB_CONCURRENCY", "3")
    run = Mock()
    monkeypatch.setattr("uvicorn.run", run)
    broker.serve()
    opts = run.call_args.kwargs
    assert opts["port"] == 8092 and opts["workers"] == 1
    assert not opts["access_log"] and not opts["proxy_headers"]
    assert settings["STUDIO_SESSION_SANDBOX_LOCAL_DOCKER"] == "false"
    assert settings["STUDIO_SKILL_SANDBOX_ENABLED"] == "false"
    assert not {"SKILL_SANDBOX_AUTH_KEY", "STUDIO_SESSION_SANDBOX_TOKEN"} & settings.keys()
    monkeypatch.setenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true")
    monkeypatch.setenv("UVICORN_HOST", "0.0.0.0")
    with pytest.raises(SystemExit):
        broker.serve()
    assert run.call_count == 1


async def test_lifespan_reaps_expired_slots_without_another_http_request(node, monkeypatch):
    monkeypatch.setattr(session_service, "REAP_INTERVAL", 0.01)
    monkeypatch.setattr(session_service, "PENDING_TTL", 0)
    node.replies = [MODEL]
    async with node.app.router.lifespan_context(node.app), node.http() as client:
        assert (await client.post(STEP, json=TURN)).is_success
        async with asyncio.timeout(1):
            while node.events[-1][0] != "rm":
                await asyncio.sleep(.01)
        assert (await client.post(STEP, json=ANSWER)).status_code == 409
        assert node.starts[0].returncode == -9


async def test_distinct_slots_share_neither_pending_results_nor_containers(node, monkeypatch):
    monkeypatch.setattr(session_service, "MAX_SESSIONS", 2)
    other = STEP.replace("d"*64, "e"*64)
    third = STEP.replace("d"*64, "f"*64)
    node.replies = [MODEL, dict(MODEL, id="b"*32), DONE]
    async with node.app.router.lifespan_context(node.app), node.http() as client:
        assert (await client.post(STEP, json=TURN)).is_success
        assert (await client.post(other, json=dict(TURN, id="b"*32))).is_success
        assert (await client.post(other, json=ANSWER)).status_code == 409
        assert (await client.post(third, json=TURN)).status_code == 429
        assert len(node.starts) == 2 and len(node.frames) == 2
        assert (await client.post(STEP, json=ANSWER)).json() == DONE
    assert sorted(c[-1] for c in node.events if c[0] == "rm") == sorted(node.containers)
    assert all(p.returncode == -9 for p in node.starts)


async def test_cancelling_http_handler_destroys_inflight_worker(node):
    node.replies = [None]
    async with node.http() as client:
        task = asyncio.create_task(client.post(STEP, json=TURN))
        async with asyncio.timeout(1):
            while not node.frames:
                await asyncio.sleep(0)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert node.events[-1][0] == "rm"
        assert node.starts[0].returncode == -9


async def test_bad_input_and_worker_errors_do_not_echo_secret_or_log_content(node, caplog, capsys):
    marker = secrets.token_hex(32)
    node.replies = [marker.encode() + b"\n"]
    async with node.http() as client:
        foreign = dict(TURN, init=dict(TURN["init"], headers={"auth": marker}))
        payloads = [b'{"op":"turn","op":"turn"}', b"x"*(2**20+1), b"{}", json.dumps(foreign).encode()]
        results = [await client.post(STEP, content=bad) for bad in payloads]
        results.append(await client.post(STEP + "?args=x", json=TURN))
        assert not node.events and all(r.status_code in {413, 422} for r in results)
        results.append(await client.post(STEP, json=TURN))
        assert results[-1].status_code == 502
    captured = capsys.readouterr()
    data = caplog.text + captured.out + captured.err + "".join(r.text for r in results)
    assert not any(value in data for value in [marker, node.token, node.skill])


@pytest.mark.parametrize(("exit_code", "status"), [(1, 422), (125, 502), (137, 502), (True, 502)])
async def test_program_errors_are_bounded_and_separate_from_skills(node, monkeypatch, exit_code, status):
    from test_programs import program
    spec = program("main.py", "raise ValueError()", "c" * 64)
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    execute = AsyncMock(return_value={"status": "failed", "exitCode": exit_code, "stdout": "private",
        "stderr": 'File "/skill/main.py", line 4\nFileNotFoundError: private data'})
    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        response = await client.post(APPROVED, json=spec, headers={"X-Studio-Program": "1"})
        assert response.status_code == status
        assert "private" not in response.text and "/skill" not in response.text
        if status == 422:
            assert response.json() == {"error": "FILE_NOT_FOUND", "line": 4, "executionId": spec["executionId"]}
        assert (await client.post(APPROVED, json=spec)).status_code == 502
        assert (await client.post(APPROVED, json=spec, headers={"X-Studio-Program": "1", PREVIEW: "1"})).status_code == 403
