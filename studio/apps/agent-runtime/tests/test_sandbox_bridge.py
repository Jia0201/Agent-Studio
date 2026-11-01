"""正式 AgentScope Toolkit → HTTP 沙箱工具 → 下一轮模型；不执行宿主脚本。"""

import copy
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace
from uuid import uuid4, uuid5

import httpx
import pytest
from agentscope.agent import Agent, InjectionConfig
from agentscope.message import TextBlock, ToolCallBlock, UserMsg
from agentscope.model import ChatResponse
from agentscope.tool import Toolkit
from pydantic import ValidationError

from ai_studio_agent_runtime.execution_contracts import FrozenMember
from ai_studio_agent_runtime.execution_client import ControlPlaneUnavailable
from ai_studio_agent_runtime.sandbox import SandboxSkillPayload, SandboxSkillTool
from ai_studio_agent_runtime.tool_identity import ToolIdentityMiddleware
from .support import MockModel

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = json.loads((ROOT / "packages/contracts/agent/fixtures/agent-execution.json").read_text())


def payload():
    manifest = {"name": "approved_python", "description": "受控包", "instructions": "使用 input.count",
        "executionMode": "sandbox", "scriptsDeclared": True, "policyVersionId": str(uuid4()),
        "packageHash": "a" * 64, "entrypoint": "scripts/main.py"}
    digest = hashlib.sha256(json.dumps(manifest, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    return {"resourceVersionId": str(uuid4()), "contentHash": digest, **manifest}


def test_instruction_and_policy_are_covered_by_immutable_content_hash():
    data = payload()
    SandboxSkillPayload.model_validate(data)
    for change in ({"instructions": "替换指令"}, {"policyVersionId": str(uuid4())}, {"packageHash": "b" * 64}):
        with pytest.raises(ValidationError):
            SandboxSkillPayload.model_validate({**data, **change})


async def test_real_toolkit_roundtrip_keeps_input_zero_and_stable_operation_identity():
    skill = SandboxSkillPayload.model_validate(payload())
    data = copy.deepcopy(FIXTURE["authorizedSnapshot"]["members"][0])
    data["skillVersionIds"] = [str(skill.resource_version_id)]
    member = FrozenMember.model_validate(data)
    calls = []
    run_id = uuid4()

    async def handler(request):
        calls.append((request.url.path, json.loads(request.content)))
        return httpx.Response(200, json={"executionId": str(uuid4()), "status": "succeeded",
            "result": {"stdout": "沙箱受控结果", "exitCode": 0}, "artifacts": []})

    async with httpx.AsyncClient(base_url="http://controlled.local", transport=httpx.MockTransport(handler)) as http:
        control = SimpleNamespace(client=http, request=SimpleNamespace(run_id=run_id))
        tool = SandboxSkillTool(member, control, skill)
        model = MockModel()
        model.responses = [
            ChatResponse(content=[ToolCallBlock(id="skill-call-927", name=tool.name, input='{"input":{"count":0}}')], is_last=True),
            ChatResponse(content=[TextBlock(text="已依据沙箱结果完成")], is_last=True),
        ]
        agent = Agent(name="agent", system_prompt="调用受控脚本", model=model, toolkit=Toolkit(tools=[tool]),
            middlewares=[ToolIdentityMiddleware()], injection_config=InjectionConfig(inject_runtime_state=False))
        answer = await agent.reply(UserMsg(name="user", content="测试脚本"))
        assert len(model.calls) == 2
        assert answer.get_content_blocks("text")[0].text == "已依据沙箱结果完成"
        assert calls == [(f"/internal/agent-runs/{run_id}/skills/{skill.resource_version_id}/invoke",
            {"memberKey": member.key, "operationId": str(uuid5(run_id, "skill-call-927")), "input": {"count": 0}})]
        assert "沙箱受控结果" in agent.state.context[-1].get_content_blocks("tool_result")[0].output[0].text


async def test_unbound_skill_is_denied_before_http():
    skill = SandboxSkillPayload.model_validate(payload())
    member = FrozenMember.model_validate(FIXTURE["authorizedSnapshot"]["members"][0])
    tool = SandboxSkillTool(member, None, skill)
    assert (await tool.check_permissions({}, None)).behavior.value == "deny"
    with pytest.raises(ControlPlaneUnavailable, match="NOT_BOUND"):
        await tool(input={})
