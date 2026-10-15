"""Small, explicit mapping boundary from runtime observations to G0 events."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timezone
from enum import StrEnum
from uuid import uuid4

from .contracts import AgentEvent


class RuntimeObservation(StrEnum):
    RUN_STARTED = "run_started"
    RUN_SUCCEEDED = "run_succeeded"
    RUN_FAILED = "run_failed"
    RUN_CANCELLED = "run_cancelled"
    AGENT_STARTED = "agent_started"
    AGENT_COMPLETED = "agent_completed"
    MODEL_STARTED = "model_started"
    MODEL_COMPLETED = "model_completed"
    TOOL_STARTED = "tool_started"
    TOOL_COMPLETED = "tool_completed"
    SKILL_LOADED = "skill_loaded"
    MEMORY_QUERIED = "memory_queried"
    MEMORY_INJECTED = "memory_injected"
    MEMORY_WRITTEN = "memory_written"
    MEMORY_REJECTED = "memory_rejected"
    FINAL_REQUEST_CAPTURED = "final_request_captured"
    FINAL_REQUEST_CAPTURE_FAILED = "final_request_capture_failed"


EVENT_TYPES: dict[RuntimeObservation, str] = {
    RuntimeObservation.RUN_STARTED: "run.started",
    RuntimeObservation.RUN_SUCCEEDED: "run.succeeded",
    RuntimeObservation.RUN_FAILED: "run.failed",
    RuntimeObservation.RUN_CANCELLED: "run.cancelled",
    RuntimeObservation.AGENT_STARTED: "agent.instance.started",
    RuntimeObservation.AGENT_COMPLETED: "agent.instance.completed",
    RuntimeObservation.MODEL_STARTED: "model.call.started",
    RuntimeObservation.MODEL_COMPLETED: "model.call.completed",
    RuntimeObservation.TOOL_STARTED: "tool.operation.started",
    RuntimeObservation.TOOL_COMPLETED: "tool.operation.succeeded",
    RuntimeObservation.SKILL_LOADED: "skill.loaded",
    RuntimeObservation.MEMORY_QUERIED: "memory.queried",
    RuntimeObservation.MEMORY_INJECTED: "memory.injected",
    RuntimeObservation.MEMORY_WRITTEN: "memory.written",
    RuntimeObservation.MEMORY_REJECTED: "memory.rejected",
    RuntimeObservation.FINAL_REQUEST_CAPTURED: "context.snapshot.created",
    RuntimeObservation.FINAL_REQUEST_CAPTURE_FAILED: "context.snapshot.archive_failed",
}


@dataclass(frozen=True)
class RuntimeEventContext:
    run_id: str
    source_id: str
    source_event_id: str
    source_seq: int
    instance_id: str | None = None
    span_id: str | None = None


def map_observation(
    observation: RuntimeObservation,
    context: RuntimeEventContext,
    payload: dict[str, object],
    *,
    completeness: str = "complete",
) -> AgentEvent:
    """Map only known runtime observations into the frozen event envelope.

    ``eventSequence`` and ``receivedAt`` are intentionally absent: the Node
    control plane allocates them transactionally after accepting the batch.
    """

    now = datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    return AgentEvent.model_validate(
        {
            "schemaVersion": "agent-event/0.1.0",
            "eventId": str(uuid4()),
            "eventType": EVENT_TYPES[observation],
            "runId": context.run_id,
            "sourceId": context.source_id,
            "sourceEventId": context.source_event_id,
            "sourceSeq": str(context.source_seq),
            "instanceId": context.instance_id,
            "spanId": context.span_id,
            "occurredAt": now,
            "completeness": completeness,
            "payload": payload,
        },
    )
