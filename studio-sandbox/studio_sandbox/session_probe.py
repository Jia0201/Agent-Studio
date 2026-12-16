"""只验证固定镜像中的三种离线会话，禁止传入工具、用户数据和运行参数。"""

import asyncio
import hashlib
import json
import os
import re
import secrets
import sys
from types import SimpleNamespace

from .executor import GVisorExecutor
from .gateway import SandboxRejected

VERSION = "session-probe/v1"
RUNTIMES = ("agentscope", "pi", "google-adk")
JAVA = "/opt/java/openjdk/bin/java"
COMMAND = ["-XX:ActiveProcessorCount=1", "-Xmx256m", "-Duser.home=/tmp",
           "-cp", "/opt/studio/worker.jar:/opt/studio/lib/*", "io.agentstudio.sandbox.worker.ContainerProbe"]
TIMEOUT = 60
MAX_OUTPUT = 4096
# The JVM retains many open classpath JARs. Script workers keep their limit of 128.
JAVA_NOFILE = 512
IMAGE_ENV = {"PATH", "HOME", "JAVA_HOME", "JAVA_VERSION", "LANG", "LANGUAGE", "LC_ALL"}


def session_slot(tenant, workspace, user, agent, session, runtime):
    fields = [tenant, workspace, user, agent, session, runtime]
    if runtime not in RUNTIMES or any(not isinstance(x, str) or not x.strip() for x in fields):
        raise SandboxRejected("SANDBOX_SESSION_SCOPE_INVALID")
    return hashlib.sha256(json.dumps(fields, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()


def _check_container(raw, container_id, image, *, runtime="runsc", command=COMMAND):
    row = json.loads(raw)
    host, config = row["HostConfig"], row["Config"]
    # Docker inherits ENV from the image even when create does not set any -e flags.
    env = config.get("Env")
    if not isinstance(env, list) or "HOME=/tmp" not in env or any(
            not isinstance(item, str) or "=" not in item or item.partition("=")[0] not in IMAGE_ENV
            for item in env) or len({item.partition("=")[0] for item in env}) != len(env):
        raise SandboxRejected("SANDBOX_ISOLATION_NOT_APPLIED")
    required = {
        "Runtime": runtime, "NetworkMode": "none", "ReadonlyRootfs": True, "Privileged": False,
        "CapDrop": ["ALL"], "PidsLimit": 64, "Memory": 512 << 20, "MemorySwap": 512 << 20,
        "NanoCpus": 1_000_000_000, "Tmpfs": {"/tmp": "rw,nosuid,nodev,noexec,size=67108864,mode=1777"},
    }
    if (row.get("Id") != container_id or row.get("Mounts") != []
            or any(host.get(k) != v for k, v in required.items())
            or any(host.get(k) for k in ("Binds", "Mounts", "VolumesFrom", "CapAdd", "Devices", "DeviceRequests"))
            or any(host.get(k) not in ("", "private") for k in ("PidMode", "IpcMode", "UTSMode", "UsernsMode"))
            or host.get("SecurityOpt") != ["no-new-privileges:true"]
            or host.get("LogConfig", {}).get("Type") != "none"
            or not {("nofile", JAVA_NOFILE, JAVA_NOFILE), ("core", 0, 0)} <= {
                (u["Name"], u["Soft"], u["Hard"]) for u in host.get("Ulimits", [])}
            or config.get("User") != "10001:10001" or config.get("Image") != image
            or config.get("Entrypoint") != [JAVA] or config.get("Cmd") != command
            or config.get("Tty") is not False or config.get("OpenStdin") is not True
            or config.get("Healthcheck", {}).get("Test") != ["NONE"]):
        raise SandboxRejected("SANDBOX_ISOLATION_NOT_APPLIED")


async def _bounded(stream):
    data = bytearray()
    while block := await stream.read(MAX_OUTPUT + 1):
        data.extend(block)
        if len(data) > MAX_OUTPUT:
            raise SandboxRejected("SANDBOX_OUTPUT_LIMIT_EXCEEDED")
    return bytes(data)


async def _exchange(engine, container_id, request):
    process = await asyncio.create_subprocess_exec(
        engine.docker, "--host", "unix:///var/run/docker.sock", "start", "--attach", "--interactive", container_id,
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
        env={"PATH": os.defpath}, limit=MAX_OUTPUT,
    )
    try:
        async with asyncio.timeout(TIMEOUT):
            process.stdin.write((json.dumps(request, separators=(",", ":")) + "\n").encode())
            await process.stdin.drain()
            process.stdin.close()
            try:
                async with asyncio.TaskGroup() as group:
                    output = group.create_task(_bounded(process.stdout))
                    group.create_task(_bounded(process.stderr))
                    code = await process.wait()
            except* SandboxRejected:
                raise SandboxRejected("SANDBOX_OUTPUT_LIMIT_EXCEEDED") from None
            if code != 0:
                raise SandboxRejected("SANDBOX_WORKER_FAILED")
            return output.result()
    except TimeoutError:
        raise SandboxRejected("SANDBOX_TIMEOUT") from None
    finally:
        if process.returncode is None:
            process.kill()
            await asyncio.wait_for(process.wait(), 5)


def _check_reply(raw, runtime, slot, nonce):
    proof = hashlib.sha256(f"first-{nonce}\nsecond-{nonce}".encode()).hexdigest()
    expected = {"version": VERSION, "runtime": runtime, "slot": slot, "turns": 2, "proof": proof}
    try:
        if raw.endswith(b"\n") and raw.count(b"\n") == 1:
            pairs = json.loads(raw.decode(), object_pairs_hook=list)
            if isinstance(pairs, list) and len(pairs) == len(expected) and all(type(p) is tuple for p in pairs):
                reply = dict(pairs)
                if reply == expected and type(reply["turns"]) is int:
                    return
    except (ValueError, RecursionError):
        pass
    raise SandboxRejected("SANDBOX_PROBE_REPLY_INVALID")


async def _probe(engine, image, runtime):
    nonce = secrets.token_hex(16)
    slot = session_slot("probe-tenant", "probe-space", "probe-user", "probe-agent", secrets.token_hex(16), runtime)
    request = {"version": VERSION, "runtime": runtime, "slot": slot, "nonce": nonce}
    name = "studio-session-probe-" + secrets.token_hex(16)
    args = engine.isolated_create_arguments(name, nofile=JAVA_NOFILE) + [
        "--no-healthcheck", "--entrypoint=" + JAVA, "-i", image, *COMMAND]
    # 创建命令超时或返回值损坏时仍以本次独占的随机名称清理，不采信无效返回值。
    target = name
    try:
        container_id = await engine.command(*args)
        if not re.fullmatch("[a-f0-9]{64}", container_id):
            raise SandboxRejected("SANDBOX_CONTAINER_ID_INVALID")
        target = container_id
        raw = await engine.command("inspect", container_id, "--format", "{{json .}}")
        _check_container(raw, container_id, image)
        _check_reply(await _exchange(engine, container_id, request), runtime, slot, nonce)
    finally:
        try:
            removed = await engine.command("rm", "--force", target)
        except Exception:
            raise SandboxRejected("SANDBOX_CLEANUP_FAILED") from None
        if removed != target:
            raise SandboxRejected("SANDBOX_CLEANUP_FAILED")


async def run():
    image = os.getenv("SESSION_PROBE_IMAGE", "")
    if not re.fullmatch(r"[a-z0-9][a-z0-9._:/-]{0,254}@sha256:[0-9a-f]{64}", image):
        raise SandboxRejected("SANDBOX_IMAGE_DIGEST_REQUIRED")
    approved = {item.strip() for item in os.getenv("SESSION_PROBE_APPROVED_IMAGES", "").split(",")}
    engine = GVisorExecutor(approved)
    await engine.preflight(SimpleNamespace(image=image))
    for runtime in RUNTIMES:
        await _probe(engine, image, runtime)


def main():
    try:
        if len(sys.argv) != 1:
            raise SandboxRejected("SANDBOX_ARGUMENTS_FORBIDDEN")
        asyncio.run(run())
    except Exception as error:
        code = str(error) if isinstance(error, SandboxRejected) else "SANDBOX_PROBE_FAILED"
        print(json.dumps({"version": VERSION, "status": "failed", "errorCode": code}))
        return 1
    print(json.dumps({"version": VERSION, "status": "passed", "runtimes": RUNTIMES, "turnsPerRuntime": 2}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
