"""Internal sandbox broker. The platform owns durable script admission."""

import asyncio
import hmac
import os
import re
from uuid import UUID, uuid4

import httpx
import uvicorn
from fastapi import Depends, FastAPI, HTTPException, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import Field, SecretStr

from .contracts import ApprovedExecutionSpec, ExecutionSpec, FilePart, MAX_BATCH, MAX_FILES, StrictModel
from .executor import GVisorExecutor, LocalTestExecutor
from .gateway import SandboxRejected
from .program_errors import diagnostic
from .session_service import SessionService, decode, executor_for_request, request_body


class StartRequest(StrictModel):
    execution_id: UUID = Field(alias="executionId")
    grant_token: SecretStr = Field(alias="grantToken", min_length=32, max_length=4096)


class LocalTestSpec(ApprovedExecutionSpec):
    image: str = Field(pattern="^sha256:[0-9a-f]{64}$")


def require_broker_identity(request: Request):
    expected = os.getenv("SKILL_SANDBOX_AUTH_KEY", "")
    if (not re.fullmatch(r"[!-~]{32,4096}", expected)
            or expected == os.getenv("STUDIO_SESSION_SANDBOX_TOKEN")):
        raise HTTPException(503, "SANDBOX_IDENTITY_NOT_CONFIGURED")
    headers = request.headers.getlist("authorization")
    scheme, _, value = (headers[0] if len(headers) == 1 else "").partition(" ")
    if scheme.lower() != "bearer" or not hmac.compare_digest(value.encode(), expected.encode()):
        raise HTTPException(401, "SANDBOX_UNAUTHORIZED")


