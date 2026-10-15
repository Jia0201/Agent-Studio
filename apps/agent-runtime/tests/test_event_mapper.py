"""Frozen event mapping checks."""

from ai_studio_agent_runtime.event_mapper import (
    RuntimeEventContext,
    RuntimeObservation,
    map_observation,
)


def test_event_mapping_omits_platform_sequence() -> None:
    event = map_observation(
        RuntimeObservation.MODEL_COMPLETED,
        RuntimeEventContext(
            run_id="00000000-0000-4000-8000-000000000101",
            source_id="runtime-1",
            source_event_id="model-call-1-completed",
            source_seq=7,
            instance_id="20000000-0000-4000-8000-000000000001",
        ),
        {"modelCallId": "model-call-1", "usage": None},
        completeness="partial",
    )

    payload = event.model_dump(by_alias=True, exclude_none=True, mode="json")
    assert payload["eventType"] == "model.call.completed"
    assert payload["sourceSeq"] == "7"
    assert payload["completeness"] == "partial"
    assert "eventSequence" not in payload
    assert "receivedAt" not in payload
