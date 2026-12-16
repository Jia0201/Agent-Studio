"""Explicit build smoke test with synthetic inputs only. Never imported by the broker."""

import json
import os
from pathlib import Path
import resource
import secrets
import subprocess

import pytest

from studio_sandbox import session_probe as probe


def _set_limits():
    resource.setrlimit(resource.RLIMIT_NOFILE, (probe.JAVA_NOFILE, probe.JAVA_NOFILE))


def _invoke(tmp_path, request, *, guest=False):
    root = Path(os.environ["SESSION_PROBE_BUILD"]).resolve() / "studio-session-probe" / "image"
    java = Path(os.environ["JAVA_HOME"]).resolve() / "bin" / "java"
    assert (root / "worker.jar").is_file() and (root / "lib").is_dir()
    args = [*probe.COMMAND]
    args[args.index("-Duser.home=/tmp")] = "-Duser.home=" + str(tmp_path)
    args[args.index("-cp") + 1] = f"{root}/worker.jar:{root}/lib/*"
    if not guest:
        # The offline protocol test does not claim to be running under runsc.
        args[-1] = "io.agentstudio.sandbox.worker.SessionProbe"
    result = subprocess.run(
        [java, "-Djava.io.tmpdir=" + str(tmp_path), *args],
        input=json.dumps(request).encode() + b"\n", capture_output=True, timeout=probe.TIMEOUT,
        cwd=tmp_path, env={"HOME": str(tmp_path), "PATH": os.defpath}, preexec_fn=_set_limits)
    assert not list(tmp_path.iterdir())
    assert max(len(result.stderr), len(result.stdout)) <= probe.MAX_OUTPUT
    return result


@pytest.mark.parametrize("runtime", probe.RUNTIMES)
def test_worker_packaged_classpath_and_history(tmp_path, runtime):
    slot = probe.session_slot("test", "workspace", "user", "agent", "session", runtime)
    nonce = secrets.token_hex(16)
    request = {"version": probe.VERSION, "runtime": runtime, "slot": slot, "nonce": nonce}
    result = _invoke(tmp_path, request)
    assert result.returncode == 0
    probe._check_reply(result.stdout, runtime, slot, nonce)


def test_unexpected_data_is_rejected_without_echo(tmp_path):
    result = _invoke(tmp_path, {"unexpected": "do-not-echo"})
    assert result.returncode != 0 and not result.stdout
    assert result.stderr == b"SESSION_PROBE_FAILED\n"


def test_protected_entrypoint_refuses_host(tmp_path):
    request = {"version": probe.VERSION, "runtime": "pi", "slot": "a"*64, "nonce": "1"*32}
    result = _invoke(tmp_path, request, guest=True)
    assert result.returncode != 0 and not result.stdout
    assert result.stderr == b"SESSION_PROBE_GUEST_REJECTED\n"
