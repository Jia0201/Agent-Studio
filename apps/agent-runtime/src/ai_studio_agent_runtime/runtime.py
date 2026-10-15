"""持久准入、受管理任务与 AgentScope 正式执行链。"""

from __future__ import annotations

import asyncio
import os
import tempfile
import hashlib
import json
from urllib.parse import quote
from datetime import datetime, timezone
from uuid import uuid4, uuid5

from agentscope.event import ReplyEndEvent, TextBlockDeltaEvent
from agentscope.message import UserMsg, TextBlock
from agentscope.permission import PermissionBehavior, PermissionDecision
from agentscope.tool import ToolBase, ToolChunk
from agentscope.state import AgentState

from .contracts import AgentRunStart, AgentEvent
from .execution_client import ExecutionClient
from .execution_contracts import AuthorizedSnapshot, ExecutionRegistration, ExecutionFinish
from .factory import UnsupportedConfiguration
from .official_service import Invocation, OfficialService
from .resources import load_skills, load_mcp_tools, ScopedMemoryMiddleware
from .tool_identity import ToolIdentityMiddleware, operation_id, current_tool_call
from .delegation import DelegateToMember
from .context_observation import ContextObservationMiddleware, model_call_purpose


class ExecutionConflictError(RuntimeError):
    """Raised when one stable execution key is reused for another request."""


class RuntimeImageMismatch(ExecutionConflictError):
    """Rejected before registration, Agent execution or any tool side effect."""


class ApplicationContextTool(ToolBase):
    name = "application_context"
    description = "读取当前应用冻结的目标与成员配置"
    input_schema = {"type": "object", "properties": {}, "additionalProperties": False}
    is_concurrency_safe = True
    is_read_only = True
    is_external_tool = False
    is_mcp = False

    def __init__(self, client: ExecutionClient) -> None:
        self.control = client

    async def check_permissions(self, tool_input, context):
        return PermissionDecision(behavior=PermissionBehavior.ALLOW, message="运行授权只读工具")

    async def __call__(self, **kwargs):
        result = await self.control.call("tools/application_context/invoke", {
            "operationId": operation_id(self.control.request.run_id), "input": {},
        })
        return ToolChunk(content=[TextBlock(text=result["text"])])


