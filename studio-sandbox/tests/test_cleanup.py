"""Real broker paths with an in-memory engine. No host Docker, network or user data."""

import asyncio
import json
import os
import time
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import pytest

import test_session_service as sessions
from studio_sandbox import session_service
from studio_sandbox.executor import GVisorExecutor
from studio_sandbox.gateway import SandboxRejected
from studio_sandbox.workspaces import TTL, reap_workspaces
from test_sandbox import specification
from test_session_service import APPROVED, ANSWER, BASE, DONE, MODEL, PREVIEW, STEP, TURN

node = sessions.node


@pytest.fixture
def skill(monkeypatch):
    spec = specification()
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    return spec


@pytest.mark.parametrize("created", [False, True])
@pytest.mark.parametrize("session", [False, True])
async def test_failed_create_never_removes_by_name_and_confirmed_absence_frees_slot(
        node, skill, monkeypatch, session, created):
    monkeypatch.setattr(session_service, "MAX_SESSIONS", 1)
    command = GVisorExecutor.command
    name = None
    own_id = None

    async def fail_once(engine, *args):
        nonlocal name, own_id
        if args[0] == "create" and name is None:
            name = args[args.index("--name") + 1]
            # The execution name may already belong to another attempt.
            node.containers["f" * 64] = ("create", "--name", name, "--label", "studio.sandbox.attempt=foreign")
            if created:
                own_id = await command(engine, *args)
                raise TimeoutError()
            raise SandboxRejected("SANDBOX_ENGINE_COMMAND_FAILED")
        return await command(engine, *args)

    monkeypatch.setattr(GVisorExecutor, "command", fail_once)
    async with node.http(None if session else node.skill) as client:
        response = (await client.post(STEP, json=TURN) if session
                    else await client.post(APPROVED, json=skill, headers={PREVIEW: "1"}))
        assert response.status_code == 502 and not node.starts
        assert any(event[0] == "ps" for event in node.events)
        assert [e[-1] for e in node.events if e[0] == "rm"] == ([own_id] if created else [])
        if session:
            node.replies = [DONE]
            other = BASE.replace("d" * 64, "c" * 64)
            assert (await client.post(other + "/step", json=TURN)).json() == DONE
            assert (await client.delete(other)).is_success


@pytest.mark.parametrize("lookup", [TimeoutError(), "bad-id", "a" * 64 + "\n" + "b" * 64])
async def test_ambiguous_create_retains_ownership_until_lookup_confirms_absence(node, monkeypatch, lookup):
    monkeypatch.setattr(session_service, "MAX_SESSIONS", 1)
    command = GVisorExecutor.command
    attempts = []

    async def uncertain(engine, *args):
        if args[0] == "create":
            raise TimeoutError()
        if args[0] == "ps":
            attempts.append(args)
            if len(attempts) == 1:
                if isinstance(lookup, Exception):
                    raise lookup
                return lookup
        return await command(engine, *args)

    monkeypatch.setattr(GVisorExecutor, "command", uncertain)
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).status_code == 503
        assert (await client.post(STEP, json=TURN)).status_code == 409
        assert (await client.post(STEP.replace("d" * 64, "e" * 64), json=TURN)).status_code == 429
        assert (await client.delete(BASE)).is_success
        assert len(attempts) == 2 and attempts[0] == attempts[1]
        assert not node.starts and all(event[0] != "rm" for event in node.events)


async def test_lost_remove_receipt_reconciles_without_deleting_again(node, monkeypatch):
    command = GVisorExecutor.command
    removals = []

    async def lost_receipt(engine, *args):
        if args[0] == "rm":
            removals.append(args[-1])
            del node.containers[args[-1]]
            raise TimeoutError()
        return await command(engine, *args)

    node.replies = [DONE]
    monkeypatch.setattr(GVisorExecutor, "command", lost_receipt)
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).is_success
        assert (await client.delete(BASE)).status_code == 503
        assert (await client.delete(BASE)).is_success
    assert removals == [f"{1:064x}"]


async def test_reaper_keeps_expiring_sessions_then_resumes_workspace_cleanup(node, tmp_path, monkeypatch):
    directory = tmp_path.resolve() / "workspace"
    directory.mkdir(mode=0o700)
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(directory))
    monkeypatch.setattr(session_service, "REAP_INTERVAL", 0.01)
    monkeypatch.setattr(session_service, "PENDING_TTL", 0)
    node.replies = [MODEL]
    async with node.app.router.lifespan_context(node.app), node.http() as client:
        directory.chmod(0o750)
        try:
            snapshot = directory / ("a" * 64)
            snapshot.touch()
            old = time.time() - TTL - 1
            os.utime(snapshot, (old, old))
            assert (await client.post(STEP, json=TURN)).is_success
            async with asyncio.timeout(1):
                while node.events[-1][0] != "rm":
                    await asyncio.sleep(0.01)
            assert snapshot.exists()
        finally:
            directory.chmod(0o700)
        async with asyncio.timeout(1):
            while snapshot.exists():
                await asyncio.sleep(0.01)


