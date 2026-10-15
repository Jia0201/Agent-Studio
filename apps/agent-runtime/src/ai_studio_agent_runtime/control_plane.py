"""Scoped HTTP client for the frozen Node control-plane internal APIs."""

from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

import httpx
from pydantic import BaseModel, ConfigDict, Field

from .ports import MemoryItem, MemoryQuery, ResourceScope, SkillBinding


class ControlPlaneError(RuntimeError):
    """Safe, normalized control-plane failure."""


class RevisionConflictError(ControlPlaneError):
    """The memory revision changed before the CAS write."""


class Payload(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)


class SkillPayload(Payload):
    resource_version_id: UUID = Field(alias="resourceVersionId")
    content_hash: str = Field(alias="contentHash", pattern=r"^[a-f0-9]{64}$")
    name: str = Field(min_length=1, max_length=120)
    description: str = Field(max_length=500)
    instructions: str = Field(max_length=51200)
    execution_mode: str = Field(alias="executionMode")
    scripts_declared: bool = Field(alias="scriptsDeclared")


class MemoryItemPayload(Payload):
    memory_item_id: UUID | None = Field(default=None, alias="memoryItemId")
    revision: int | None = Field(default=None, ge=1)
    memory_version_id: UUID = Field(alias="memoryVersionId")
    text: str
    content_hash: str = Field(alias="contentHash", pattern=r"^[a-f0-9]{64}$")
    selected: bool


class MemoryQueryPayload(Payload):
    items: list[MemoryItemPayload]


class MemoryCasPayload(Payload):
    revision: int = Field(ge=0)


@dataclass(frozen=True)
class ScopedExecution:
    run_id: UUID
    lease_epoch: int
    token: str


class ControlPlaneClient:
    """No storage credentials, no catalog copy, no automatic retries."""

    def __init__(
        self,
        base_url: str,
        execution: ScopedExecution,
        *,
        transport: httpx.AsyncBaseTransport | None = None,
        timeout_seconds: float = 10.0,
    ) -> None:
        self._execution = execution
        self._client = httpx.AsyncClient(
            base_url=base_url,
            transport=transport,
            timeout=timeout_seconds,
            follow_redirects=False,
            headers={
                "Authorization": f"Bearer {execution.token}",
                "X-Agent-Run-Id": str(execution.run_id),
                "X-Agent-Lease-Epoch": str(execution.lease_epoch),
            },
        )

    async def close(self) -> None:
        await self._client.aclose()

    async def __aenter__(self) -> ControlPlaneClient:
        return self

    async def __aexit__(self, *_args: object) -> None:
        await self.close()

    async def load_skill(
        self,
        scope: ResourceScope,
        resource_version_id: UUID,
    ) -> SkillBinding:
        # Scope is part of the immutable binding checked by the caller, while
        # the control plane resolves the authoritative owner/session from the
        # scoped internal identity. Do not send client-asserted ownership as a
        # resource lookup override.
        _ = scope
        response = await self._client.get(
            f"/internal/agent-resources/{resource_version_id}/content",
        )
        _require_success(response)
        payload = SkillPayload.model_validate(response.json())
        if payload.resource_version_id != resource_version_id:
            raise ControlPlaneError("resource version mismatch")
        if payload.execution_mode != "instruction_only" or payload.scripts_declared:
            raise ControlPlaneError("runtime refuses executable Skill content")
        return SkillBinding(
            resource_version_id=payload.resource_version_id,
            content_hash=payload.content_hash,
            name=payload.name,
            description=payload.description,
            instructions=payload.instructions,
        )

    async def query_memory(self, request: MemoryQuery) -> tuple[MemoryItem, ...]:
        response = await self._client.post(
            "/internal/agent-memory:query",
            json={
                **_scope_json(request.scope),
                "sessionId": str(request.session_id),
                "queryText": request.query_text,
                "limit": request.limit,
            },
        )
        _require_success(response)
        payload = MemoryQueryPayload.model_validate(response.json())
        return tuple(
            MemoryItem(
                memory_version_id=item.memory_version_id,
                text=item.text,
                content_hash=item.content_hash,
                selected=item.selected,
            )
            for item in payload.items
        )

    async def cas_memory(
        self,
        *,
        scope: ResourceScope,
        memory_item_id: UUID,
        expected_revision: int,
        text: str,
        operation_id: str,
    ) -> int:
        response = await self._client.post(
            "/internal/agent-memory:cas",
            json={
                **_scope_json(scope),
                "memoryItemId": str(memory_item_id),
                "expectedRevision": expected_revision,
                "text": text,
                "operationId": operation_id,
            },
        )
        if response.status_code == 409:
            raise RevisionConflictError("memory revision conflict")
        _require_success(response)
        return MemoryCasPayload.model_validate(response.json()).revision


def _scope_json(scope: ResourceScope) -> dict[str, str]:
    return {
        "workspaceId": str(scope.workspace_id),
        "ownerUserId": str(scope.owner_user_id),
        "applicationVersionId": str(scope.application_version_id),
        "memberKey": scope.member_key,
    }


def _require_success(response: httpx.Response) -> None:
    if response.is_success:
        return
    raise ControlPlaneError(f"control plane returned HTTP {response.status_code}")
