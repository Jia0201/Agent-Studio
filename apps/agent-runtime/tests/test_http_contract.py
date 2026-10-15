"""Real HTTP production-entry tests, no production MockModel path."""
import json
import hashlib
import copy
from uuid import uuid4
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from ai_studio_agent_runtime.app import create_app

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = json.loads((ROOT / "packages/contracts/agent/fixtures/g0-scenarios.json").read_text())


@pytest.fixture
def server(monkeypatch):
    state = {"registered": False, "calls": [], "events": [], "finishes": [], "toolCalls": []}
    resource_id = "00000000-0000-4000-8000-000000000099"
    run = dict(FIXTURE["draftRun"])
    state["run"] = run
    state["checkpoints"] = {}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def send(self, body, code=200):
            self.bytes(json.dumps(body).encode(), "application/json", code)

        def bytes(self, data, media, code=200):
            self.send_response(code)
            self.send_header("Content-Type", media)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self):
            if "/checkpoints?" in self.path:
                self.send({"checkpoint": state["checkpoints"].get(self.path.split("memberKey=")[1])})
                return
            if self.path.endswith("/content"):
                content = "真实Skill内容927"
                self.send({"resourceVersionId": resource_id, "contentHash": hashlib.sha256(content.encode()).hexdigest(),
                    "name": "approved_skill", "description": "本次真实Skill", "instructions": content,
                    "executionMode": "instruction_only", "scriptsDeclared": False})
                return
            snapshot = {"schemaVersion": "agent-execution/0.1.0", "runId": run["runId"], "snapshotHash": run["snapshotHash"],
                "applicationVersionId": run["applicationVersionId"], "sessionId": run["sessionId"],
                "goal": "正式路径验证", "templateKey": "single", "input": {"text": "测试"}, "members": [{
                "key": "main", "name": "助手", "systemPrompt": "只读工具", "skillVersionIds": [],
                "mcpConnectionIds": [], "tools": [{"id": "application_context"}], "model": {
                "bindingId": run["runId"], "adapter": "openai_chat", "model": "test-model",
                "requestUrl": f"http://127.0.0.1:{self.server.server_port}/exact", "parameters": {"temperature": 0},
                "timeoutMs": 1000, "credentialId": run["runId"], "deploymentId": run["runId"],
                "deploymentVersion": 1, "credentialHash": "a" * 64, "parameterDefinitionVersion": 1,
                "mock": True, "apiKey": "secret-test-key"}}]}
            if state.get("resources"):
                snapshot["members"][0].update({"skillVersionIds": [resource_id], "mcpConnectionIds": [resource_id],
                    "memoryResourceIds": [resource_id], "memoryWrite": "append_reply", "tools": []})
            if state.get("template"):
                snapshot["templateKey"] = state["template"]
                original = snapshot["members"][0]
                snapshot["members"] = []
                for index in range(3):
                    member = copy.deepcopy(original)
                    member.update(key=f"member_{index}", name=f"member_{index}", tools=[])
                    member["model"]["model"] = f"model-{index}"
                    snapshot["members"].append(member)
                if state["template"] == "supervisor":
                    snapshot["members"][0]["allowTargets"] = ["member_1", "member_2"]
            if state.get("executionPolicy"):
                snapshot["members"][0]["executionPolicy"] = state["executionPolicy"]
                snapshot["members"][0]["model"]["timeoutMs"] = 3000
            if state.get("invalidTarget"):
                snapshot["members"][0]["allowTargets"] = ["outside-member"]
            self.send(snapshot)

        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["content-length"])))
            if self.path.endswith("/register"):
                accepted = not state["registered"]
                state["registered"] = True
                self.send({"accepted": accepted, "status": "running"})
            elif self.path.endswith("/events"):
                state["events"].extend(body["events"])
                self.send({"ackSequence": str(len(state["events"]))})
            elif self.path.endswith("/heartbeat"):
                self.send({"cancelRequested": state.get("cancel", False)})
            elif self.path.endswith("/finish"):
                state["finishes"].append(body)
                self.send({})
            elif self.path.endswith("/checkpoints"):
                state["checkpoint"] = body
                state["checkpoints"][body["memberKey"]] = body
                self.send({"checkpointId": resource_id})
            elif self.path.endswith("/tools/application_context/invoke"):
                state["toolCalls"].append(body)
                self.send({"text": "本次冻结目标-927"})
            elif self.path.endswith("/agent-memory:query"):
                text = "真实持久记忆927"
                self.send({"items": [{"memoryItemId": resource_id, "memoryVersionId": resource_id,
                    "revision": 1, "text": text, "contentHash": hashlib.sha256(text.encode()).hexdigest(), "selected": True}]})
            elif self.path.endswith("/agent-memory:cas"):
                state["memoryWrite"] = body
                self.send({"revision": 2})
            elif self.path.endswith("/list"):
                self.send({"tools": [{"name": "remote_read", "description": "远程只读", "inputSchema": {
                    "type": "object", "properties": {}}, "annotations": {"readOnlyHint": True}}]})
            elif self.path.endswith("/call"):
                state["mcpCall"] = body
                self.send({"content": [{"type": "text", "text": "MCP实际返回927"}]})
            elif self.path == "/exact":
                state["calls"].append(body)
                if state.get("block_model"):
                    time.sleep(state.get("block_seconds", .5))
                delta = {"content": "真实框架完成" + (":" + body["model"] if state.get("template") else "")}
                reason = "stop"
                if state.get("fail_child") and body["model"] == "model-1":
                    self.send({"error": {"message": "controlled failure"}}, 503)
                    return
                if (state.get("template") == "supervisor" and body["model"] == "model-0"
                        and len([c for c in state["calls"] if c["model"] == "model-0"]) == 1
                        and not state.get("no_delegation")):
                    delta = {"tool_calls": [{"index": 0, "id": "delegate-1", "type": "function", "function": {
                        "name": "delegate_to_member", "arguments": json.dumps({
                            "target": "member_1", "task": "主管指定任务927"})}}]}
                    reason = "tool_calls"
                elif len(state["calls"]) == 1 and body.get("tools") and not state.get("template"):
                    name = (next(t["function"]["name"] for t in body["tools"] if t["function"]["name"].startswith("mcp_"))
                            if state.get("resources") else "application_context")
                    delta = {"tool_calls": [{"index": 0, "id": "tool-1", "type": "function", "function": {
                        "name": name, "arguments": "{}"}}]}
                    reason = "tool_calls"
                base = {"id": "completion-1", "object": "chat.completion.chunk", "created": 1, "model": "test-model"}
                chunks = [{**base, "choices": [{"index": 0, "delta": delta, "finish_reason": None}]},
                    {**base, "choices": [{"index": 0, "delta": {}, "finish_reason": reason}],
                    "usage": {"prompt_tokens": 9, "completion_tokens": 4, "total_tokens": 13}}]
                data = ("".join("data: " + json.dumps(c) + "\n\n" for c in chunks) + "data: [DONE]\n\n").encode()
                try:
                    self.bytes(data, "text/event-stream")
                except (BrokenPipeError, ConnectionResetError):
                    pass
            else:
                self.send({}, 404)

    http = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=http.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{http.server_port}"
    monkeypatch.setenv("AGENT_CONTROL_PLANE_URL", url)
    monkeypatch.setenv("AGENT_MODEL_TEST_ORIGINS", url)
    monkeypatch.setenv("AGENT_RUNTIME_AUTH_KEY", "test-internal-token")
    monkeypatch.setenv("AGENT_RUNTIME_IMAGE_DIGEST", run["expectedRuntimeImageDigest"])
    yield state
    http.shutdown()
    http.server_close()
    thread.join()