async def test_pending_session_accepts_full_skill_deadline_plus_overhead(node, monkeypatch):
    now = 10
    monkeypatch.setattr(session_service, "time", SimpleNamespace(monotonic=lambda: now))
    node.replies = [MODEL, DONE]
    async with node.http() as client:
        assert (await client.post(STEP, json=TURN)).json() == MODEL
        now += 310
        assert (await client.post(STEP, json=ANSWER)).json() == DONE
        assert (await client.delete(BASE)).is_success


def test_bad_snapshot_does_not_block_cleanup_of_other_expired_files(tmp_path, monkeypatch):
    directory = tmp_path.resolve() / "workspace"
    directory.mkdir(mode=0o700)
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(directory))
    blocked, other = directory / ("a" * 64), directory / ("b" * 64)
    for snapshot in (blocked, other):
        snapshot.touch()
        old = time.time() - TTL - 1
        os.utime(snapshot, (old, old))
    unlink = Path.unlink

    def fail_one(path, *args, **kwargs):
        if path == blocked:
            raise PermissionError()
        return unlink(path, *args, **kwargs)

    with monkeypatch.context() as patch:
        patch.setattr(Path, "unlink", fail_one)
        patch.setattr(Path, "iterdir", lambda path: iter([blocked, other]))
        with pytest.raises(SandboxRejected, match="SANDBOX_WORKSPACE_CLEANUP_FAILED"):
            reap_workspaces()
    assert blocked.exists() and not other.exists()
    reap_workspaces()
    assert not blocked.exists()


def test_workspace_symlink_loop_is_rejected_without_resolving_outside(tmp_path, monkeypatch):
    directory = tmp_path.resolve() / "workspace"
    directory.symlink_to(directory)
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(directory))
    with pytest.raises(SandboxRejected, match="SANDBOX_WORKSPACE_INVALID"):
        reap_workspaces()
    assert directory.is_symlink()


@pytest.mark.parametrize("fault", ["create", "inspect", "start", "wait", "exit_inspect", "cleanup",
                                   "running", "different_exit", "oom", "confirmed", "deadline",
                                   "deadline_not_running", "deadline_cleanup"])
async def test_preview_only_attests_verified_guest_exit_or_deadline_after_cleanup(node, skill, monkeypatch, fault):
    command = GVisorExecutor.command
    deadline = fault.startswith("deadline")
    running = fault in {"running", "wait", "deadline", "deadline_cleanup"}
    state = {"Status": "running" if running else "exited", "Running": running,
             "Paused": False, "Restarting": False, "Dead": False, "OOMKilled": fault == "oom",
             "Error": "", "ExitCode": 2 if fault == "different_exit" else 1}
    skill["timeoutSeconds"] = 1

    async def engine_command(engine, *args):
        if args[0] == "inspect":
            if args[-1] == "{{json .State}}":
                if fault == "exit_inspect":
                    raise TimeoutError()
                return json.dumps(state)
            if fault == "inspect":
                raise TimeoutError()
            return json.dumps({"Runtime": "runsc", "NetworkMode": "none",
                               "ReadonlyRootfs": True, "Privileged": False})
        if args[0] == "create" and fault == "create":
            raise TimeoutError()
        if args[0] == "rm" and fault in {"cleanup", "deadline_cleanup"}:
            raise TimeoutError()
        return await command(engine, *args)

    async def start(*args, **kwargs):
        if fault == "start":
            raise TimeoutError()
        proc = SimpleNamespace(stdin=Mock(drain=AsyncMock()), stdout=asyncio.StreamReader(),
                               stderr=asyncio.StreamReader(), returncode=None if deadline or fault == "wait" else 1)
        proc.stdout.feed_eof()
        proc.stderr.feed_eof()

        async def wait():
            if proc.returncode is None:
                if fault == "wait":
                    raise TimeoutError()
                await asyncio.Event().wait()
            return proc.returncode

        proc.wait = wait
        proc.kill = lambda: setattr(proc, "returncode", -9)
        node.starts.append(proc)
        return proc

    monkeypatch.setattr(GVisorExecutor, "command", engine_command)
    monkeypatch.setattr(asyncio, "create_subprocess_exec", start)
    async with node.http(node.skill) as client:
        response = await client.post(APPROVED, json=skill, headers={PREVIEW: "1"})
    if fault in {"confirmed", "deadline"}:
        expected = "SKILL_PREVIEW_TIMEOUT" if deadline else "SKILL_PREVIEW_SCRIPT_FAILED"
        assert response.status_code == 422
        assert response.json() == {"executionId": skill["executionId"], "error": expected}
    else:
        assert response.status_code == 502 and response.json() == {"detail": "SANDBOX_EXECUTION_FAILED"}
    if deadline:
        assert node.starts[0].returncode == -9
    if fault in {"create", "inspect", "start"}:
        assert not node.starts
