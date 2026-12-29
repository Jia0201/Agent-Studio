"""离线合同测试。命令和工作进程均使用模拟实现。"""

import asyncio
import hashlib
import json
import os
import re
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import pytest

from studio_sandbox import session_probe as probe
from studio_sandbox.executor import GVisorExecutor
from studio_sandbox.gateway import SandboxRejected

IMAGE = "studio/test@sha256:" + "a" * 64
JAVA = "/opt/java/openjdk/bin/java"
CMD = ["-XX:ActiveProcessorCount=1", "-Xmx256m", "-Duser.home=/tmp",
       "-cp", "/opt/studio/worker.jar:/opt/studio/lib/*", "io.agentstudio.sandbox.worker.ContainerProbe"]


def test_image_and_controller_pin_the_same_checked_entrypoint():
    dockerfile = Path(__file__).resolve().parents[1] / "session-worker" / "Dockerfile"
    entry = [line for line in dockerfile.read_text().splitlines() if line.startswith("ENTRYPOINT ")]
    assert len(entry) == 1
    assert json.loads(entry[0].removeprefix("ENTRYPOINT ")) == [JAVA, *CMD] == [probe.JAVA, *probe.COMMAND]


def test_shared_response_fixture_matches_the_two_turn_challenge():
    fixture = Path(__file__).resolve().parents[2] / "studio-contracts" / "fixtures" / "session-probe.json"
    cases = {item["name"]: item["input"] for item in json.loads(fixture.read_text())}
    request = cases["request"]
    for name, reply in cases.items():
        raw = json.dumps(reply).encode() + b"\n"
        if name == "response":
            probe._check_reply(raw, request["runtime"], request["slot"], request["nonce"])
        else:
            with pytest.raises(SandboxRejected):
                probe._check_reply(raw, request["runtime"], request["slot"], request["nonce"])


@pytest.fixture
def engine(monkeypatch):
    monkeypatch.setenv("SESSION_PROBE_IMAGE", IMAGE)
    monkeypatch.setenv("SESSION_PROBE_APPROVED_IMAGES", IMAGE)
    monkeypatch.setenv("MODEL_TOKEN", "private-test-data")
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    monkeypatch.setattr("studio_sandbox.executor.shutil.which", lambda _: "/test/docker")
    state = SimpleNamespace(events=[], starts=[], requests=[], change=lambda response: response,
                            fail_cleanup=False, stall=False, exit=0, stderr=b"", mutate=lambda row: None,
                            runtime="runsc", invalid_id=False, create_timeout=False)
    async def command(_, *args, **kwargs):
        state.events.append(args)
        if args[0] == "info":
            return json.dumps({"runsc": {"path": state.runtime}})
        if args[0] == "image":
            return "{}"
        if args[0] == "create":
            if state.create_timeout:
                raise TimeoutError()
            assert {"--runtime=runsc", "--network=none", "--pull=never", "--read-only",
                    "--user=10001:10001", "--log-driver=none", "--cap-drop=ALL", "--ulimit=nofile=512:512",
                    "--security-opt=no-new-privileges:true", "--entrypoint=" + JAVA} <= set(args)
            assert args[-len(CMD) - 1:] == (IMAGE, *CMD)
            assert not any(x.startswith(("--mount", "--volume", "--env")) for x in args)
            return "invalid" if state.invalid_id else f"{len(state.starts) + 1:064x}"
        if args[0] == "ps":
            create = state.events[-2]
            assert create[0] == "create"
            assert args[args.index("--filter") + 1] == "label=" + create[create.index("--label") + 1]
            assert {"--all", "--no-trunc", "--format", "{{.ID}}"} <= set(args)
            return f"{len(state.starts) + 1:064x}"
        if args[0] == "inspect":
            row = {"Id": args[1], "Config": {"Image": IMAGE, "User": "10001:10001", "Entrypoint": [JAVA],
                   "Cmd": CMD, "OpenStdin": True, "Tty": False, "Healthcheck": {"Test": ["NONE"]},
                   "Env": ["HOME=/tmp", "JAVA_HOME=/opt/java/openjdk", "PATH=/usr/bin"]},
                   "Mounts": [], "HostConfig": {"Runtime": "runsc", "NetworkMode": "none", "Privileged": False,
                   "PidMode": "", "IpcMode": "private", "UTSMode": "", "UsernsMode": "",
                   "ReadonlyRootfs": True, "SecurityOpt": ["no-new-privileges:true"], "CapDrop": ["ALL"],
                   "Memory": 536870912, "MemorySwap": 536870912, "NanoCpus": 1000000000, "PidsLimit": 64,
                   "Ulimits": [{"Name": n, "Hard": v, "Soft": v} for n, v in [("core", 0), ("nofile", 512)]],
                   "Tmpfs": {"/tmp": "rw,nosuid,nodev,noexec,size=67108864,mode=1777"},
                   "LogConfig": {"Type": "none"}}}
            state.mutate(row)
            return json.dumps(row)
        assert args[:2] == ("rm", "--force")
        if state.fail_cleanup:
            raise SandboxRejected("SANDBOX_ENGINE_COMMAND_FAILED")
        return args[2]

    async def start(*args, **kwargs):
        assert args[:6] == ("/test/docker", "--host", "unix:///var/run/docker.sock", "start", "--attach", "--interactive")
        assert kwargs["env"] == {"PATH": os.defpath}
        proc = SimpleNamespace(stdin=Mock(drain=AsyncMock()), stdout=asyncio.StreamReader(),
                               stderr=asyncio.StreamReader(), returncode=None)
        def write(raw):
            request = json.loads(raw)
            assert set(request) == {"version", "runtime", "slot", "nonce"}
            assert request["version"] == "session-probe/v1"
            assert re.fullmatch("[a-f0-9]{32}", request["nonce"])
            assert re.fullmatch("[a-f0-9]{64}", request["slot"])
            state.requests.append(request.copy())
            nonce = request.pop("nonce")
            request["proof"] = hashlib.sha256(f"first-{nonce}\nsecond-{nonce}".encode()).hexdigest()
            data = state.change(dict(request, turns=2))
            if not state.stall:
                proc.stdout.feed_data(data if isinstance(data, bytes) else json.dumps(data).encode() + b"\n")
                proc.stdout.feed_eof()
                proc.stderr.feed_data(state.stderr)
                proc.stderr.feed_eof()
        async def wait():
            if state.stall and proc.returncode is None:
                await asyncio.Event().wait()
            if proc.returncode is None:
                proc.returncode = state.exit
            return proc.returncode
        proc.stdin.write = write
        proc.kill = lambda: setattr(proc, "returncode", -9)
        proc.wait = wait
        state.starts.append(proc)
        return proc
    monkeypatch.setattr(GVisorExecutor, "command", command)
    monkeypatch.setattr("studio_sandbox.session_probe.asyncio.create_subprocess_exec", start)
    return state


