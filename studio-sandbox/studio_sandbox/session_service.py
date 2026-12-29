"""One pinned, networkless JVM per opaque slot. Only the gateway speaks to the worker."""

import asyncio
import hmac
import json
import logging
import os
import re
import secrets
import time
from contextlib import asynccontextmanager, suppress
from types import SimpleNamespace
from typing import Annotated, Literal

from fastapi import Depends, HTTPException, Request, Response
from pydantic import BaseModel, ConfigDict, Field, TypeAdapter
from starlette.requests import ClientDisconnect

from .contracts import unique_object
from .workspaces import reap_workspaces
from .executor import ContainerAttempt, GVisorExecutor, LocalTestExecutor
from .gateway import SandboxRejected
from .session_probe import JAVA, JAVA_NOFILE, COMMAND as PROBE_COMMAND, _check_container

def _bounded_int(name: str, default: int, minimum: int, maximum: int) -> int:
    raw = os.getenv(name)
    if raw is None or not raw.strip():
        return default
    if not re.fullmatch(r"[0-9]{1,7}", raw.strip()):
        raise ValueError(f"Invalid {name}")
    value = int(raw.strip())
    if not minimum <= value <= maximum:
        raise ValueError(f"{name} out of allowed bounds")
    return value


COMMAND = [*PROBE_COMMAND[:-1], "io.agentstudio.sandbox.worker.ContainerSession"]
MAX_FRAME = 1 << 20
MAX_SESSIONS = _bounded_int("STUDIO_SESSION_SANDBOX_MAX_SESSIONS", 8, 1, 64)
STEP_TIMEOUT = _bounded_int("STUDIO_SESSION_SANDBOX_STEP_TIMEOUT_SECONDS", 60, 5, 300)
PENDING_TTL = _bounded_int("STUDIO_SESSION_SANDBOX_PENDING_TTL_SECONDS", 360, 30, 3600)
IDLE_TTL = _bounded_int("STUDIO_SESSION_SANDBOX_IDLE_TTL_SECONDS", 1800, 60, 7200)
REAP_INTERVAL = _bounded_int("STUDIO_SESSION_SANDBOX_REAP_INTERVAL_SECONDS", 10, 1, 300)


