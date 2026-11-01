"""真实 AgentScope/Anthropic SDK + 受控 HTTP 边界，不代表 Live 厂商验证。"""
import copy
import json
from pathlib import Path

import httpx
import pytest
from agentscope.message import UserMsg

from ai_studio_agent_runtime.execution_contracts import FrozenMember
from ai_studio_agent_runtime.factory import build_agent, UnsupportedConfiguration
from .support import EchoTool

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = json.loads((ROOT / "packages/contracts/agent/fixtures/agent-execution.json").read_text())


def member(prompt="仅使用当前成员的提示词"):
    data = copy.deepcopy(FIXTURE["authorizedSnapshot"]["members"][0])
    data["systemPrompt"] = prompt
    data["model"].update(adapter="anthropic_chat", requestUrl="https://example.com/custom/messages-entry",
                         parameters={"temperature": 0, "max_tokens": 128})
    return FrozenMember.model_validate(data)


def events(tool=False):
    block = {"type": "tool_use", "id": "tool-1", "name": "echo_tool", "input": {}} if tool else {"type": "text", "text": ""}
    delta = {"type": "input_json_delta", "partial_json": '{"input":"hello"}'} if tool else {"type": "text_delta", "text": "final:echo:hello"}
    values = [
        {"type": "message_start", "message": {"id": "msg-1", "type": "message", "role": "assistant", "model": "fixture-model", "content": [], "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": 11, "output_tokens": 0}}},
        {"type": "content_block_start", "index": 0, "content_block": block},
        {"type": "content_block_delta", "index": 0, "delta": delta},
        {"type": "content_block_stop", "index": 0},
        {"type": "message_delta", "delta": {"stop_reason": "tool_use" if tool else "end_turn", "stop_sequence": None}, "usage": {"output_tokens": 7}},
        {"type": "message_stop"},
    ]
    return "".join(f"event: {v['type']}\ndata: {json.dumps(v)}\n\n" for v in values).encode()


@pytest.mark.asyncio
async def test_real_sdk_stream_tool_round_trip_and_frozen_request(monkeypatch):
    requests, captured, usage = [], [], []

    async def handler(request):
        requests.append(request)
        return httpx.Response(200, headers={"content-type": "text/event-stream"}, content=events(len(requests) == 1))

    async def capture(value):
        captured.append(value)

    async def capture_usage(value):
        usage.append(value)

    monkeypatch.setattr("ai_studio_agent_runtime.factory.PinnedTransport", lambda **_: httpx.MockTransport(handler))
    agent = await build_agent(member(), "anthropic-local", capture, tools=[EchoTool()], usage=capture_usage)
    try:
        answer = await agent.reply(UserMsg(name="user", content="执行 echo"))
        assert answer.get_content_blocks("text")[0].text == "final:echo:hello"
        assert len(requests) == 2
        for request, snapshot in zip(requests, captured, strict=True):
            assert str(request.url) == "https://example.com/custom/messages-entry"
            assert request.headers["x-api-key"] == "fixture-only-not-a-provider-key"
            assert request.headers["anthropic-version"] == "2023-06-01"
            assert "authorization" not in request.headers
            body = json.loads(request.content)
            assert body == snapshot["body"]
            assert body["temperature"] == 0
            assert body["max_tokens"] == 128
            assert "仅使用当前成员的提示词" in str(body["system"])
            assert not any(m["role"] == "system" for m in body["messages"])
        assert "tool_result" in json.dumps(captured[1]["body"])
        assert "echo:hello" in json.dumps(captured[1]["body"])
        assert usage == [{"input_tokens": 11, "output_tokens": 0}, {"output_tokens": 7}] * 2
        assert "fixture-only-not-a-provider-key" not in json.dumps(captured)
    finally:
        await agent.model.client.close()


@pytest.mark.asyncio
async def test_no_system_prompt_is_omitted_and_redirect_not_followed(monkeypatch):
    requests, captures = [], []

    async def handler(request):
        requests.append(request)
        return httpx.Response(302, headers={"location": "https://other.example.com/steal"})

    async def capture(value):
        captures.append(value)

    monkeypatch.setattr("ai_studio_agent_runtime.factory.PinnedTransport", lambda **_: httpx.MockTransport(handler))
    agent = await build_agent(member(""), "no-system", capture)
    try:
        with pytest.raises(Exception):
            await agent.reply(UserMsg(name="user", content="test"))
        assert len(requests) == 1
        assert "system" not in captures[0]["body"]
    finally:
        await agent.model.client.close()


@pytest.mark.asyncio
async def test_required_output_limit_is_not_invented():
    data = member().model_dump(by_alias=True, exclude_none=True)
    data["model"]["apiKey"] = "fixture-only-not-a-provider-key"
    data["model"]["parameters"] = {}

    async def capture(_):
        raise AssertionError("must fail before HTTP")

    with pytest.raises(UnsupportedConfiguration, match="MAX_TOKENS_REQUIRED"):
        await build_agent(FrozenMember.model_validate(data), "required-limit", capture)
