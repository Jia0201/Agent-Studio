"""真实 AgentScope/OpenAI SDK，HTTP 使用受控事件，不是 Live 厂商。"""
import json

import httpx
import pytest
from agentscope.message import UserMsg

from ai_studio_agent_runtime.factory import build_agent
from .support import EchoTool
from .test_anthropic_adapter import member


def stream(tool=False):
    events = []
    if tool:
        item = {"type": "function_call", "id": "fc_1", "call_id": "call_1",
                "name": "echo_tool", "arguments": ""}
        events += [{"type": "response.output_item.added", "output_index": 0, "item": item},
                   {"type": "response.function_call_arguments.delta", "item_id": "fc_1",
                    "output_index": 0, "delta": '{"input":"hello"}'}]
    else:
        events.append({"type": "response.output_text.delta", "item_id": "msg_1",
                       "output_index": 0, "content_index": 0, "delta": "final:echo:hello"})
    events.append({"type": "response.completed", "response": {
        "id": "resp_1", "status": "completed", "output": [],
        "usage": {"input_tokens": 12, "output_tokens": 8, "total_tokens": 20}}})
    return "".join(f"event: {v['type']}\ndata: {json.dumps(v)}\n\n" for v in events).encode()


@pytest.mark.asyncio
async def test_responses_real_tool_loop_exact_url_and_frozen_values(monkeypatch):
    requests, snapshots, usage = [], [], []

    async def handler(request):
        requests.append(request)
        return httpx.Response(200, headers={"content-type": "text/event-stream"},
                              stream=httpx.ByteStream(stream(len(requests) == 1)))

    async def capture(value):
        snapshots.append(value)

    async def usage_capture(value):
        usage.append(value)

    monkeypatch.setattr("ai_studio_agent_runtime.factory.PinnedTransport",
                        lambda **_: httpx.MockTransport(handler))
    m = member()
    m.model.adapter = "openai_responses"
    m.model.parameters = {"temperature": 0, "max_tokens": 128, "reasoning_effort": "low"}
    agent = await build_agent(m, "responses-controlled", capture, tools=[EchoTool()],
                              usage=usage_capture)
    try:
        result = await agent.reply(UserMsg(name="user", content="echo"))
        assert result.get_content_blocks("text")[0].text == "final:echo:hello"
        assert len(requests) == 2
        for request, snapshot in zip(requests, snapshots, strict=True):
            body = json.loads(request.content)
            assert body == snapshot["body"]
            assert str(request.url) == m.model.request_url
            assert "messages" not in body
            assert body["temperature"] == 0
            assert body["max_output_tokens"] == 128
            assert body["reasoning"] == {"effort": "low"}
            assert "max_tokens" not in body and "reasoning_effort" not in body
            assert body["store"] is False
            assert request.headers["authorization"].startswith("Bearer ")
        assert "function_call_output" in json.dumps(snapshots[1]["body"])
        assert "echo:hello" in json.dumps(snapshots[1]["body"])
        assert usage == [{"input_tokens": 12, "output_tokens": 8, "total_tokens": 20}] * 2
    finally:
        await agent.model.client.close()