def test_slot_binds_all_identity_dimensions_and_uses_unambiguous_encoding():
    values = ["tenant", "space", "owner", "agent", "session", "pi"]
    original = probe.session_slot(*values)
    assert original == probe.session_slot(*values)
    assert all(original != probe.session_slot(*values[:i], "other", *values[i + 1:]) for i in range(5))
    assert original != probe.session_slot(*values[:-1], "google-adk")
    assert probe.session_slot("t/x", "y", *values[2:]) != probe.session_slot("t", "x/y", *values[2:])
    for i in range(6):
        with pytest.raises(SandboxRejected):
            probe.session_slot(*values[:i], " ", *values[i + 1:])
    with pytest.raises(SandboxRejected):
        probe.session_slot(*values[:-1], "unknown")


def test_script_worker_keeps_original_file_limit():
    assert "--ulimit=nofile=128:128" in GVisorExecutor.isolated_create_arguments("skill")


def test_happy_path_three_disposable_containers_and_redacted_cli(engine, monkeypatch, capsys):
    monkeypatch.setattr("sys.argv", ["probe"])
    assert probe.main() == 0
    result = json.loads(capsys.readouterr().out)
    assert result == {"version": "session-probe/v1", "status": "passed", "turnsPerRuntime": 2,
                      "runtimes": ["agentscope", "pi", "google-adk"]}
    assert [r["runtime"] for r in engine.requests] == result["runtimes"]
    assert len({r["slot"] for r in engine.requests}) == 3
    assert len({r["nonce"] for r in engine.requests}) == 3
    assert all(p.stdin.close.call_count == 1 for p in engine.starts)
    assert [c[0] for c in engine.events if c[0] in ("create", "inspect", "rm")] == ["create", "inspect", "rm"] * 3
    assert [c[-1] for c in engine.events if c[0] == "rm"] == [f"{x:064x}" for x in (1, 2, 3)]


@pytest.mark.parametrize("fault", ["os", "unapproved", "mutable", "runtime"])
async def test_preflight_failures_never_create_containers(engine, monkeypatch, fault):
    if fault == "os":
        monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Darwin")
    elif fault == "unapproved":
        monkeypatch.delenv("SESSION_PROBE_APPROVED_IMAGES")
        monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", IMAGE)
    elif fault == "mutable":
        monkeypatch.setenv("SESSION_PROBE_IMAGE", "studio/test:latest")
        monkeypatch.setenv("SESSION_PROBE_APPROVED_IMAGES", "studio/test:latest")
    else:
        engine.runtime = "runc"
    with pytest.raises(SandboxRejected):
        await probe.run()
    assert not engine.starts and all(c[0] == "info" for c in engine.events)