def create_app():
    sessions = SessionService()
    app = FastAPI(title="AI Studio Sandbox", docs_url=None, redoc_url=None, openapi_url=None,
                  lifespan=sessions.lifespan)
    sessions.install(app)
    capacity = asyncio.Semaphore(1)

    @app.exception_handler(RequestValidationError)
    async def safe_validation(_request, error):
        return JSONResponse(status_code=422, content={"code": "SANDBOX_INVALID_REQUEST",
            "fields": [item["loc"] for item in error.errors()]})

    @app.get("/health/live")
    async def live():
        return {"status": "alive"}

    @app.post("/internal/sandbox/approved-executions", dependencies=[Depends(require_broker_identity)])
    async def approved(request: Request):
        if os.getenv("STUDIO_SKILL_SANDBOX_ENABLED") != "true":
            raise HTTPException(503, "SANDBOX_SCRIPTS_DISABLED")
        if request.url.query:
            raise HTTPException(422, "SANDBOX_INVALID_REQUEST")
        allowed = {s.strip() for s in os.getenv("SKILL_SANDBOX_APPROVED_IMAGES", "").split(",")}
        engine = executor_for_request(request, allowed)
        model = LocalTestSpec if isinstance(engine, LocalTestExecutor) else ApprovedExecutionSpec
        try:
            raw = await request_body(request, 6 << 20)
            spec = model.model_validate(decode(raw), by_alias=True, by_name=False)
        except (ValueError, RecursionError):
            raise HTTPException(422, "SANDBOX_INVALID_REQUEST") from None
        if spec.network.mode != "deny" or spec.network.allowed_hosts or spec.image not in allowed:
            raise HTTPException(403, "SANDBOX_POLICY_DENIED")
        if request.headers.getlist("x-studio-program"):
            if (request.headers.getlist("x-studio-program") != ["1"] or "x-studio-skill-preview" in request.headers
                    or spec.entrypoint not in {"main.py", "main.cjs", "main.sh", "Main.java"}
                    or len(spec.files) != 1 or spec.network.max_requests):
                raise HTTPException(403, "SANDBOX_POLICY_DENIED")
            spec._program = True
        if capacity.locked():
            # Only an authenticated, validated request rejected before dispatch can carry this receipt.
            return JSONResponse(status_code=429, headers={"X-Sandbox-Runtime": engine.runtime},
                content={"executionId": str(spec.execution_id), "error": "SANDBOX_AT_CAPACITY"})

        async def report(event):
            if event["type"] not in {"script.started", "script.completed"}:
                raise SandboxRejected("SANDBOX_POLICY_DENIED")

        artifacts = []

        async def collect(frame):
            part = FilePart.from_guest(frame)
            if (len(artifacts) >= MAX_FILES or sum(f.size for f in artifacts) + part.size > MAX_BATCH
                    or any(f.name.casefold() == part.name.casefold() for f in artifacts)):
                raise SandboxRejected("SANDBOX_ARTIFACT_REJECTED")
            artifacts.append(part)
            return {"bytes": part.size, "sha256": part.sha256}

        try:
            async with capacity:
                result = await engine.execute(spec, report, collect if spec.collect_artifacts else None)
            # Exceptions, timeouts, uncertain container exits and transport failures are never retried.
            if spec._program and (hint := diagnostic(result)):
                return JSONResponse(status_code=422, headers={"X-Sandbox-Runtime": engine.runtime},
                    content={"executionId": str(spec.execution_id), **hint})
            # Only a completed, non-artifact preview can attest a script failure.
            # Broker or executor exceptions still leave the outcome unknown.
            if not spec.collect_artifacts and request.headers.getlist("x-studio-skill-preview") == ["1"]:
                status, exit_code = result.get("status"), result.get("exitCode")
                error = None
                if status == "failed" and type(exit_code) is int and 1 <= exit_code <= 124:
                    error = "SKILL_PREVIEW_SCRIPT_FAILED"
                elif status == "timed_out" and result.get("errorCode") == "SANDBOX_TIMEOUT":
                    error = "SKILL_PREVIEW_TIMEOUT"
                if error:
                    return JSONResponse(status_code=422, headers={"X-Sandbox-Runtime": engine.runtime},
                        content={"executionId": str(spec.execution_id), "error": error})
            if (result.get("status") != "succeeded" or result.get("exitCode") != 0
                    or len(result["stdout"].encode()) > spec.max_output_bytes):
                raise SandboxRejected("SANDBOX_EXECUTION_FAILED")
        except Exception:
            raise HTTPException(502, "SANDBOX_EXECUTION_FAILED") from None
        response = {"status": "succeeded", "exitCode": 0, "stdout": result["stdout"]}
        if spec.collect_artifacts:
            response["artifacts"] = [part.model_dump(by_alias=True) for part in artifacts]
        return JSONResponse(response, headers={"X-Sandbox-Runtime": engine.runtime})

    @app.post("/internal/sandbox/execute", dependencies=[Depends(require_broker_identity)])
    async def execute(request: StartRequest):
        endpoint = os.getenv("SKILL_SANDBOX_CONTROL_PLANE_URL", "")
        if not endpoint:
            raise HTTPException(503, "SANDBOX_CONTROL_PLANE_NOT_CONFIGURED")
        if os.getenv("STUDIO_SKILL_SANDBOX_ENABLED") != "true":
            raise HTTPException(503, "SANDBOX_SCRIPTS_DISABLED")
        try:
            url = httpx.URL(endpoint)
        except httpx.InvalidURL:
            raise HTTPException(503, "SANDBOX_CONTROL_PLANE_INVALID") from None
        local_test = (url.scheme == "http" and url.host in {"127.0.0.1", "::1", "localhost"}
                      and os.getenv("STUDIO_ENV") in {"development", "test"})
        if (not url.host or url.userinfo or url.query or url.fragment
                or (url.scheme != "https" and not local_test)):
            raise HTTPException(503, "SANDBOX_CONTROL_PLANE_INVALID")
        async with capacity, httpx.AsyncClient(base_url=endpoint.rstrip("/"), follow_redirects=False,
                trust_env=False, timeout=10, headers={"Authorization": f"Bearer {request.grant_token.get_secret_value()}"}) as control:
            base = f"/internal/skill-executions/{request.execution_id}"
            async def call(action, body):
                response = await control.post(f"{base}/{action}", json=body)
                if not response.is_success:
                    raise HTTPException(503, "SANDBOX_CONTROL_PLANE_UNAVAILABLE")
                return response.json()
            # accepted=false 可返回现有持久结果；不重复执行，也不使用进程 Map 作为去重依据。
            admission = await call("claim", {})
            if not admission.get("accepted"):
                return {"status": "not_started", "executionId": str(request.execution_id)}
            epoch = admission.get("spec", {}).get("leaseEpoch")
            sequence = 0
            try:
                spec = ExecutionSpec.model_validate(admission["spec"])
                if spec.execution_id != request.execution_id:
                    raise SandboxRejected("SANDBOX_EXECUTION_IDENTITY_MISMATCH")
                async def report(event):
                    nonlocal sequence
                    sequence += 1
                    await call("events", {"leaseEpoch": spec.lease_epoch,
                        "operationId": str(spec.operation_id), "sourceEventId": str(uuid4()),
                        "sequence": sequence, "event": event})
                async def artifact(value):
                    return await call("artifacts", {"leaseEpoch": spec.lease_epoch, **value})
                engine = GVisorExecutor(set(filter(None, os.getenv("SKILL_SANDBOX_APPROVED_IMAGES", "").split(","))))
                result = await engine.execute(spec, report, artifact)
            except SandboxRejected as error:
                uncertain = str(error) in {"SANDBOX_CLEANUP_FAILED", "SANDBOX_PROGRAM_EXIT_UNKNOWN",
                                           "SANDBOX_ENGINE_COMMAND_FAILED"}
                result = {"status": "unknown" if uncertain else "failed", "errorCode": str(error)}
            except BaseException:
                # 发生中断或事件 ACK 失败，不假定用户脚本及其联网操作没有执行。
                result = {"status": "unknown", "errorCode": "SANDBOX_EXECUTION_UNKNOWN"}
                try:
                    await asyncio.shield(asyncio.wait_for(call("finish", {"leaseEpoch": epoch, **result}), timeout=5))
                except BaseException:
                    pass
                raise
            await call("finish", {"leaseEpoch": epoch, **result})
            return {"executionId": str(request.execution_id), **result}

    return app


app = create_app()


def serve():
    """Native node entrypoint. Existing ASGI imports stay available."""
    host = os.getenv("UVICORN_HOST", "127.0.0.1")
    port = os.getenv("UVICORN_PORT", "8092")
    profile = os.getenv("STUDIO_ENV", "production")
    local = os.getenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "false")
    if (profile not in {"development", "test", "production"} or local not in {"true", "false"}
            or local == "true" and (profile == "production" or host not in {"127.0.0.1", "::1"})
            or not re.fullmatch("[0-9]{1,5}", port) or not 1 <= int(port) <= 65535):
        raise SystemExit("SANDBOX_NODE_CONFIG_INVALID")
    uvicorn.run(app, host=host, port=int(port), workers=1, proxy_headers=False, access_log=False,
                lifespan="on", server_header=False)


if __name__ == "__main__":
    serve()
