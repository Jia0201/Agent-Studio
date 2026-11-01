"""End-to-end Mock checks for WP-05/06 runtime-side boundaries."""

from __future__ import annotations

import json
from uuid import UUID

import httpx
import pytest

from ai_studio_agent_runtime.control_plane import (
    ControlPlaneClient,
    RevisionConflictError,
    ScopedExecution,
)
from ai_studio_agent_runtime.event_mapper import (
    RuntimeEventContext,
    RuntimeObservation,
    map_observation,
)
from ai_studio_agent_runtime.mcp_tools import (
    AllowedToolRegistry,
    McpToolDescriptor,
    ToolBindingError,
)
from ai_studio_agent_runtime.ports import (
    MemoryQuery,
    ResourceScope,
    selected_memory_text,
)
from ai_studio_agent_runtime.request_capture import (
    ParameterSetting,
    RetryOwnership,
    SettingMode,
    SystemPromptSetting,
    build_model_request,
    capture_final_request,
)


RUN_ID = UUID("00000000-0000-4000-8000-000000000101")
WORKSPACE = UUID("00000000-0000-4000-8000-000000000001")
OWNER = UUID("00000000-0000-4000-8000-000000000002")
APP_VERSION = UUID("00000000-0000-4000-8000-000000000004")
SESSION = UUID("00000000-0000-4000-8000-000000000003")
SKILL_A = UUID("30000000-0000-4000-8000-000000000001")
SKILL_B = UUID("30000000-0000-4000-8000-000000000002")
MEMORY_ID = UUID("40000000-0000-4000-8000-000000000001")


class FakeControlPlane:
    def __init__(self) -> None:
        self.requests: list[httpx.Request] = []

    async def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        assert request.headers["authorization"] == "Bearer scoped-token"
        assert request.headers["x-agent-run-id"] == str(RUN_ID)
        assert request.headers["x-agent-lease-epoch"] == "3"
        if request.url.path.startswith("/internal/agent-resources/"):
            resource_id = UUID(request.url.path.split("/")[-2])
            suffix = "a" if resource_id == SKILL_A else "b"
            return httpx.Response(
                200,
                json={
                    "resourceVersionId": str(resource_id),
                    "contentHash": suffix * 64,
                    "name": f"skill-{suffix}",
                    "description": f"member {suffix} instructions",
                    "instructions": f"only-{suffix}",
                    "executionMode": "instruction_only",
                    "scriptsDeclared": False,
                },
            )
        if request.url.path == "/internal/agent-memory:query":
            body = json.loads(request.content)
            member = body["memberKey"]
            return httpx.Response(
                200,
                json={
                    "items": [
                        {
                            "memoryVersionId": str(MEMORY_ID),
                            "text": f"selected-{member}",
                            "contentHash": "c" * 64,
                            "selected": True,
                        },
                        {
                            "memoryVersionId": "40000000-0000-4000-8000-000000000002",
                            "text": f"candidate-not-injected-{member}",
                            "contentHash": "d" * 64,
                            "selected": False,
                        },
                    ],
                },
            )
        if request.url.path == "/internal/agent-memory:cas":
            body = json.loads(request.content)
            if body["expectedRevision"] != 4:
                return httpx.Response(409, json={"code": "REVISION_CONFLICT"})
            return httpx.Response(200, json={"revision": 5})
        return httpx.Response(404)


def _scope(member: str) -> ResourceScope:
    return ResourceScope(WORKSPACE, OWNER, APP_VERSION, member)


