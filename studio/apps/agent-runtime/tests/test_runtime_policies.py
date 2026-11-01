"""配置确实进入 AgentScope；这是受控框架测试，不是 Live/部署证据。"""

import copy
import json
from pathlib import Path
from uuid import uuid4

import httpx
import pytest
from agentscope.agent import Agent, ContextConfig, InjectionConfig
from agentscope.message import AssistantMsg, UserMsg
from agentscope.model import ChatUsage, StructuredResponse
from agentscope.state import AgentState
from agentscope.tool import Toolkit
from pydantic import ValidationError

from ai_studio_agent_runtime.context_observation import ContextObservationMiddleware
from ai_studio_agent_runtime.delegation import DelegateToMember
from ai_studio_agent_runtime.execution_contracts import AuthorizedSnapshot, FrozenMember
from ai_studio_agent_runtime.factory import build_agent, UsageCaptureStream, UnsupportedConfiguration
from .support import MockModel

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = json.loads((ROOT / "packages/contracts/agent/fixtures/agent-execution.json").read_text())


async def no_capture(_body):
    pass


async def test_frozen_limits_and_context_policy_construct_real_framework_configuration():
    member_data = copy.deepcopy(FIXTURE["authorizedSnapshot"]["members"][0])
    member_data.update(executionPolicy={"maxTurns": 7, "timeoutSeconds": 65},
                       contextPolicy={"triggerRatio": .6, "reserveRatio": .15, "toolResultLimit": 321})
    member = FrozenMember.model_validate(member_data)
    agent = await build_agent(member, "policy-test", no_capture)
    try:
        assert agent.react_config.max_iters == 7
        assert agent.react_config.interruption_raise_cancelled_error is True
        assert agent.context_config.trigger_ratio == .6
        assert agent.context_config.reserve_ratio == .15
        assert agent.context_config.tool_result_limit == 321
        assert agent.context_config.compression_fallback_to_truncation is False
    finally:
        await agent.model.client.close()


@pytest.mark.parametrize("policy", [
    {"triggerRatio": .95, "reserveRatio": .1, "toolResultLimit": 10},
    {"triggerRatio": .7, "reserveRatio": .8, "toolResultLimit": 10},
    {"triggerRatio": .7, "reserveRatio": .1, "toolResultLimit": 0},
])
def test_policy_rejects_values_the_pinned_framework_cannot_support(policy):
    member = copy.deepcopy(FIXTURE["authorizedSnapshot"]["members"][0])
    member["contextPolicy"] = policy
    with pytest.raises(ValidationError):
        FrozenMember.model_validate(member)


def test_nested_delegation_and_self_targets_are_rejected_in_frozen_snapshot():
    snapshot = copy.deepcopy(FIXTURE["authorizedSnapshot"])
    snapshot["templateKey"] = "supervisor"
    child = copy.deepcopy(snapshot["members"][0])
    child.update(key="child", allowTargets=["main"])
    snapshot["members"].append(child)
    with pytest.raises(ValidationError):
        AuthorizedSnapshot.model_validate(snapshot)
    snapshot["members"][1]["allowTargets"] = ["child"]
    with pytest.raises(ValidationError):
        AuthorizedSnapshot.model_validate(snapshot)


async def test_delegation_rechecks_authorization_at_execution_boundary():
    member = FrozenMember.model_validate({**FIXTURE["authorizedSnapshot"]["members"][0], "allowTargets": ["worker"]})
    calls = []

    async def invoke(*args):
        calls.append(args)
        return "unused"

    tool = DelegateToMember(member, uuid4(), invoke)
    decision = await tool.check_permissions({"target": "stranger", "task": "task"}, None)
    assert decision.behavior.value == "deny"
    with pytest.raises(UnsupportedConfiguration, match="DELEGATION_NOT_ALLOWED"):
        await tool(target="stranger", task="task")
    assert calls == []


async def test_compression_observation_is_from_real_framework_state_change():
    model = MockModel(context_size=100)
    model.structured_response = StructuredResponse(content={
        "task_overview": "overview", "current_state": "state", "important_discoveries": "facts",
        "next_steps": "next", "context_to_preserve": "keep",
    }, usage=ChatUsage(input_tokens=123, output_tokens=45, time=.1))
    events = []

    async def emit(*args):
        events.append(args)

    agent = Agent(name="compressor", system_prompt="0" * 80, model=model, toolkit=Toolkit(),
        context_config=ContextConfig(trigger_ratio=.7, reserve_ratio=.4),
        middlewares=[ContextObservationMiddleware("compressor", emit)],
        state=AgentState(session_id="context-policy", context=[
            UserMsg(name="user", content="1" * 120), AssistantMsg(name="compressor", content="2" * 40),
            UserMsg(name="user", content="3" * 40)]),
        injection_config=InjectionConfig(inject_runtime_state=False))
    await agent.compress_context()
    assert len(model.calls) == 1
    assert events[0][0] == "context.compression.completed"
    assert events[0][1]["before"]["contextHash"] != events[0][1]["after"]["contextHash"]
    assert agent.state.context[-1].usage.input_tokens == 123


async def test_nonstream_compression_response_preserves_exact_provider_usage():
    observed = []

    async def capture(value):
        observed.append(value)

    raw = b'{"usage":{"prompt_tokens":19,"completion_tokens":0,"cached_tokens":null}}'
    stream = UsageCaptureStream(httpx.ByteStream(raw), capture, is_json=True)
    result = b"".join([chunk async for chunk in stream])
    assert result == raw
    assert observed == [{"prompt_tokens": 19, "completion_tokens": 0, "cached_tokens": None}]