def test_production_entry_executes_real_agentscope_tool_roundtrip_and_durable_admission(server):
    headers = {"Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "run-grant"}
    with TestClient(create_app()) as client:
        assert client.get("/health/ready").status_code == 204
        assert client.post("/internal/runtime/executions", json=FIXTURE["draftRun"]).status_code == 401
        assert client.post("/internal/runtime/executions", headers=headers, json=FIXTURE["draftRun"]).status_code == 202
        deadline = time.monotonic() + 10
        while not server["finishes"] and time.monotonic() < deadline:
            time.sleep(.03)
        assert server["finishes"] == [{"status": "succeeded", "result": {"text": "真实框架完成"}}]
        assert len(server["calls"]) == 2
        assert server["calls"][0]["temperature"] == 0
        assert "本次冻结目标-927" in json.dumps(server["calls"][1], ensure_ascii=False)
        assert len(server["toolCalls"]) == 1
        assert "secret-test-key" not in json.dumps(server["events"])
        assert any(e["eventType"] == "context.snapshot.created" for e in server["events"])
        usage = [e["payload"]["rawUsage"] for e in server["events"] if e["eventType"] == "model.usage.reported"]
        assert usage == [{"prompt_tokens": 9, "completion_tokens": 4, "total_tokens": 13}] * 2
    with TestClient(create_app()) as client:
        assert client.post("/internal/runtime/executions", headers=headers, json=FIXTURE["draftRun"]).status_code == 202
    assert len(server["calls"]) == 2


def test_unconfigured_runtime_is_not_ready_and_rejects_execution(monkeypatch):
    monkeypatch.setenv("AGENT_RUNTIME_AUTH_KEY", "test-internal-token")
    monkeypatch.delenv("AGENT_CONTROL_PLANE_URL", raising=False)
    with TestClient(create_app()) as client:
        assert client.get("/health/live").text == "ok"
        assert client.get("/health/ready").status_code == 503
        assert client.post("/internal/runtime/executions", json=FIXTURE["draftRun"], headers={
            "Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "grant",
        }).status_code == 503


def test_production_resources_use_framework_loader_toolkit_and_memory_middleware(server):
    server["resources"] = True
    with TestClient(create_app()) as client:
        response = client.post("/internal/runtime/executions", json=FIXTURE["draftRun"], headers={
            "Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "grant"})
        assert response.status_code == 202
        deadline = time.monotonic() + 10
        while not server["finishes"] and time.monotonic() < deadline:
            time.sleep(.03)
        assert server["finishes"][0]["status"] == "succeeded"
        assert "真实持久记忆927" in json.dumps(server["calls"][0], ensure_ascii=False)
        assert "approved_skill" in json.dumps(server["calls"][0], ensure_ascii=False)
        assert server["mcpCall"]["name"] == "remote_read"
        assert "MCP实际返回927" in json.dumps(server["calls"][1], ensure_ascii=False)
        assert server["memoryWrite"]["expectedRevision"] == 1
        assert server["memoryWrite"]["text"] == "真实持久记忆927\n\n真实框架完成"
        types = {event["eventType"] for event in server["events"]}
        assert {"skill.loaded", "memory.queried", "memory.injected", "memory.written"} <= types


def test_start_rejects_unknown_contract_fields(monkeypatch):
    monkeypatch.setenv("AGENT_RUNTIME_AUTH_KEY", "test-internal-token")
    with TestClient(create_app()) as client:
        response = client.post("/internal/runtime/executions", headers={
            "Authorization": "Bearer test-internal-token"},
            json={**FIXTURE["draftRun"], "providerApiKey": "must-not-enter-runtime"})
        assert response.status_code == 422
        assert "must-not-enter-runtime" not in response.text


@pytest.mark.parametrize("template,expected_calls", [("sequential", 3), ("parallel", 3)])
def test_multi_member_templates_pass_real_outputs_and_framework_state(template, expected_calls, server):
    server["template"] = template
    with TestClient(create_app()) as client:
        assert client.post("/internal/runtime/executions", json=FIXTURE["draftRun"], headers={
            "Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "grant"}).status_code == 202
        deadline = time.monotonic() + 10
        while not server["finishes"] and time.monotonic() < deadline:
            time.sleep(.03)
        assert server["finishes"][0]["status"] == "succeeded"
        assert len(server["calls"]) == expected_calls
        assert "真实框架完成:model-1" in json.dumps(server["calls"][-1], ensure_ascii=False)
        assert len(server["checkpoints"]) == 3
        assert any(event["payload"].get("parentMemberKeys") for event in server["events"])


def execute_and_wait(server):
    with TestClient(create_app()) as client:
        assert client.post("/internal/runtime/executions", json=FIXTURE["draftRun"], headers={
            "Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "grant"}).status_code == 202
        deadline = time.monotonic() + 10
        while not server["finishes"] and time.monotonic() < deadline:
            time.sleep(.03)
        assert server["finishes"], "Runtime 必须持久化终态，不能一直等待"


def test_supervisor_delegates_only_the_actual_selected_member_and_returns_real_result(server):
    server["template"] = "supervisor"
    execute_and_wait(server)
    assert server["finishes"][0]["status"] == "succeeded"
    assert [call["model"] for call in server["calls"]] == ["model-0", "model-1", "model-0"]
    assert "主管指定任务927" in json.dumps(server["calls"][1], ensure_ascii=False)
    assert "真实框架完成:model-1" in json.dumps(server["calls"][2], ensure_ascii=False)
    assert set(server["checkpoints"]) == {"member_0", "member_1"}
    requested = next(e for e in server["events"] if e["eventType"] == "agent.delegation.requested")
    completed = next(e for e in server["events"] if e["eventType"] == "agent.delegation.completed")
    assert requested["payload"]["operationId"] == completed["payload"]["operationId"]
    assert requested["payload"]["targetMemberKey"] == "member_1"
    assert any(e["payload"].get("parentMemberKeys") == ["member_0"] for e in server["events"])


def test_supervisor_without_tool_call_never_runs_children(server):
    server.update(template="supervisor", no_delegation=True)
    execute_and_wait(server)
    assert server["finishes"][0]["status"] == "succeeded"
    assert [call["model"] for call in server["calls"]] == ["model-0"]
    assert set(server["checkpoints"]) == {"member_0"}
    assert not any(e["eventType"] == "agent.delegation.requested" for e in server["events"])


def test_invalid_delegation_target_fails_before_any_model_request(server):
    server.update(template="supervisor", invalidTarget=True)
    execute_and_wait(server)
    assert server["finishes"][0]["status"] == "failed"
    assert server["calls"] == []


def test_failed_child_cannot_be_reported_as_successful_supervisor_run(server):
    server.update(template="supervisor", fail_child=True)
    execute_and_wait(server)
    assert server["finishes"][0]["status"] == "failed"
    assert server["finishes"][0]["errorCode"] == "DELEGATED_MEMBER_FAILED"
    assert len([c for c in server["calls"] if c["model"] == "model-1"]) == 1
    assert any(e["eventType"] == "agent.delegation.failed" for e in server["events"])


def test_member_total_timeout_is_failure_not_user_cancel_and_does_not_retry(server):
    server.update(block_model=True, block_seconds=1.5,
                  executionPolicy={"maxTurns": 2, "timeoutSeconds": 1})
    execute_and_wait(server)
    assert server["finishes"][0]["status"] == "failed"
    assert server["finishes"][0]["errorCode"] == "MEMBER_TIMEOUT"
    assert len(server["calls"]) == 1


def test_checkpoint_restores_framework_context_in_new_runtime_instance(server):
    headers = {"Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "grant"}
    for iteration in range(2):
        if iteration:
            server["run"]["runId"] = str(uuid4())
            server["registered"] = False
        with TestClient(create_app()) as client:
            assert client.post("/internal/runtime/executions", json=server["run"], headers=headers).status_code == 202
            deadline = time.monotonic() + 10
            while len(server["finishes"]) <= iteration and time.monotonic() < deadline:
                time.sleep(.03)
            assert server["finishes"][iteration]["status"] == "succeeded"
    assert len(server["calls"]) == 3
    assert "真实框架完成" in json.dumps(server["calls"][-1]["messages"], ensure_ascii=False)
    assert any(event["eventType"] == "context.checkpoint.restored" for event in server["events"])


def test_user_cancel_is_observed_via_fenced_heartbeat_without_resubmission(server, monkeypatch):
    monkeypatch.setenv("AGENT_HEARTBEAT_SECONDS", ".02")
    server["block_model"] = True
    with TestClient(create_app()) as client:
        assert client.post("/internal/runtime/executions", json=FIXTURE["draftRun"], headers={
            "Authorization": "Bearer test-internal-token", "X-Agent-Control-Token": "grant"}).status_code == 202
        deadline = time.monotonic() + 5
        while not server["calls"] and time.monotonic() < deadline:
            time.sleep(.01)
        server["cancel"] = True
        while not server["finishes"] and time.monotonic() < deadline:
            time.sleep(.01)
        assert server["finishes"][0]["status"] == "cancelled"
        assert len(server["calls"]) == 1
        assert not server["checkpoints"]