class ManagedRuntime:
    """Persistent admission first; tracked tasks and fencing own every side effect."""

    def __init__(self, base_url: str) -> None:
        self.base_url = base_url
        self.runtime_id = f"agentscope-{uuid4()}"
        self.tasks: dict[str, asyncio.Task] = {}
        self.stopping = False
        self.service = None

    async def open(self):
        if self.service is None:
            self.service = OfficialService()
        await self.service.open()

    async def start(self, request: AgentRunStart, token: str) -> None:
        await self.open()
        if self.stopping:
            raise RuntimeError("RUNTIME_STOPPING")
        actual_digest = os.getenv("AGENT_RUNTIME_IMAGE_DIGEST", "")
        if actual_digest != request.expected_runtime_image_digest:
            raise RuntimeImageMismatch("RUNTIME_IMAGE_MISMATCH")
        client = ExecutionClient(self.base_url, request, token)
        try:
            # Database ACK, not in-process dictionary, decides whether to execute.
            registration = ExecutionRegistration.model_validate({
                "runtimeExecutionKey": request.runtime_execution_key,
                "dispatchRevision": request.dispatch_revision,
                "leaseEpoch": request.lease_epoch, "runtimeId": self.runtime_id,
                "runtimeImageDigest": actual_digest,
            })
            reply = await client.call("register", registration.model_dump(mode="json", by_alias=True))
            if not reply["accepted"]:
                await client.close()
                return
            task = asyncio.create_task(self.execute(request, client))
            self.tasks[request.runtime_execution_key] = task
            task.add_done_callback(lambda _: self.tasks.pop(request.runtime_execution_key, None))
        except BaseException:
            await client.close()
            raise

    async def execute(self, request: AgentRunStart, client: ExecutionClient) -> None:
        seq = 0
        lock = asyncio.Lock()
        agents = []
        skill_directory = tempfile.TemporaryDirectory(prefix="ai-studio-skills-")
        texts: dict[str, str] = {}
        secrets: list[str] = []
        model_spans: dict[str, str] = {}
        member_instances: dict[str, str] = {}
        invocation_parents: dict[str, str] = {}
        tool_spans: dict[tuple[str, str], str] = {}
        tool_parents: dict[tuple[str, str], str] = {}
        member_locks: dict[str, asyncio.Lock] = {}
        delegation_failures: list[str] = []
        cancel_reason = None
        stage = "SNAPSHOT_INVALID"
        persistence_failed = False
        main_task = asyncio.current_task()

        def redact(value):
            if isinstance(value, str):
                for secret in secrets:
                    value = value.replace(secret, "[REDACTED]")
                return value
            if isinstance(value, dict):
                return {key: "[REDACTED]" if key.lower() in {"apikey", "api_key", "authorization", "password"}
                        else redact(item) for key, item in value.items()}
            if isinstance(value, list):
                return [redact(item) for item in value]
            return value

        async def emit(event_type: str, payload: dict, member_key: str | None = None,
                       source_event_id: str | None = None) -> None:
            nonlocal seq, persistence_failed
            # Framework timestamps precede persistence/ACK latency. AgentScope
            # emits local ISO timestamps without an offset; normalize on the
            # same host instead of treating them as UTC or measuring DB delay.
            framework_event = payload.get("frameworkEvent", {})
            occurred_at = datetime.now(timezone.utc)
            if framework_event.get("created_at"):
                occurred_at = datetime.fromisoformat(framework_event["created_at"]).astimezone(timezone.utc)
            async with lock:
                seq += 1
                instance_id = member_instances.get(member_key) if member_key else None
                framework_event = payload.get("frameworkEvent", {})
                tool_id = framework_event.get("tool_call_id")
                span_id = tool_spans.get((member_key, tool_id)) if tool_id else model_spans.get(member_key)
                parent_id = tool_parents.get((member_key, tool_id)) if tool_id else instance_id if span_id else invocation_parents.get(member_key)
                event = AgentEvent.model_validate({
                    "schemaVersion": "agent-event/0.1.0", "eventId": str(uuid4()),
                    "eventType": event_type, "runId": str(request.run_id),
                    "sourceId": self.runtime_id, "sourceEventId": source_event_id or str(uuid4()),
                    "sourceSeq": str(seq), "occurredAt": occurred_at,
                    "instanceId": instance_id, "spanId": span_id or instance_id, "parentSpanId": parent_id,
                    "causalLinks": [member_instances[key] for key in payload.get("parentMemberKeys", []) if key in member_instances],
                    "completeness": "redacted", "payload": redact({"memberKey": member_key,
                        "executionId": str(uuid5(request.run_id, f"{request.runtime_execution_key}:{request.lease_epoch}")),
                        "executionIdentityId": str(request.execution_identity_id),
                        "runtimeExecutionKey": request.runtime_execution_key, "leaseEpoch": request.lease_epoch,
                        "serviceEntry": "agentscope.app.ChatService.run", "frameworkVersion": "2.0.8", **payload}),
                })
                # A failed ACK aborts the execution; no later success is emitted.
                try:
                    await client.call("events", {"events": [event.model_dump(mode="json", by_alias=True, exclude_none=True)]})
                except Exception:
                    persistence_failed = True
                    raise

        async def heartbeat() -> None:
            nonlocal cancel_reason
            while True:
                await asyncio.sleep(float(os.getenv("AGENT_HEARTBEAT_SECONDS", "5")))
                try:
                    reply = await client.call("heartbeat", {})
                    if reply["cancelRequested"]:
                        cancel_reason = "user"
                        main_task.cancel()
                        return
                except Exception:
                    cancel_reason = "lease_lost"
                    main_task.cancel()
                    return

        beat = asyncio.create_task(heartbeat())
        finish = {"status": "unknown", "errorCode": "RUNTIME_INTERRUPTED"}
        try:
            snapshot = AuthorizedSnapshot.model_validate(await client.call("snapshot"))
            secrets.extend(m.model.api_key.get_secret_value() for m in snapshot.members if m.model.api_key.get_secret_value())
            if (snapshot.snapshot_hash != request.snapshot_hash or
                    snapshot.run_id != request.run_id or snapshot.session_id != request.session_id
                    or snapshot.application_version_id != request.application_version_id):
                raise UnsupportedConfiguration("SNAPSHOT_IDENTITY_MISMATCH")
            if snapshot.template_key == "single" and len(snapshot.members) != 1:
                raise UnsupportedConfiguration("SINGLE_MEMBER_COUNT_INVALID")
            if snapshot.template_key in {"parallel", "supervisor"} and len(snapshot.members) < 2:
                raise UnsupportedConfiguration("MULTI_MEMBER_COUNT_INVALID")
            # Resolve authorized resources before entering the official service.
            stage = "AGENT_FACTORY_FAILED"

            async def invoke_delegate(target, content, op_id):
                member, agent = next(pair for pair in agents if pair[0].key == target)
                leader_key = snapshot.members[0].key
                await emit("agent.delegation.requested", {"operationId": op_id,
                    "targetMemberKey": target, "task": content}, leader_key)
                try:
                    result = await reply(member, agent, content, "delegated", (leader_key,))
                except BaseException:
                    delegation_failures.append(target)
                    await emit("agent.delegation.failed", {"operationId": op_id,
                        "targetMemberKey": target}, leader_key)
                    raise
                await emit("agent.delegation.completed", {"operationId": op_id,
                    "targetMemberKey": target}, leader_key)
                return result

            for member in snapshot.members:
                if any(tool.get("id") != "application_context" for tool in member.tools):
                    raise UnsupportedConfiguration("TOOL_BINDING_NOT_IMPLEMENTED")
                async def capture(body, key=member.key):
                    await emit("context.snapshot.created", {"finalRequest": body}, key)
                async def capture_usage(raw_usage, key=member.key):
                    await emit("model.usage.reported", {"rawUsage": raw_usage,
                        "purpose": model_call_purpose.get()}, key)
                member_directory = os.path.join(skill_directory.name, str(uuid4()))
                os.mkdir(member_directory, mode=0o700)
                loaders, skill_tools = await load_skills(member, client, member_directory, emit)
                tools = ([ApplicationContextTool(client)] if member.tools else []) + await load_mcp_tools(member, client) + skill_tools
                if member.allow_targets:
                    tools.append(DelegateToMember(member, request.run_id, invoke_delegate))
                middleware = [ToolIdentityMiddleware(scope=lambda key=member.key: member_instances[key]), ContextObservationMiddleware(member.key, emit, redact)]
                if member.memory_resource_ids:
                    middleware.append(ScopedMemoryMiddleware(member, client, emit, redact))
                async def persist_state(state, bound_member=member):
                    if state.has_awaiting_tool_calls(bound_member.name):
                        raise UnsupportedConfiguration("CHECKPOINT_PENDING_TOOL")
                    state_json = json.dumps(redact(state.model_dump(mode="json")), ensure_ascii=False, separators=(",", ":"))
                    if len(state_json.encode()) > 256 * 1024:
                        raise UnsupportedConfiguration("CHECKPOINT_TOO_LARGE")
                    digest = hashlib.sha256(state_json.encode()).hexdigest()
                    await client.call("checkpoints", {"memberKey": bound_member.key, "frameworkVersion": "2.0.8",
                        "stateSchemaVersion": "agentscope-state/2.0.8", "stateJson": state_json,
                        "hash": digest, "boundary": "reply_completed"})
                    await emit("context.checkpoint.created", {"hash": digest}, bound_member.key)
                agent = Invocation(member=member, session_id=f"{request.session_id}:{member.key}",
                    user_id=f"{request.workspace_id}:{request.owner_user_id}",
                    agent_id=f"{request.application_version_id}:{member.key}",
                    capture=capture, usage=capture_usage, persist_event=emit,
                    persist_state=persist_state, redact=redact, tools=tools, loaders=loaders, middlewares=middleware,
                    state=AgentState(session_id=f"{request.session_id}:{member.key}"))
                agents.append((member, agent))
                member_locks[member.key] = asyncio.Lock()
                checkpoint_reply = await client.call(f"checkpoints?memberKey={quote(member.key, safe='')}")
                checkpoint = checkpoint_reply["checkpoint"]
                if checkpoint_reply.get("stateReset"):
                    await emit("context.state.reset", {"reason": checkpoint_reply["reason"],
                        "chatHistoryRetained": True}, member.key)
                if checkpoint is not None:
                    if (checkpoint["frameworkVersion"] != "2.0.8"
                            or checkpoint["stateSchemaVersion"] != "agentscope-state/2.0.8"
                            or hashlib.sha256(checkpoint["stateJson"].encode()).hexdigest() != checkpoint["hash"]):
                        raise UnsupportedConfiguration("CHECKPOINT_VERSION_OR_HASH_MISMATCH")
                    restored = AgentState.model_validate_json(checkpoint["stateJson"])
                    if restored.session_id != f"{request.session_id}:{member.key}" or restored.has_awaiting_tool_calls(member.name):
                        raise UnsupportedConfiguration("CHECKPOINT_NOT_SAFE_TO_RESUME")
                    agent.state = restored
                    await emit("context.checkpoint.restored", {"hash": checkpoint["hash"]}, member.key)
            stage = "AGENTSCOPE_MODEL_EXECUTION_FAILED"

            async def reply_events(member, agent, content, round_name="execute", parents=()):
                texts[member.key] = ""
                completed = False
                pending_text = ""
                output_group = None
                member_instances[member.key] = str(uuid4())
                if round_name == "delegated" and parents:
                    invocation_parents[member.key] = tool_spans.get((parents[0], current_tool_call.get())) or model_spans.get(parents[0]) or member_instances[parents[0]]
                await emit("agent.delegation.started", {"round": round_name, "parentMemberKeys": list(parents)}, member.key)
                names = {"REPLY_START": "agent.instance.started", "REPLY_END": "agent.instance.completed",
                         "MODEL_CALL_START": "model.call.started", "MODEL_CALL_END": "model.call.completed",
                         "TEXT_BLOCK_DELTA": "agent.output.delta", "TOOL_CALL_START": "tool.operation.declared",
                         "TOOL_CALL_DELTA": "tool.operation.input.delta", "TOOL_RESULT_START": "tool.operation.started",
                         "TOOL_RESULT_TEXT_DELTA": "tool.operation.result.delta", "TOOL_RESULT_DATA_DELTA": "tool.operation.result.data",
                         "TOOL_RESULT_END": "tool.operation.succeeded"}
                async def on_event(event):
                    nonlocal completed, pending_text, output_group
                    if event.type == "MODEL_CALL_END" and pending_text:
                        await emit("agent.output.delta", {"frameworkEvent": {"delta": redact(pending_text), "reply_id": event.reply_id}, "outputGroup": output_group}, member.key)
                        pending_text = ""
                    if event.type == "MODEL_CALL_START":
                        model_spans[member.key] = str(uuid5(request.execution_identity_id, event.id))
                    if event.type == "TOOL_CALL_START":
                        identity = (member.key, event.tool_call_id)
                        tool_spans[identity] = str(uuid5(request.run_id, f"{member_instances[member.key]}:{event.tool_call_id}"))
                        tool_parents[identity] = model_spans.get(member.key) or member_instances[member.key]
                    if isinstance(event, TextBlockDeltaEvent):
                        if cancel_reason or self.stopping:
                            return
                        texts[member.key] += event.delta
                        pending_text += event.delta
                        output_group = f"{event.reply_id}:{model_spans.get(member.key, 'uncollected')}"
                    # Do not archive framework exception strings (may echo URLs/keys).
                    payload = event.model_dump(mode="json", exclude={"error", "metadata"})
                    if payload.get("tool_call_id"):
                        payload["operationId"] = str(uuid5(request.run_id, f"{member_instances[member.key]}:{payload['tool_call_id']}"))
                    if isinstance(event, TextBlockDeltaEvent):
                        # Hold a suffix so a credential split across streaming chunks cannot leak.
                        cut = max(0, len(pending_text) - max((len(s) for s in secrets), default=1) + 1)
                        for secret in secrets:
                            start = pending_text.find(secret)
                            if 0 <= start < cut < start + len(secret):
                                cut = start
                        payload["delta"] = redact(pending_text[:cut])
                        pending_text = pending_text[cut:]
                        if not payload["delta"]:
                            return
                    if event.type in names:
                        mapped = names[event.type]
                        if event.type == "TOOL_RESULT_END" and event.state != "success":
                            mapped = "tool.operation.failed"
                        if isinstance(event, ReplyEndEvent) and event.finished_reason != "completed":
                            mapped = "agent.instance.interrupted" if event.finished_reason == "interrupted" else "agent.instance.failed"
                        await emit(mapped, {"frameworkEvent": payload, "round": round_name,
                                            **({"outputGroup": output_group} if isinstance(event, TextBlockDeltaEvent) else {}),
                                            "parentMemberKeys": list(parents)}, member.key, event.id)
                    if isinstance(event, ReplyEndEvent):
                        if pending_text:
                            await emit("agent.output.delta", {"frameworkEvent": {"delta": redact(pending_text),"reply_id":event.reply_id}, "outputGroup":output_group}, member.key)
                            pending_text = ""
                        if event.finished_reason != "completed":
                            if cancel_reason or self.stopping:
                                raise asyncio.CancelledError()
                            raise RuntimeError("AGENTSCOPE_REPLY_INCOMPLETE")
                        completed = True
                    if event.type == "MODEL_CALL_END":
                        model_spans.pop(member.key, None)
                await self.service.run(agent, UserMsg(name="user", content=content), on_event)
                if not completed:
                    raise RuntimeError("AGENTSCOPE_REPLY_NO_TERMINAL_EVENT")
                return texts[member.key]

            async def reply(member, agent, content, round_name="execute", parents=()):
                deadline = asyncio.timeout(member.execution_policy.timeout_seconds)
                try:
                    # 一个成员的 AgentState 不能被两个工具调用同时改写。
                    async with member_locks[member.key]:
                        async with deadline:
                            return await reply_events(member, agent, content, round_name, parents)
                except Exception as error:
                    # 框架可能先产生 interrupted 终止事件，再重新抛出 CancelledError。
                    # 本地 deadline 已到期时不能将该事件误报为普通模型失败或用户停止。
                    if not deadline.expired():
                        raise
                    await emit("agent.instance.failed", {"errorCode": "MEMBER_TIMEOUT",
                        "timeoutSeconds": member.execution_policy.timeout_seconds}, member.key)
                    raise UnsupportedConfiguration("MEMBER_TIMEOUT") from error

            if snapshot.template_key == "parallel":
                workers, (aggregator, aggregate_agent) = agents[:-1], agents[-1]
                async with asyncio.TaskGroup() as group:
                    children = [group.create_task(reply(m, a, snapshot.input.text, "parallel")) for m, a in workers]
                collected = "\n\n".join(f"[{m.key}]\n{child.result()}" for (m, _), child in zip(workers, children))
                result = await reply(aggregator, aggregate_agent,
                    f"原始任务：\n{snapshot.input.text}\n成员结果：\n{collected}\n请基于上述实际结果汇总。",
                    "aggregate", tuple(m.key for m, _ in workers))
            elif snapshot.template_key == "supervisor":
                leader, leader_agent = agents[0]
                # 由主 Agent 的正式工具循环决定是否、何时委派，未选中的成员不产生调用。
                result = await reply(leader, leader_agent, snapshot.input.text, "supervisor")
                if delegation_failures:
                    raise UnsupportedConfiguration("DELEGATED_MEMBER_FAILED")
            else:
                result = snapshot.input.text
                previous = ()
                for member, agent in agents:
                    result = await reply(member, agent, result, parents=previous)
                    previous = (member.key,)
            finish = {"status": "succeeded", "result": {"text": result[:200000]}}
        except asyncio.CancelledError:
            finish = {"status": "cancelled" if cancel_reason == "user" else "unknown",
                      "errorCode": "USER_CANCELLED" if cancel_reason == "user" else "EXECUTION_INTERRUPTED",
                      "result": {"text": "\n\n".join(texts.values())[:200000]}}
        except Exception as error:
            code = str(error) if isinstance(error, UnsupportedConfiguration) else stage
            finish = {"status": "unknown" if persistence_failed else "failed", "errorCode": code,
                      "safeMessage": "Agent执行失败；请检查配置与持久化事件。",
                      "result": {"text": "\n\n".join(texts.values())[:200000]}}
        finally:
            beat.cancel()
            await asyncio.gather(beat, return_exceptions=True)
            try:
                terminal = ExecutionFinish.model_validate(redact(finish))
                await client.call("finish", terminal.model_dump(mode="json", by_alias=True, exclude_none=True))
            except Exception:
                # Missing durable finish is reconciled as unknown by the platform lease reaper.
                pass
            await client.close()
            skill_directory.cleanup()

    async def close(self) -> None:
        self.stopping = True
        pending = list(self.tasks.values())
        for task in pending:
            task.cancel()
        await asyncio.gather(*pending, return_exceptions=True)
        if self.service is not None:
            await self.service.close()
