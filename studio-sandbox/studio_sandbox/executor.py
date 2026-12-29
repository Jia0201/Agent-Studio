"""固定 argv 启动 gVisor；隔离不可用时拒绝，绝不退回宿主 Python。"""

import asyncio
import json
import logging
import os
import platform
import re
import secrets
import shutil
import tempfile
from contextlib import suppress
from pathlib import Path

from .contracts import ApprovedExecutionSpec, ExecutionSpec, unique_object
from .workspaces import Snapshot
from .gateway import ApprovedGateway, SandboxRejected


class ContainerAttempt:
    """Track one create, including a lost response. A container name is never proof of ownership."""

    def __init__(self, engine: "GVisorExecutor") -> None:
        self.engine = engine
        self.label: str | None = None
        self.container_id: str | None = None
        self.reconcile = False

    async def create(self, args: list[str]) -> str:
        if self.label is not None or args[0] != "create":
            raise SandboxRejected("SANDBOX_CONTAINER_CREATE_INVALID")
        self.label = "studio.sandbox.attempt=" + secrets.token_hex(16)
        self.reconcile = True
        cid = await self.engine.command("create", "--label", self.label, *args[1:])
        if not re.fullmatch("[0-9a-f]{64}", cid):
            raise SandboxRejected("SANDBOX_CONTAINER_ID_INVALID")
        self.container_id = cid
        self.reconcile = False
        return cid

    async def cleanup(self) -> None:
        if self.label is None:
            return
        try:
            # A failed create or lost rm receipt needs an authoritative lookup, including stopped guests.
            if self.reconcile:
                found = await self.engine.command("ps", "--all", "--no-trunc", "--filter",
                                                  "label=" + self.label, "--format", "{{.ID}}")
                if found == "":
                    self.label = None
                    return
                if (not re.fullmatch("[0-9a-f]{64}", found)
                        or self.container_id is not None and self.container_id != found):
                    raise SandboxRejected("SANDBOX_CLEANUP_FAILED")
                self.container_id = found
            if self.container_id is None:
                raise SandboxRejected("SANDBOX_CLEANUP_FAILED")
            self.reconcile = True
            if await self.engine.command("rm", "--force", self.container_id) != self.container_id:
                raise SandboxRejected("SANDBOX_CLEANUP_FAILED")
            self.label = None
        except Exception:
            # Keep the attempt available to a session retry or an operator. No paths or request data.
            logging.getLogger(__name__).warning("SANDBOX_CLEANUP_FAILED label=%s", self.label)
            raise SandboxRejected("SANDBOX_CLEANUP_FAILED") from None


