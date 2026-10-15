"""Frozen ``agent-contract/0.1.0`` request models used by the runtime edge."""

from __future__ import annotations

from datetime import datetime
from typing import Annotated, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field

from . import AGENTSCOPE_VERSION, CONTRACT_VERSION


class ContractModel(BaseModel):
    """Base model that rejects fields not present in the frozen contract."""

    model_config = ConfigDict(extra="forbid", populate_by_name=True)


class UserCaller(ContractModel):
    type: Literal["user"]
    id: UUID


class InvocationTokenCaller(ContractModel):
    type: Literal["invocation_token"]
    id: UUID


Caller = Annotated[
    UserCaller | InvocationTokenCaller,
    Field(discriminator="type"),
]


class FrameworkDescriptor(ContractModel):
    name: Literal["agentscope"]
    version: Literal[AGENTSCOPE_VERSION]
    contract_version: Literal[CONTRACT_VERSION] = Field(alias="contractVersion")


class AgentRunStart(ContractModel):
    """Exact Python counterpart of ``agent-run-start/0.1.0``."""

    schema_version: Literal["agent-run-start/0.1.0"] = Field(
        alias="schemaVersion",
    )
    run_id: UUID = Field(alias="runId")
    workspace_id: UUID = Field(alias="workspaceId")
    owner_user_id: UUID = Field(alias="ownerUserId")
    session_id: UUID = Field(alias="sessionId")
    application_version_id: UUID = Field(alias="applicationVersionId")
    source_draft_revision: int | None = Field(
        alias="sourceDraftRevision",
        ge=0,
    )
    release_id: UUID | None = Field(alias="releaseId")
    deployment_id: UUID | None = Field(alias="deploymentId")
    execution_identity_id: UUID = Field(alias="executionIdentityId")
    trigger_type: Literal[
        "draft_debug",
        "published_api",
        "test_suite",
        "external",
    ] = Field(alias="triggerType")
    caller: Caller
    snapshot_hash: str = Field(alias="snapshotHash", pattern=r"^[a-f0-9]{64}$")
    dispatch_revision: int = Field(alias="dispatchRevision", gt=0)
    lease_epoch: int = Field(alias="leaseEpoch", ge=0)
    runtime_execution_key: str = Field(
        alias="runtimeExecutionKey",
        min_length=1,
        max_length=180,
    )
    expected_runtime_image_digest: str = Field(
        alias="expectedRuntimeImageDigest",
        pattern=r"^sha256:[a-f0-9]{64}$",
    )
    framework: FrameworkDescriptor


class AgentEvent(ContractModel):
    """Exact Python counterpart of ``agent-event/0.1.0``."""

    schema_version: Literal["agent-event/0.1.0"] = Field(alias="schemaVersion")
    event_id: UUID = Field(alias="eventId")
    event_type: str = Field(alias="eventType", pattern=r"^[a-z][a-z0-9_.-]{2,80}$")
    run_id: UUID = Field(alias="runId")
    source_id: str = Field(alias="sourceId", min_length=1, max_length=120)
    source_event_id: str = Field(
        alias="sourceEventId",
        min_length=1,
        max_length=160,
    )
    source_seq: str = Field(alias="sourceSeq", pattern=r"^(0|[1-9][0-9]*)$")
    event_sequence: str | None = Field(
        default=None,
        alias="eventSequence",
        pattern=r"^(0|[1-9][0-9]*)$",
    )
    instance_id: UUID | None = Field(default=None, alias="instanceId")
    span_id: UUID | None = Field(default=None, alias="spanId")
    parent_span_id: UUID | None = Field(default=None, alias="parentSpanId")
    causal_links: list[UUID] | None = Field(default=None, alias="causalLinks", max_length=32)
    occurred_at: datetime = Field(alias="occurredAt")
    received_at: datetime | None = Field(default=None, alias="receivedAt")
    completeness: Literal["complete", "partial", "redacted", "not_captured"]
    payload: dict[str, object]
    payload_asset_id: UUID | None = Field(default=None, alias="payloadAssetId")
