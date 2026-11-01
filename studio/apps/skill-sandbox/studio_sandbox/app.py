"""内网 broker。控制面持久 claim 未接通时，不执行任何上传脚本。"""

import asyncio
import hmac
import os
from uuid import UUID, uuid4

import httpx
from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import Field, SecretStr

from .contracts import ExecutionSpec, StrictModel
from .executor import GVisorExecutor
from .gateway import SandboxRejected


class StartRequest(StrictModel):
    execution_id: UUID = Field(alias="executionId")
    grant_token: SecretStr = Field(alias="grantToken", min_length=32, max_length=4096)


def require_broker_identity(authorization: str | None = Header(default=None)):
    expected = os.getenv("SKILL_SANDBOX_AUTH_KEY", "")
    if len(expected) < 32:
        raise HTTPException(503, "SANDBOX_IDENTITY_NOT_CONFIGURED")
    scheme, _, value = (authorization or "").partition(" ")
    if scheme.lower() != "bearer" or not hmac.compare_digest(value, expected):
        raise HTTPException(401, "SANDBOX_UNAUTHORIZED")


def create_app():
    app = FastAPI(title="AI Studio Skill Sandbox", docs_url=None, redoc_url=None, openapi_url=None)
    capacity = asyncio.Semaphore(1)

    @app.exception_handler(RequestValidationError)
    async def safe_validation(_request, error):
        return JSONResponse(status_code=422, content={"code": "SANDBOX_INVALID_REQUEST",
            "fields": [item["loc"] for item in error.errors()]})

    @app.get("/health/live")
    async def live():
        return {"status": "alive"}

    @app.post("/internal/sandbox/execute", dependencies=[Depends(require_broker_identity)])
    async def execute(request: StartRequest):
        endpoint = os.getenv("SKILL_SANDBOX_CONTROL_PLANE_URL", "")
        if not endpoint:
            raise HTTPException(503, "SANDBOX_CONTROL_PLANE_NOT_CONFIGURED")
        url = httpx.URL(endpoint)
        if url.username or url.password or url.query or url.fragment or url.scheme not in {"http", "https"}:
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
                result = {"status": "failed", "errorCode": str(error)}
            except BaseException:
                # 发生中断或事件 ACK 失败，不假定用户脚本及其联网操作没有执行。
                result = {"status": "unknown", "errorCode": "SANDBOX_EXECUTION_UNKNOWN"}
                await call("finish", {"leaseEpoch": epoch, **result})
                raise
            await call("finish", {"leaseEpoch": epoch, **result})
            return {"executionId": str(request.execution_id), **result}

    return app


app = create_app()