@pytest.mark.asyncio
async def test_two_members_skill_mcp_and_memory_boundaries() -> None:
    fake = FakeControlPlane()
    execution = ScopedExecution(RUN_ID, 3, "scoped-token")
    async with ControlPlaneClient(
        "https://control.invalid",
        execution,
        transport=httpx.MockTransport(fake),
    ) as client:
        skill_a = await client.load_skill(_scope("member-a"), SKILL_A)
        skill_b = await client.load_skill(_scope("member-b"), SKILL_B)
        memory_a = await client.query_memory(
            MemoryQuery(_scope("member-a"), SESSION, "customer", 5),
        )
        memory_b = await client.query_memory(
            MemoryQuery(_scope("member-b"), SESSION, "knowledge", 5),
        )

    assert skill_a.instructions == "only-a"
    assert skill_b.instructions == "only-b"
    assert selected_memory_text(memory_a) == "selected-member-a"
    assert selected_memory_text(memory_b) == "selected-member-b"
    assert "candidate-not-injected" not in selected_memory_text(memory_a)

    crm = McpToolDescriptor(
        connection_version_id=UUID("50000000-0000-4000-8000-000000000001"),
        namespace="crm",
        tool_name="search",
        schema_hash="e" * 64,
        input_schema={"type": "object"},
    )
    knowledge = McpToolDescriptor(
        connection_version_id=UUID("50000000-0000-4000-8000-000000000002"),
        namespace="knowledge",
        tool_name="search",
        schema_hash="f" * 64,
        input_schema={"type": "object"},
    )
    registry = AllowedToolRegistry((crm, knowledge))
    assert registry.resolve("crm.search").connection_version_id != registry.resolve(
        "knowledge.search",
    ).connection_version_id
    with pytest.raises(ToolBindingError):
        registry.resolve("search")


@pytest.mark.asyncio
async def test_memory_commit_uses_revision_cas() -> None:
    fake = FakeControlPlane()
    async with ControlPlaneClient(
        "https://control.invalid",
        ScopedExecution(RUN_ID, 3, "scoped-token"),
        transport=httpx.MockTransport(fake),
    ) as client:
        assert await client.cas_memory(
            scope=_scope("member-a"),
            memory_item_id=MEMORY_ID,
            expected_revision=4,
            text="updated",
            operation_id="memory:member-a:1",
        ) == 5
        with pytest.raises(RevisionConflictError):
            await client.cas_memory(
                scope=_scope("member-a"),
                memory_item_id=MEMORY_ID,
                expected_revision=3,
                text="stale",
                operation_id="memory:member-a:2",
            )


def test_final_request_omit_and_zero_false_are_preserved() -> None:
    request = build_model_request(
        system_prompt=SystemPromptSetting(SettingMode.OMIT),
        history=({"role": "user", "content": "hello"},),
        parameters={
            "temperature": ParameterSetting(SettingMode.EXPLICIT, 0),
            "stream": ParameterSetting(SettingMode.EXPLICIT, False),
            "top_p": ParameterSetting(SettingMode.VENDOR_DEFAULT),
        },
    )
    capture = capture_final_request(request)

    assert all(message["role"] != "system" for message in request.messages)
    assert request.parameters == {"temperature": 0, "stream": False}
    assert capture.completeness == "complete"
    assert '"temperature":0' in (capture.serialized_request or "")
    assert '"stream":false' in (capture.serialized_request or "")


def test_capture_failure_is_truthfully_not_captured() -> None:
    request = build_model_request(
        system_prompt=SystemPromptSetting(SettingMode.EXPLICIT, "prompt"),
        history=({"role": "user", "content": {"not", "json"}},),
        parameters={},
    )
    capture = capture_final_request(request)
    event = map_observation(
        RuntimeObservation.FINAL_REQUEST_CAPTURE_FAILED,
        RuntimeEventContext(
            run_id=str(RUN_ID),
            source_id="runtime-1",
            source_event_id="capture-failed-1",
            source_seq=9,
        ),
        {"errorCode": capture.safe_error_code},
        completeness=capture.completeness,
    )

    assert capture.serialized_request is None
    assert capture.completeness == "not_captured"
    assert event.completeness == "not_captured"
    assert "messages" not in event.payload


def test_platform_owned_request_cannot_be_retried_by_runtime() -> None:
    RetryOwnership(owner="runtime", max_attempts=2).assert_runtime_may_retry()
    with pytest.raises(RuntimeError):
        RetryOwnership(owner="platform", max_attempts=1).assert_runtime_may_retry()

