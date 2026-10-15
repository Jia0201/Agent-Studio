from uuid import uuid4
from fastapi.testclient import TestClient
from ai_studio_agent_runtime.app import create_app


def payload():
    member_id = str(uuid4())
    return {"applicationVersionId": str(uuid4()), "contentHash": "a" * 64,
            "expectedRuntimeDigest": "sha256:" + "b" * 64, "templateKey": "single",
            "members": [{"key": "main", "name": "真实构造", "systemPrompt": "不要调用模型",
                         "tools": [], "skillVersionIds": [], "mcpConnectionIds": [],
                         "model": {"bindingId": member_id, "adapter": "openai_chat", "model": "test",
                                   "requestUrl": "https://example.invalid/v1/chat/completions", "parameters": {"temperature": 0},
                                   "timeoutMs": 1000, "credentialId": member_id, "deploymentId": member_id,
                                   "deploymentVersion": 1, "credentialHash": "a" * 64,
                                   "parameterDefinitionVersion": 1, "mock": False, "apiKey": "publication-no-model-call"}}]}


def test_real_agentscope_construction_without_model_call(monkeypatch):
    monkeypatch.setenv("AGENT_RUNTIME_AUTH_KEY", "internal-test-token")
    monkeypatch.setenv("AGENT_RUNTIME_IMAGE_DIGEST", "sha256:" + "b" * 64)
    monkeypatch.setenv("AGENT_CONTROL_PLANE_URL", "http://127.0.0.1:1")
    with TestClient(create_app()) as client:
        body = payload()
        path = "/internal/runtime/applications/load"
        assert client.post(path, json=body).status_code == 401
        headers = {"Authorization": "Bearer internal-test-token"}
        response = client.post(path, json=body, headers=headers)
        assert response.status_code == 200, response.text
        assert response.json()["constructedMembers"] == 1
        assert response.json()["modelCallPerformed"] is False
        assert response.json()["resourceConnectionsTested"] is False
        assert "apiKey" not in response.text
        body["expectedRuntimeDigest"] = "sha256:" + "c" * 64
        assert client.post(path, json=body, headers=headers).status_code == 409