@pytest.mark.parametrize("key,value", [("Runtime", "runc"), ("NetworkMode", "bridge"), ("Privileged", True),
    ("ReadonlyRootfs", False), ("CapAdd", ["SYS_ADMIN"]), ("CapDrop", []), ("SecurityOpt", []),
    ("Memory", 0), ("PidsLimit", 0), ("NanoCpus", 0), ("MemorySwap", 0), ("Ulimits", []),
    ("Tmpfs", {}), ("LogConfig", {"Type": "json-file"}), ("Binds", ["unexpected"]),
    ("PidMode", "host"), ("IpcMode", "host"), ("UTSMode", "host"), ("UsernsMode", "host")])
async def test_container_inspect_mismatch_never_starts_and_always_cleans_up(engine, key, value):
    engine.mutate = lambda row: row["HostConfig"].update({key: value})
    with pytest.raises(SandboxRejected):
        await probe.run()
    assert not engine.starts and engine.events[-1][0] == "rm"


@pytest.mark.parametrize("change", [lambda row: row.update(Mounts=[{"Type": "bind"}]),
    lambda row: row["Config"].update(User="0"), lambda row: row["Config"].update(Entrypoint=["sh"]),
    lambda row: row["Config"].update(Cmd=[]), lambda row: row["Config"].update(Image="other"),
    lambda row: row["Config"].update(Env=["HOME=/tmp", "MODEL_TOKEN=private-test-data"]),
    lambda row: row["Config"].update(Env=["HOME=/tmp", "JAVA_TOOL_OPTIONS=-version"]),
    lambda row: row["Config"].update(Env=["HOME=/tmp", "HOME=/etc"])])
async def test_rejects_unexpected_container_or_image_settings(engine, change):
    engine.mutate = change
    with pytest.raises(SandboxRejected):
        await probe.run()
    assert not engine.starts and engine.events[-1][0] == "rm"


@pytest.mark.parametrize("change", [lambda r: dict(r, runtime="unknown"), lambda r: dict(r, slot="0"*64),
    lambda r: dict(r, proof="0"*64), lambda r: dict(r, extra=True), lambda r: dict(r, turns=1),
    lambda r: dict(r, turns=2.0), lambda r: b"{}\n{}\n", lambda r: b"x"*8192, lambda r: b"\xff",
    lambda r: b'{"turns":2,' + json.dumps(r).encode()[1:] + b"\n"])
async def test_bad_reply_stops_batch_and_cleans_up(engine, change):
    engine.change = change
    with pytest.raises(SandboxRejected):
        await probe.run()
    assert len(engine.starts) == 1 and engine.events[-1][0] == "rm"


@pytest.mark.parametrize("fault", ["cleanup", "exit", "stderr", "invalid_id", "timeout"])
async def test_failure_or_timeout_never_passes(engine, monkeypatch, fault):
    engine.fail_cleanup = fault == "cleanup"
    engine.exit = 1 if fault == "exit" else 0
    engine.stderr = b"x"*8192 if fault == "stderr" else b""
    engine.invalid_id = fault == "invalid_id"
    engine.stall = fault == "timeout"
    if engine.stall:
        monkeypatch.setattr(probe, "TIMEOUT", 0.05)
    with pytest.raises(SandboxRejected):
        await probe.run()
    assert engine.events[-1][0] == "rm" and engine.events[-1][-1] != "invalid"
    if engine.stall:
        assert engine.starts[0].returncode == -9


async def test_ambiguous_create_recovers_exact_container_by_attempt_label(engine):
    engine.create_timeout = True
    with pytest.raises(TimeoutError):
        await probe.run()
    create, lookup, cleanup = engine.events[-3:]
    name = create[create.index("--name") + 1]
    assert re.fullmatch("studio-session-probe-[0-9a-f]{32}", name)
    assert re.fullmatch(r"studio\.sandbox\.attempt=[0-9a-f]{32}", create[create.index("--label") + 1])
    assert lookup[0] == "ps"
    assert not engine.starts and cleanup == ("rm", "--force", f"{1:064x}")


@pytest.mark.parametrize("argv", [["probe"], ["probe", "private-test-data"]])
def test_cli_never_echoes_extra_arguments_or_worker_errors(engine, monkeypatch, capsys, argv):
    monkeypatch.setattr("sys.argv", argv)
    engine.change = lambda _: b"private-test-data"
    assert probe.main() != 0
    captured = capsys.readouterr()
    assert "private-test-data" not in captured.out + captured.err
    assert json.loads(captured.out)["status"] == "failed"
    if len(argv) > 1:
        assert not engine.events
