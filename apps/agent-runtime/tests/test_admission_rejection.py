import json
from pathlib import Path
from unittest.mock import AsyncMock, patch

from fastapi.testclient import TestClient
from ai_studio_agent_runtime.app import create_app
from ai_studio_agent_runtime.runtime import ManagedRuntime


def test_build_mismatch_is_an_explicit_pre_execution_rejection(monkeypatch, caplog):
    fixture = Path(__file__).resolve().parents[3] / "packages/contracts/agent/fixtures/g0-scenarios.json"
    request = json.loads(fixture.read_text())["draftRun"]
    actual = "sha256:" + "f" * 64
    monkeypatch.setenv("AGENT_RUNTIME_IMAGE_DIGEST", actual)
    monkeypatch.setenv("AGENT_RUNTIME_AUTH_KEY", "private-internal-token")
    runtime = ManagedRuntime("http://127.0.0.1:1")
    with patch.object(runtime, "open", new=AsyncMock()), patch.object(runtime, "close", new=AsyncMock()), patch("ai_studio_agent_runtime.runtime.ExecutionClient") as execution:
        with TestClient(create_app(runtime)) as client:
            response = client.post("/internal/runtime/executions", json=request,
                headers={"Authorization": "Bearer private-internal-token", "X-Agent-Control-Token": "private-grant"})
        assert response.status_code == 409
        assert response.json()["detail"] == {
            "code": "RUNTIME_IMAGE_MISMATCH", "accepted": False,
            "runId": request["runId"], "runtimeExecutionKey": request["runtimeExecutionKey"],
        }
        execution.assert_not_called()
        assert not runtime.tasks
        assert "RUNTIME_IMAGE_MISMATCH" in caplog.text
        assert "private-internal-token" not in caplog.text
        assert "private-grant" not in caplog.text
