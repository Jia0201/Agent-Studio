import json
import logging
from fastapi.testclient import TestClient
from ai_studio_agent_runtime.app import create_app


def test_runtime_request_log_has_timing_but_no_query_or_authorization(caplog, monkeypatch):
    monkeypatch.setenv("AGENT_RUNTIME_AUTH_KEY", "expected-private-key")
    caplog.set_level(logging.INFO, logger="uvicorn.error")
    with TestClient(create_app()) as client:
        response = client.post("/internal/runtime/executions?secret=private-query",
                               headers={"Authorization": "Bearer private-header"},
                               json={"private": "private-body"})
    assert response.status_code == 401
    records = [json.loads(record.message) for record in caplog.records
               if record.name == "uvicorn.error" and record.message.startswith('{"event":')]
    assert [record["event"] for record in records] == ["runtime.request.started", "runtime.request.completed"]
    assert records[0]["requestId"] == response.headers["x-request-id"]
    assert records[1]["status"] == 401
    assert records[1]["durationMs"] >= 0
    assert "private-" not in json.dumps(records)
