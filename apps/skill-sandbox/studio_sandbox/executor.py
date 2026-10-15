"""固定 argv 启动 gVisor；隔离不可用时拒绝，绝不退回宿主 Python。"""

import asyncio
import json
import os
import platform
import re
import shutil
import tempfile
from pathlib import Path

from .contracts import ExecutionSpec
from .gateway import ApprovedGateway, SandboxRejected


class GVisorExecutor:
    def __init__(self, approved_images: set[str]):
        self.approved_images = approved_images
        self.docker = shutil.which("docker")

    async def command(self, *args, timeout=10):
        if not self.docker:
            raise SandboxRejected("SANDBOX_DOCKER_UNAVAILABLE")
        process = await asyncio.create_subprocess_exec(
            self.docker, "--host", "unix:///var/run/docker.sock", *args,
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
            env={"PATH": os.defpath},
        )
        try:
            stdout, _stderr = await asyncio.wait_for(process.communicate(), timeout)
        except BaseException:
            if process.returncode is None:
                process.kill()
            await process.wait()
            raise
        if process.returncode != 0:
            raise SandboxRejected("SANDBOX_ENGINE_COMMAND_FAILED")
        if len(stdout) > 1024 * 1024:
            raise SandboxRejected("SANDBOX_ENGINE_RESPONSE_TOO_LARGE")
        return stdout.decode().strip()

    async def preflight(self, spec):
        if platform.system() != "Linux":
            raise SandboxRejected("SANDBOX_REQUIRES_LINUX_GVISOR")
        if spec.image not in self.approved_images:
            raise SandboxRejected("SANDBOX_ENVIRONMENT_NOT_APPROVED")
        runtimes = json.loads(await self.command("info", "--format", "{{json .Runtimes}}"))
        runtime = runtimes.get("runsc")
        if not runtime or Path(str(runtime.get("path", ""))).name != "runsc":
            raise SandboxRejected("SANDBOX_GVISOR_UNAVAILABLE")
        arguments = runtime.get("runtimeArgs", runtime.get("args", [])) or []
        if not isinstance(arguments, list) or not all(isinstance(value, str) for value in arguments):
            raise SandboxRejected("SANDBOX_RUNTIME_CONFIG_INVALID")
        if any(argument in {"--network=host", "-network=host"}
               or (argument in {"--network", "-network"} and index + 1 < len(arguments) and arguments[index + 1] == "host")
               for index, argument in enumerate(arguments)):
            raise SandboxRejected("SANDBOX_HOST_NETWORK_FORBIDDEN")
        # --pull=never 保证任务不能现场下载未经审核的依赖环境。
        configuration = json.loads(await self.command("image", "inspect", spec.image, "--format", "{{json .Config}}"))
        # Dockerfile VOLUME 会额外挂可写匿名卷，绕过只读根目录和 /tmp 容量限制。
        if not isinstance(configuration, dict) or configuration.get("Volumes"):
            raise SandboxRejected("SANDBOX_IMAGE_VOLUMES_FORBIDDEN")

    def create_arguments(self, spec, package_path, name):
        return ["create", "--pull=never", "--runtime=runsc", "--name", name,
            "--network=none", "--read-only", "--cap-drop=ALL",
            "--security-opt=no-new-privileges:true", "--user=10001:10001",
            "--pids-limit=64", "--memory=512m", "--memory-swap=512m", "--cpus=1",
            "--ulimit=nofile=128:128", "--ulimit=core=0:0", "--log-driver=none",
            "--tmpfs=/tmp:rw,nosuid,nodev,noexec,size=67108864,mode=1777",
            "--mount", f"type=bind,source={package_path},target=/skill,readonly",
            "--entrypoint=python", "-i", spec.image, "-I", "-B", "/opt/studio/runner.py"]

    async def execute(self, spec: ExecutionSpec, report, save_artifact=None):
        await self.preflight(spec)
        gateway = ApprovedGateway(spec.network, report)
        name = f"studio-skill-{spec.execution_id}"
        container_id = None
        process = None
        output = {"stdout": bytearray(), "stderr": bytearray()}
        total_output = 0
        tasks = []
        with tempfile.TemporaryDirectory(prefix="studio-skill-package-") as directory:
            package_path = Path(directory) / "package"
            package_path.mkdir()
            for file in spec.files:
                path = package_path / file.path
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(file.content())
                path.chmod(0o444)
            for path in package_path.rglob("*"):
                if path.is_dir():
                    path.chmod(0o555)
            package_path.chmod(0o555)
            try:
                container_id = await self.command(*self.create_arguments(spec, package_path, name))
                if not re.fullmatch(r"[a-f0-9]{64}", container_id):
                    raise SandboxRejected("SANDBOX_CONTAINER_ID_INVALID")
                config = json.loads(await self.command("inspect", container_id, "--format", "{{json .HostConfig}}"))
                if (config.get("Runtime") != "runsc" or config.get("NetworkMode") != "none"
                        or not config.get("ReadonlyRootfs") or config.get("Privileged")):
                    raise SandboxRejected("SANDBOX_ISOLATION_NOT_APPLIED")
                await report({"type": "script.started", "runtime": "runsc", "network": "none",
                    "resourceVersionId": str(spec.resource_version_id), "packageHash": spec.package_hash,
                    "environmentVersionId": str(spec.environment_version_id)})
                process = await asyncio.create_subprocess_exec(
                    self.docker, "--host", "unix:///var/run/docker.sock", "start", "--attach", "--interactive", container_id,
                    stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
                    env={"PATH": os.defpath}, limit=1500000,
                )
                process.stdin.write((json.dumps({"entrypoint": spec.entrypoint, "input": spec.input}) + "\n").encode())
                await process.stdin.drain()

                def append(channel, chunk):
                    nonlocal total_output
                    total_output += len(chunk)
                    if total_output > spec.max_output_bytes:
                        raise SandboxRejected("SANDBOX_OUTPUT_LIMIT_EXCEEDED")
                    output[channel].extend(chunk)

                async def consume_stdout():
                    while line := await process.stdout.readline():
                        if line.startswith(b"\x1eSTUDIO:"):
                            request = json.loads(line[8:])
                            if (not isinstance(request, dict) or set(request) not in (
                                    {"id", "url", "method"}, {"id", "outputKey", "contentBase64", "sha256"})
                                    or not isinstance(request["id"], str) or len(request["id"]) > 40):
                                raise SandboxRejected("SANDBOX_GATEWAY_FRAME_INVALID")
                            try:
                                if "outputKey" in request:
                                    if save_artifact is None:
                                        raise SandboxRejected("SANDBOX_ARTIFACTS_NOT_CONFIGURED")
                                    response = await save_artifact({k: v for k, v in request.items() if k != "id"})
                                    await report({"type": "artifact.saved", "assetId": response["assetId"],
                                        "outputKey": request["outputKey"], "bytes": response["bytes"]})
                                else:
                                    response = await gateway.request({k: v for k, v in request.items() if k != "id"})
                            except (SandboxRejected, ValueError) as error:
                                response = {"error": str(error) if isinstance(error, SandboxRejected) else "EGRESS_INVALID_REQUEST"}
                            process.stdin.write((json.dumps({"id": request["id"], **response}) + "\n").encode())
                            await process.stdin.drain()
                        else:
                            append("stdout", line)

                async def consume_stderr():
                    while chunk := await process.stderr.read(8192):
                        append("stderr", chunk)

                async with asyncio.timeout(spec.timeout_seconds):
                    async with asyncio.TaskGroup() as group:
                        tasks = [group.create_task(consume_stdout()), group.create_task(consume_stderr())]
                        await process.wait()
                result = {"status": "succeeded" if process.returncode == 0 else "failed",
                    "exitCode": process.returncode,
                    "stdout": output["stdout"].decode(errors="replace"),
                    "stderr": output["stderr"].decode(errors="replace")}
                await report({"type": "script.completed", "status": result["status"], "exitCode": result["exitCode"]})
                return result
            except TimeoutError:
                return {"status": "timed_out", "errorCode": "SANDBOX_TIMEOUT",
                    "stdout": output["stdout"].decode(errors="replace"), "stderr": output["stderr"].decode(errors="replace")}
            finally:
                for task in tasks:
                    task.cancel()
                if process is not None and process.returncode is None:
                    process.kill()
                    await process.wait()
                if container_id and re.fullmatch(r"[a-f0-9]{64}", container_id):
                    # 精确删除本任务创建的容器；不执行 prune，不清理共享目录。
                    await self.command("rm", "--force", container_id)
                # 只恢复本任务临时包目录权限，以便 TemporaryDirectory 回收。
                for path in package_path.rglob("*"):
                    if path.is_dir():
                        path.chmod(0o700)
                package_path.chmod(0o700)
