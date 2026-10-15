"""真实 AgentScope 两轮工具调用；受控 HTTP，不是 Live 厂商证明。"""
import json

import httpx
import pytest
from agentscope.message import UserMsg

from ai_studio_agent_runtime.factory import build_agent
from .support import EchoTool
from .test_anthropic_adapter import member


@pytest.mark.asyncio
@pytest.mark.parametrize("dialect", ["deepseek", "qwen", "mimo", "kimi"])
async def test_thinking_survives_tool_round_trip(monkeypatch, dialect):
    requests, snapshots = [], []

    async def handler(request):
        requests.append(json.loads(request.content))
        first = len(requests) == 1
        deltas = ([{"reasoning_content": "需要先调用授权工具"},
                   {"tool_calls": [{"index": 0, "id": "call_1", "type": "function",
                                    "function": {"name": "echo_tool", "arguments": '{"input":"hello"}'}}]}]
                  if first else [{"content": "final:echo:hello"}])
        frames = [json.dumps({"id": "chat-test", "object": "chat.completion.chunk", "created": 1,
                              "model": "test", "choices": [{"index": 0, "delta": delta}]})
                  for delta in deltas]
        stream = ("".join(f"data: {frame}\n\n" for frame in frames) + "data: [DONE]\n\n").encode()
        return httpx.Response(200, headers={"content-type": "text/event-stream"},
                              stream=httpx.ByteStream(stream))

    async def capture(value):
        snapshots.append(value)

    monkeypatch.setattr("ai_studio_agent_runtime.factory.PinnedTransport",
                        lambda **_: httpx.MockTransport(handler))
    m = member()
    m.model.adapter = "openai_chat"
    m.model.parameter_dialect = dialect
    m.model.parameters = {"max_tokens": 128}
    agent = await build_agent(m, f"thinking-{dialect}", capture, tools=[EchoTool()])
    try:
        result = await agent.reply(UserMsg(name="user", content="echo"))
        assert result.get_content_blocks("text")[0].text == "final:echo:hello"
        assert len(requests) == 2
        assistant = next(message for message in requests[1]["messages"] if message.get("tool_calls"))
        assert assistant["reasoning_content"] == "需要先调用授权工具"
        assert any(message.get("role") == "tool" and "echo:hello" in message["content"]
                   for message in requests[1]["messages"])
        assert snapshots[1]["body"] == requests[1]
    finally:
        await agent.model.client.close()