class GVisorExecutor:
    runtime = "runsc"
    socket = "unix:///var/run/docker.sock"

    def __init__(self, approved_images: set[str]):
        self.approved_images = approved_images
        self.docker = shutil.which("docker")

    async def command(self, *args, timeout=10):
        if not self.docker:
            raise SandboxRejected("SANDBOX_DOCKER_UNAVAILABLE")
        process = await asyncio.create_subprocess_exec(
            self.docker, "--host", self.socket, *args,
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
        await self.check_image(spec.image)

    async def check_image(self, image):
        # --pull=never 保证任务不能现场下载未经审核的依赖环境。
        configuration = json.loads(await self.command("image", "inspect", image, "--format", "{{json .Config}}"))
        # Dockerfile VOLUME 会额外挂可写匿名卷，绕过只读根目录和 /tmp 容量限制。
        if not isinstance(configuration, dict) or configuration.get("Volumes"):
            raise SandboxRejected("SANDBOX_IMAGE_VOLUMES_FORBIDDEN")

    @classmethod
    def isolated_create_arguments(cls, name, *, nofile=128):
        return ["create", "--pull=never", "--runtime=" + cls.runtime, "--name", name,
            "--network=none", "--read-only", "--cap-drop=ALL",
            "--security-opt=no-new-privileges:true", "--user=10001:10001",
            "--pids-limit=64", "--memory=512m", "--memory-swap=512m", "--cpus=1",
            f"--ulimit=nofile={nofile}:{nofile}", "--ulimit=core=0:0", "--log-driver=none",
            "--tmpfs=/tmp:rw,nosuid,nodev,noexec,size=67108864,mode=1777"]

    def create_arguments(self, spec, package_path, name):
        args = self.isolated_create_arguments(name)
        if isinstance(spec, ApprovedExecutionSpec) and spec._program:
            # Only fixed guest paths. No user file names, host paths or inherited host environment.
            for index in range(len(spec.attachments)):
                args.append(f"--env=STUDIO_INPUT_{index}=/attachments/{index}.bin")
            if spec.workspace_key:
                args.append("--env=STUDIO_HISTORY_DIR=/tmp/workspace/outputs")
            if spec.collect_artifacts and not spec.entrypoint.endswith(".py"):
                args.append("--env=STUDIO_OUTPUT_DIR=/tmp/outputs")
        for target, source in self.script_mounts(spec, package_path).items():
            args.extend(["--mount", f"type=bind,source={source},target={target},readonly"])
        if isinstance(spec, ApprovedExecutionSpec) and (spec.workspace_key or not spec.entrypoint.endswith(".py")):
            return [*args, "--entrypoint=/opt/studio/launch", "-i", spec.image]
        return [*args, "--entrypoint=python", "-i", spec.image, "-I", "-B", "/opt/studio/runner.py"]

    @staticmethod
    def script_mounts(spec, package_path):
        mounts = {"/skill": package_path}
        if isinstance(spec, ApprovedExecutionSpec) and spec.attachments:
            mounts["/attachments"] = package_path.parent / "attachments"
        if isinstance(spec, ApprovedExecutionSpec) and spec.workspace_key:
            mounts["/previous.json"] = package_path.parent / "previous.json"
        return mounts

    @staticmethod
    def stage_attachments(spec, directory):
        entries = []
        if spec.attachments:
            directory.mkdir()
            for index, part in enumerate(spec.attachments):
                # IDs, display names and user input never become file paths.
                path = directory / f"{index}.bin"
                with path.open("xb") as out:
                    out.write(part.content())
                path.chmod(0o444)
                entries.append({"id": part.id, "name": part.name, "size": part.size, "sha256": part.sha256,
                                "path": "/attachments/" + path.name})
            directory.chmod(0o555)
        return entries

    def check_script_mounts(self, row, cid, expected):
        actual = row.get("Mounts")
        if (row.get("Id") != cid or not isinstance(actual, list) or len(actual) != len(expected)
                or {m.get("Destination") for m in actual} != set(expected)):
            raise SandboxRejected("SANDBOX_ISOLATION_NOT_APPLIED")
        for mount in actual:
            source = str(expected[mount["Destination"]])
            if mount.get("Type") != "bind" or mount.get("RW") is not False or mount.get("Source") != source:
                raise SandboxRejected("SANDBOX_ISOLATION_NOT_APPLIED")

    @staticmethod
    def _code_tool(spec: ExecutionSpec) -> bool:
        return isinstance(spec, ApprovedExecutionSpec) and spec._program and "toolArguments" in spec.input

    def _stage_script(self, spec: ExecutionSpec, package_path: Path) -> tuple[dict, Snapshot | None]:
        attachments = package_path.parent / "attachments"
        envelope = {"entrypoint": spec.entrypoint, "input": spec.input}
        arguments = None
        if self._code_tool(spec):
            values = spec.input["toolArguments"]
            if (set(spec.input) != {"toolArguments"} or not isinstance(values, dict)
                    or spec.entrypoint not in {"main.py", "main.cjs", "Main.java"} or len(spec.files) != 1
                    or spec.workspace_key or spec.collect_artifacts or spec.network.mode != "deny"
                    or spec.network.max_requests != 0):
                raise SandboxRejected("INVALID_CODE_TOOL_INPUT")
            try:
                arguments = json.dumps(values, ensure_ascii=False, allow_nan=False, separators=(",", ":")).encode()
            except ValueError:
                raise SandboxRejected("INVALID_CODE_TOOL_INPUT") from None
            if len(arguments) > 16_384:
                raise SandboxRejected("INVALID_CODE_TOOL_INPUT")
            envelope["input"] = {}
        snapshot = None
        if isinstance(spec, ApprovedExecutionSpec) and spec.workspace_key:
            snapshot = Snapshot(spec.workspace_key, package_path.parent / "previous.json")
            envelope["workspace"] = str(spec.execution_id)
        if isinstance(spec, ApprovedExecutionSpec) and spec.collect_artifacts:
            envelope["attachments"] = self.stage_attachments(spec, attachments)
        package_path.mkdir()
        if arguments is not None:
            # Only the platform's authenticated program request can stage this fixed, read-only file.
            data = package_path / ".studio-tool-input.json"
            data.write_bytes(arguments)
            data.chmod(0o444)
        for file in spec.files:
            path = package_path / file.path
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(file.content())
            path.chmod(0o444)
        for path in package_path.rglob("*"):
            if path.is_dir():
                path.chmod(0o555)
        package_path.chmod(0o555)
        return envelope, snapshot

    async def _guest_state(self, container_id: str) -> dict:
        try:
            raw = await self.command("inspect", container_id, "--format", "{{json .State}}")
            state = json.loads(raw, object_pairs_hook=unique_object)
        except (SandboxRejected, ValueError, RecursionError):
            raise SandboxRejected("SANDBOX_PROGRAM_EXIT_UNKNOWN") from None
        if (not isinstance(state, dict) or state.get("OOMKilled") is not False
                or state.get("Dead") is not False or state.get("Error") != ""):
            raise SandboxRejected("SANDBOX_PROGRAM_EXIT_UNKNOWN")
        return state

    async def confirm_program_exit(self, container_id: str, exit_code: int) -> None:
        # A failed "docker start -a" is not proof the guest exited. Do not invite a second dispatch
        # when the engine lost the connection or the process hit a container resource limit.
        state = await self._guest_state(container_id)
        if (state.get("Status") != "exited" or state.get("Running") is not False
                or type(exit_code) is not int or type(state.get("ExitCode")) is not int or state["ExitCode"] != exit_code):
            raise SandboxRejected("SANDBOX_PROGRAM_EXIT_UNKNOWN")

    async def execute(self, spec: ExecutionSpec, report, save_artifact=None):
        await self.preflight(spec)
        code_tool = self._code_tool(spec)
        if isinstance(spec, ApprovedExecutionSpec) and (code_tool or spec.workspace_key or not spec.entrypoint.endswith(".py")):
            expected = {"main.py": "python", "main.cjs": "node", "Main.java": "java", "main.sh": "shell"}
            labels = json.loads(await self.command("image", "inspect", spec.image, "--format", "{{json .Config.Labels}}"))
            if not isinstance(labels, dict) or labels.get("studio.program") != expected.get(spec.entrypoint):
                raise SandboxRejected("SANDBOX_ENVIRONMENT_MISMATCH")
        gateway = ApprovedGateway(spec.network, report)
        name = f"studio-skill-{spec.execution_id}"
        attempt = ContainerAttempt(self)
        process = None
        output = {"stdout": bytearray(), "stderr": bytearray()}
        total_output = 0
        collect = isinstance(spec, ApprovedExecutionSpec) and spec.collect_artifacts
        with tempfile.TemporaryDirectory(prefix="studio-skill-package-") as directory:
            package_path = Path(directory).resolve() / "package"
            attachments = package_path.parent / "attachments"
            try:
                envelope, snapshot = await asyncio.to_thread(self._stage_script, spec, package_path)
                container_id = await attempt.create(self.create_arguments(spec, package_path, name))
                if code_tool or collect or snapshot:
                    row = json.loads(await self.command("inspect", container_id, "--format", "{{json .}}"))
                    self.check_script_mounts(row, container_id, self.script_mounts(spec, package_path))
                    config = row["HostConfig"]
                else:
                    config = json.loads(await self.command("inspect", container_id, "--format", "{{json .HostConfig}}"))
                if (config.get("Runtime") != self.runtime or config.get("NetworkMode") != "none"
                        or not config.get("ReadonlyRootfs") or config.get("Privileged")):
                    raise SandboxRejected("SANDBOX_ISOLATION_NOT_APPLIED")
                await report({"type": "script.started", "runtime": self.runtime, "network": "none",
                    "resourceVersionId": str(spec.resource_version_id), "packageHash": spec.package_hash,
                    "environmentVersionId": str(spec.environment_version_id)})
                process = await asyncio.create_subprocess_exec(
                    self.docker, "--host", self.socket, "start", "--attach", "--interactive", container_id,
                    stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
                    env={"PATH": os.defpath}, limit=1500000,
                )
                payload = json.dumps(envelope, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
                process.stdin.write(payload.encode() + b"\n")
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
                            request = json.loads(line[8:].decode(), object_pairs_hook=unique_object)
                            if snapshot and isinstance(request, dict) and (
                                    "snapshotPath" in request or "snapshotComplete" in request):
                                snapshot.accept(request)
                                continue
                            if (not isinstance(request, dict) or set(request) not in (
                                    {"id", "url", "method"}, {"id", "outputKey", "contentBase64", "sha256"})
                                    or not isinstance(request["id"], str) or len(request["id"]) > 40):
                                raise SandboxRejected("SANDBOX_GATEWAY_FRAME_INVALID")
                            try:
                                if "outputKey" in request:
                                    if save_artifact is None:
                                        raise SandboxRejected("SANDBOX_ARTIFACTS_NOT_CONFIGURED")
                                    response = await save_artifact({k: v for k, v in request.items() if k != "id"})
                                    if snapshot and collect:
                                        snapshot.exports["outputs/" + request["outputKey"]] = request["contentBase64"]
                                    if not collect:
                                        await report({"type": "artifact.saved", "assetId": response["assetId"],
                                            "outputKey": request["outputKey"], "bytes": response["bytes"]})
                                else:
                                    response = await gateway.request({k: v for k, v in request.items() if k != "id"})
                            except (SandboxRejected, ValueError) as error:
                                if collect and "outputKey" in request:
                                    raise SandboxRejected("SANDBOX_ARTIFACT_REJECTED") from None
                                response = {"error": str(error) if isinstance(error, SandboxRejected) else "EGRESS_INVALID_REQUEST"}
                            process.stdin.write((json.dumps({"id": request["id"], **response}) + "\n").encode())
                            await process.stdin.drain()
                        else:
                            append("stdout", line)

                async def consume_stderr():
                    while chunk := await process.stderr.read(8192):
                        append("stderr", chunk)

                deadline = asyncio.timeout(spec.timeout_seconds)
                try:
                    async with deadline, asyncio.TaskGroup() as group:
                        group.create_task(consume_stdout())
                        group.create_task(consume_stderr())
                        await process.wait()
                except TimeoutError:
                    # CLI start, inspect and cleanup timeouts are not script timeouts. A stalled
                    # attach client alone is not evidence the guest was running at the deadline.
                    if not deadline.expired() or process.returncode is not None:
                        raise
                    state = await self._guest_state(container_id)
                    if (state.get("Status") != "running" or state.get("Running") is not True
                            or state.get("Paused") is not False or state.get("Restarting") is not False):
                        raise SandboxRejected("SANDBOX_PROGRAM_EXIT_UNKNOWN")
                    return {"status": "timed_out", "errorCode": "SANDBOX_TIMEOUT",
                        "stdout": output["stdout"].decode(errors="replace"),
                        "stderr": output["stderr"].decode(errors="replace")}
                if process.returncode != 0:
                    await self.confirm_program_exit(container_id, process.returncode)
                if snapshot and process.returncode == 0:
                    await asyncio.to_thread(snapshot.commit)
                result = {"status": "succeeded" if process.returncode == 0 else "failed",
                    "exitCode": process.returncode,
                    "stdout": output["stdout"].decode(errors="replace"),
                    "stderr": output["stderr"].decode(errors="replace")}
            finally:
                try:
                    try:
                        if process is not None and process.returncode is None:
                            with suppress(ProcessLookupError):
                                process.kill()
                            await asyncio.wait_for(process.wait(), 5)
                    finally:
                        await attempt.cleanup()
                finally:
                    # 无论容器清理是否失败，都恢复本任务临时目录权限以便 TemporaryDirectory 回收。
                    if package_path.exists():
                        for path in package_path.rglob("*"):
                            if path.is_dir():
                                path.chmod(0o700)
                        package_path.chmod(0o700)
                    if attachments.exists():
                        attachments.chmod(0o700)
        await report({"type": "script.completed", "status": result["status"], "exitCode": result["exitCode"]})
        return result


class LocalTestExecutor(GVisorExecutor):
    """Only constructed by the loopback-only development/test admission gate."""

    runtime = "runc"

    def __init__(self, approved_images):
        super().__init__(approved_images)
        if platform.system() == "Darwin":
            self.socket = "unix://" + str(Path.home() / ".docker/run/docker.sock")

    async def preflight(self, spec):
        if (os.getenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER") != "true"
                or os.getenv("STUDIO_ENV") not in {"development", "test"}
                or spec.image not in self.approved_images or not re.fullmatch("sha256:[0-9a-f]{64}", spec.image)):
            raise SandboxRejected("SANDBOX_ENVIRONMENT_NOT_APPROVED")
        runtimes = json.loads(await self.command("info", "--format", "{{json .Runtimes}}"))
        if not isinstance(runtimes.get("runc"), dict):
            raise SandboxRejected("SANDBOX_RUNTIME_CONFIG_INVALID")
        await self.check_image(spec.image)
