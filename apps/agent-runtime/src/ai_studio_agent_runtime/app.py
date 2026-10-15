"""受保护的 AgentScope 正式执行入口。"""

from __future__ import annotations

import hmac
import os
import logging
import re
import json
import time
from uuid import uuid4
from contextlib import asynccontextmanager

import agentscope
from fastapi import Depends, FastAPI, Header, HTTPException, Request, Response, status
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from . import AGENTSCOPE_VERSION, CONTRACT_VERSION
from .contracts import AgentRunStart
from .publication import ApplicationLoad, load_application
from .runtime import ExecutionConflictError, RuntimeImageMismatch, ManagedRuntime
from .execution_client import ControlPlaneUnavailable, RegistrationConflict


def _expected_token() -> str:
    token = os.getenv("AGENT_RUNTIME_AUTH_KEY", "")
    if not token:
        raise HTTPException(status_code=status.HTTP_503_SERVICE_UNAVAILABLE)
    return token


def require_internal_identity(
    authorization: str | None = Header(default=None),
) -> None:
    expected = _expected_token()
    scheme, _, token = (authorization or "").partition(" ")
    if scheme.lower() != "bearer" or not hmac.compare_digest(token, expected):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED)


def create_app(runtime: ManagedRuntime | None = None) -> FastAPI:
    # SDK raw payloads can contain credentials. Request/execution diagnostics below
    # remain enabled and never log authorization headers or model response bodies.
    logging.getLogger("as").disabled = True
    manager = runtime

    def configured_runtime() -> ManagedRuntime:
        nonlocal manager
        if agentscope.__version__ != AGENTSCOPE_VERSION:
            raise HTTPException(status_code=503, detail="FRAMEWORK_VERSION_MISMATCH")
        if not re.fullmatch(r"sha256:[a-f0-9]{64}", os.getenv("AGENT_RUNTIME_IMAGE_DIGEST", "")):
            raise HTTPException(status_code=503, detail="RUNTIME_IMAGE_DIGEST_NOT_CONFIGURED")
        if manager is None:
            base_url = os.getenv("AGENT_CONTROL_PLANE_URL", "")
            if not base_url:
                raise HTTPException(status_code=503, detail="CONTROL_PLANE_NOT_CONFIGURED")
            manager = ManagedRuntime(base_url)
        return manager

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        yield
        if manager is not None:
            await manager.close()

    app = FastAPI(title="AI Studio Agent Runtime", version=CONTRACT_VERSION, lifespan=lifespan)

    @app.middleware("http")
    async def request_diagnostics(request: Request, call_next):
        logger = logging.getLogger("uvicorn.error")
        request_id = uuid4().hex
        started = time.monotonic()
        details = {"requestId": request_id, "method": request.method, "path": request.url.path}
        logger.info(json.dumps({"event": "runtime.request.started", **details}))
        try:
            response = await call_next(request)
            logger.info(json.dumps({"event": "runtime.request.completed", **details,
                                    "status": response.status_code,
                                    "durationMs": round((time.monotonic() - started) * 1000)}))
            response.headers["X-Request-ID"] = request_id
            return response
        except Exception as error:
            logger.error(json.dumps({"event": "runtime.request.failed", **details,
                                     "durationMs": round((time.monotonic() - started) * 1000),
                                     "errorType": type(error).__name__,
                                     "causeType": type(error.__cause__).__name__ if error.__cause__ else None}))
            raise

    @app.exception_handler(RequestValidationError)
    async def safe_validation_error(
        _request: object,
        error: RequestValidationError,
    ) -> JSONResponse:
        # FastAPI's default response echoes rejected input values. Runtime
        # payloads may contain future secret-shaped fields, so only return the
        # structural validation evidence and never the supplied value.
        details = [
            {key: item[key] for key in ("type", "loc", "msg") if key in item}
            for item in error.errors()
        ]
        return JSONResponse(status_code=422, content={"detail": details})

    @app.get("/health/live", response_class=Response)
    async def live() -> Response:
        return Response(content="ok", media_type="text/plain")

    @app.get("/health/ready", response_class=Response)
    async def ready() -> Response:
        if agentscope.__version__ != AGENTSCOPE_VERSION:
            return Response(status_code=status.HTTP_503_SERVICE_UNAVAILABLE)
        _expected_token()
        try:
            await configured_runtime().open()
        except Exception:
            return Response(status_code=status.HTTP_503_SERVICE_UNAVAILABLE)
        return Response(status_code=status.HTTP_204_NO_CONTENT)

    @app.post("/internal/runtime/applications/load", dependencies=[Depends(require_internal_identity)])
    async def load_configuration(request: ApplicationLoad) -> dict:
        await configured_runtime().open()
        return await load_application(request, configured_runtime().service)

    @app.post(
        "/internal/runtime/executions",
        status_code=status.HTTP_202_ACCEPTED,
        dependencies=[Depends(require_internal_identity)],
    )
    async def start_execution(request: AgentRunStart,
                              x_agent_control_token: str | None = Header(default=None)) -> dict:
        if not x_agent_control_token:
            raise HTTPException(status_code=401, detail="RUN_GRANT_REQUIRED")
        try:
            await configured_runtime().start(request, x_agent_control_token)
        except RuntimeImageMismatch as error:
            detail = {"code": "RUNTIME_IMAGE_MISMATCH", "accepted": False,
                      "runId": str(request.run_id), "runtimeExecutionKey": request.runtime_execution_key}
            logging.getLogger("uvicorn.error").warning(json.dumps({
                "event": "runtime.execution.rejected", **detail,
                "expectedDigest": request.expected_runtime_image_digest,
                "actualDigest": os.getenv("AGENT_RUNTIME_IMAGE_DIGEST", ""),
            }))
            raise HTTPException(status_code=409, detail=detail) from error
        except (ExecutionConflictError, RegistrationConflict) as error:
            raise HTTPException(
                status_code=status.HTTP_409_CONFLICT,
                detail="runtime execution key conflict",
            ) from error
        except ControlPlaneUnavailable as error:
            raise HTTPException(status_code=503, detail="CONTROL_PLANE_UNAVAILABLE") from error
        return {"runtimeExecutionKey": request.runtime_execution_key, "status": "accepted"}

    return app


app = create_app()