class WireModel(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class Tool(WireModel):
    name: str = Field(pattern=r"^[a-zA-Z0-9_-]{1,64}$")
    description: str
    parametersSchema: dict


class Init(WireModel):
    systemPrompt: str
    maxIters: int = Field(ge=1, le=32)
    tools: list[Tool]


class Call(WireModel):
    id: str
    name: str
    argumentsJson: str


class Message(WireModel):
    role: Literal["system", "assistant", "user", "tool"]
    content: str | None
    toolCallId: str | None
    name: str | None
    toolCalls: list[Call]


class Completion(WireModel):
    text: str
    reasoning: str
    toolCalls: list[Call]
    finishReason: str


class Frame(WireModel):
    id: str = Field(pattern="^[0-9a-f]{32}$")


class Turn(Frame):
    op: Literal["turn"]
    runtime: Literal["pi", "agentscope", "google-adk"]
    text: str
    init: Init | None = None


class Result(Frame):
    op: Literal["result"]
    value: Completion | str


class ModelRequest(Frame):
    op: Literal["model"]
    messages: list[Message]


class ToolRequest(Frame):
    op: Literal["tool"]
    name: str
    arguments: dict


class Done(Frame):
    op: Literal["done"]
    output: str


class Failed(Frame):
    op: Literal["failed"]


INPUT = TypeAdapter(Annotated[Turn | Result, Field(discriminator="op")])
OUTPUT = TypeAdapter(Annotated[ModelRequest | ToolRequest | Done | Failed, Field(discriminator="op")])


def decode(raw):
    value = json.loads(raw.decode("utf-8"), object_pairs_hook=unique_object)
    # Reject nonfinite numbers, unpaired surrogates and ambiguous object keys.
    json.dumps(value, allow_nan=False, ensure_ascii=False).encode()
    return value


async def request_body(request, limit):
    data = bytearray()
    try:
        async with asyncio.timeout(10):
            async for chunk in request.stream():
                if len(data) + len(chunk) > limit:
                    raise HTTPException(413, "SANDBOX_REQUEST_TOO_LARGE")
                data.extend(chunk)
    except TimeoutError:
        raise HTTPException(408, "SANDBOX_TIMEOUT") from None
    except ClientDisconnect:
        raise HTTPException(400, "SANDBOX_CLIENT_DISCONNECTED") from None
    return data


def require_session_identity(request: Request):
    expected = os.getenv("STUDIO_SESSION_SANDBOX_TOKEN", "")
    if (not re.fullmatch(r"[!-~]{32,4096}", expected)
            or expected == os.getenv("SKILL_SANDBOX_AUTH_KEY")):
        raise HTTPException(503, "SANDBOX_IDENTITY_NOT_CONFIGURED")
    headers = request.headers.getlist("authorization")
    if len(headers) != 1 or not hmac.compare_digest(headers[0].encode(), ("Bearer " + expected).encode()):
        raise HTTPException(401, "SANDBOX_UNAUTHORIZED")
    if request.url.query:
        raise HTTPException(422, "SANDBOX_INVALID_REQUEST")


def executor_for_request(request, approved):
    mode = os.getenv("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "false")
    required = request.headers.getlist("x-required-runtime")
    if required and required != ["runc" if mode == "true" else "runsc"]:
        raise HTTPException(409, "SANDBOX_RUNTIME_MISMATCH")
    if mode == "false":
        return GVisorExecutor(approved)
    loopback = {"127.0.0.1", "::1"}
    if (mode != "true" or os.getenv("STUDIO_ENV") not in {"development", "test"}
            or request.client is None or request.client.host not in loopback
            or not request.scope.get("server") or request.scope["server"][0] not in loopback
            or any(k in request.headers for k in ("forwarded", "x-forwarded-for", "x-real-ip"))):
        raise HTTPException(403, "SANDBOX_LOCAL_TEST_ONLY")
    return LocalTestExecutor(approved)


def session_engine(request):
    image = os.getenv("STUDIO_SESSION_SANDBOX_IMAGE", "")
    approved = {s.strip() for s in os.getenv("STUDIO_SESSION_SANDBOX_APPROVED_IMAGES", "").split(",")}
    engine = executor_for_request(request, approved)
    prefix = "" if isinstance(engine, LocalTestExecutor) else r"[a-z0-9][a-z0-9._:/-]{0,254}@"
    if not re.fullmatch(prefix + "sha256:[0-9a-f]{64}", image) or image not in approved:
        raise HTTPException(503, "SANDBOX_ENVIRONMENT_NOT_APPROVED")
    return engine, image


class SessionService:
    def __init__(self):
        self.slots = {}

    @asynccontextmanager
    async def lifespan(self, app):
        await asyncio.to_thread(reap_workspaces)
        task = asyncio.create_task(self.reap())
        try:
            yield
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            await asyncio.gather(*(self.close(slot) for slot in tuple(self.slots)), return_exceptions=True)

    async def reap(self):
        while True:
            await asyncio.sleep(REAP_INTERVAL)
            try:
                await asyncio.to_thread(reap_workspaces)
            except (OSError, SandboxRejected):
                # Refuse an unsafe workspace, but keep evicting sessions and retry next sweep.
                logging.getLogger(__name__).warning("SANDBOX_WORKSPACE_CLEANUP_FAILED")
            expired = [(slot, state) for slot, state in self.slots.items() if state.expired()]
            await asyncio.gather(*(self.close(*pair) for pair in expired), return_exceptions=True)

    def install(self, app):
        prefix = "/internal/sandbox"
        auth = [Depends(require_session_identity)]
        app.add_api_route(prefix + "/ready", self.ready, methods=["GET"], dependencies=auth)
        app.add_api_route(prefix + "/sessions/{slot}/step", self.step, methods=["POST"], dependencies=auth)
        app.add_api_route(prefix + "/sessions/{slot}", self.delete, methods=["DELETE"], dependencies=auth)

    async def ready(self, request: Request):
        engine, image = session_engine(request)
        try:
            await engine.preflight(SimpleNamespace(image=image))
        except Exception:
            raise HTTPException(503, "SANDBOX_UNAVAILABLE") from None
        return {"status": "ready", "runtime": engine.runtime}

    async def step(self, request: Request, slot: str, response: Response):
        engine, image = session_engine(request)
        check_slot(slot)
        raw = await request_body(request, MAX_FRAME)
        try:
            if b"\n" in raw or b"\r" in raw:
                raise ValueError()
            frame = INPUT.validate_python(decode(raw))
            if isinstance(frame, Turn):
                if not frame.text.strip() or (frame.init and
                        len({t.name for t in frame.init.tools}) != len(frame.init.tools)):
                    raise ValueError()
        except (ValueError, RecursionError):
            raise HTTPException(422, "SANDBOX_INVALID_REQUEST") from None

        # One event loop owns this table. Reserve a slot and its in-flight step before the first await.
        state = self.slots.get(slot)
        if state is None:
            if not isinstance(frame, Turn) or not frame.init:
                raise HTTPException(409, "SANDBOX_SESSION_MISSING")
            if len(self.slots) >= MAX_SESSIONS:
                raise HTTPException(429, "SANDBOX_AT_CAPACITY")
            state = self.slots[slot] = Session(engine, image, frame)
        elif state.closing or state.active:
            raise HTTPException(409, "SANDBOX_SESSION_BUSY")
        elif (state.expired() or state.image != image or state.engine.runtime != engine.runtime):
            await self.close(slot)
            raise HTTPException(409, "SANDBOX_SESSION_EXPIRED")
        elif not state.accepts(frame):
            raise HTTPException(409, "SANDBOX_OUT_OF_SEQUENCE")

        state.active = asyncio.create_task(state.exchange(frame, raw))
        try:
            response.headers["X-Sandbox-Runtime"] = state.engine.runtime
            return await state.active
        except asyncio.CancelledError:
            await self.close(slot, state)
            if asyncio.current_task().cancelling():
                raise
            raise HTTPException(409, "SANDBOX_SESSION_CANCELLED") from None
        except Exception:
            await self.close(slot, state)
            raise HTTPException(502, "SANDBOX_WORKER_FAILED") from None
        finally:
            state.active = None

    async def delete(self, request: Request, slot: str):
        check_slot(slot)
        executor_for_request(request, set())
        await self.close(slot)
        return {"status": "closed"}

    async def close(self, slot, expected=None):
        state = self.slots.get(slot)
        if not state or (expected is not None and state is not expected):
            return
        if not state.closing or (state.closing.done() and state.closing.exception()):
            state.closing = asyncio.create_task(state.destroy())
        try:
            await asyncio.shield(state.closing)
        except Exception:
            # Retain ownership and count failed cleanups towards capacity until removed.
            raise HTTPException(503, "SANDBOX_CLEANUP_FAILED") from None
        if self.slots.get(slot) is state:
            del self.slots[slot]


def check_slot(slot):
    if not re.fullmatch("[0-9a-f]{64}", slot):
        raise HTTPException(422, "SANDBOX_INVALID_REQUEST")


class Session:
    def __init__(self, engine, image, turn):
        self.engine = engine
        self.image = image
        self.runtime = turn.runtime
        self.tools = {tool.name for tool in turn.init.tools}
        self.turns = set()
        self.pending = None
        self.deadline = time.monotonic() + PENDING_TTL
        self.active = self.closing = None
        self.attempt = ContainerAttempt(engine)
        self.process = None

    def expired(self):
        exited = self.process is not None and self.process.returncode is not None
        return not self.active and (self.closing is not None or time.monotonic() >= self.deadline or exited)

    def accepts(self, frame):
        if isinstance(frame, Turn):
            return (not self.pending and "init" not in frame.model_fields_set
                    and frame.runtime == self.runtime and frame.id not in self.turns)
        op = "tool" if isinstance(frame.value, str) else "model"
        return self.pending == (op, frame.id)

    async def start(self):
        await self.engine.preflight(SimpleNamespace(image=self.image))
        name = "studio-session-" + secrets.token_hex(16)
        args = self.engine.isolated_create_arguments(name, nofile=JAVA_NOFILE)
        cid = await self.attempt.create([*args, "--no-healthcheck", "--entrypoint=" + JAVA, "-i",
                                         self.image, *COMMAND])
        inspected = await self.engine.command("inspect", cid, "--format", "{{json .}}")
        _check_container(inspected, cid, self.image, runtime=self.engine.runtime, command=COMMAND)
        self.process = await asyncio.create_subprocess_exec(
            self.engine.docker, "--host", self.engine.socket, "start", "--attach", "--interactive", cid,
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL,
            env={"PATH": os.defpath}, limit=MAX_FRAME)

    async def exchange(self, frame, raw):
        async with asyncio.timeout(STEP_TIMEOUT):
            if not self.process:
                await self.start()
            if isinstance(frame, Turn):
                self.turns.add(frame.id)
            self.process.stdin.write(raw + b"\n")
            await self.process.stdin.drain()
            line = await self.process.stdout.readline()
            if len(line) > MAX_FRAME + 1 or not line.endswith(b"\n"):
                raise ValueError()
            data = decode(line)
            reply = OUTPUT.validate_python(data)
            if (reply.id != frame.id or isinstance(reply, Failed)
                    or isinstance(reply, ToolRequest) and reply.name not in self.tools):
                raise ValueError()
            self.pending = None if isinstance(reply, Done) else (reply.op, reply.id)
            self.deadline = time.monotonic() + (PENDING_TTL if self.pending else IDLE_TTL)
            return data

    async def destroy(self):
        if self.active and not self.active.done():
            self.active.cancel()
            await asyncio.gather(self.active, return_exceptions=True)
        try:
            if self.process and self.process.returncode is None:
                self.process.stdin.close()
                with suppress(ProcessLookupError):
                    self.process.kill()
                await asyncio.wait_for(self.process.wait(), 5)
        finally:
            await self.attempt.cleanup()
