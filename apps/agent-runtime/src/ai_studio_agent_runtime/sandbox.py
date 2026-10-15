"""AgentScope 正式工具调用到平台账本；绝不在 Runtime 进程执行包脚本。"""

import hashlib
import json
from typing import Literal
from uuid import UUID

from agentscope.message import TextBlock
from agentscope.permission import PermissionBehavior, PermissionDecision
from agentscope.tool import ToolBase, ToolChunk
from pydantic import BaseModel, ConfigDict, Field, model_validator

from .execution_client import ControlPlaneUnavailable
from .tool_identity import operation_id


class SandboxSkillPayload(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)
    resource_version_id: UUID = Field(alias="resourceVersionId")
    content_hash: str = Field(alias="contentHash", pattern=r"^[a-f0-9]{64}$")
    package_hash: str = Field(alias="packageHash", pattern=r"^[a-f0-9]{64}$")
    name: str = Field(pattern=r"^[a-zA-Z][a-zA-Z0-9_-]{0,79}$")
    description: str = Field(max_length=500)
    instructions: str = Field(min_length=1, max_length=50000)
    execution_mode: Literal["sandbox"] = Field(alias="executionMode")
    scripts_declared: Literal[True] = Field(alias="scriptsDeclared")
    policy_version_id: UUID = Field(alias="policyVersionId")
    entrypoint: str = Field(min_length=1, max_length=240)

    @model_validator(mode="after")
    def same_hash(self):
        manifest = self.model_dump(mode="json", by_alias=True, exclude={"resource_version_id", "content_hash"})
        digest = hashlib.sha256(json.dumps(manifest, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        if self.content_hash != digest:
            raise ValueError("Skill 指令、包内容和策略绑定摘要不符")
        return self


class SandboxSkillTool(ToolBase):
    is_concurrency_safe = False
    is_read_only = False
    is_external_tool = False

    def __init__(self, member, client, skill):
        self.member, self.control, self.skill = member, client, skill
        self.name = f"skill_{str(skill.resource_version_id).replace('-', '')[:16]}"
        self.description = (skill.description + "\n" + skill.instructions)[:50000]
        self.input_schema = {"type": "object", "properties": {
            "input": {"type": "object", "description": "传给固定 Python 脚本 STUDIO_INPUT 的 JSON 对象"}},
            "required": ["input"], "additionalProperties": False}

    async def check_permissions(self, tool_input, context):
        bound = self.skill.resource_version_id in self.member.skill_version_ids
        return PermissionDecision(behavior=PermissionBehavior.ALLOW if bound else PermissionBehavior.DENY,
            message="由平台再次校验冻结脚本、租户、运行租约和审批策略")

    async def __call__(self, input):
        if self.skill.resource_version_id not in self.member.skill_version_ids:
            raise ControlPlaneUnavailable("SKILL_NOT_BOUND_TO_MEMBER")
        request = self.control.request
        response = await self.control.client.post(
            f"/internal/agent-runs/{request.run_id}/skills/{self.skill.resource_version_id}/invoke",
            json={"memberKey": self.member.key, "operationId": operation_id(request.run_id), "input": input},
            timeout=370,
        )
        if not response.is_success:
            raise ControlPlaneUnavailable(f"SKILL_SANDBOX_HTTP_{response.status_code}")
        result = response.json()
        if result.get("status") != "succeeded":
            # 让 Agent 看见失败事实；禁止自动重试同一未知有副作用操作。
            return ToolChunk(content=[TextBlock(text=json.dumps({"executionId": result.get("executionId"),
                "status": result.get("status"), "errorCode": result.get("errorCode"),
                "result": result.get("result"), "retryAllowed": False}, ensure_ascii=False))])
        return ToolChunk(content=[TextBlock(text=json.dumps({"executionId": result["executionId"],
            "result": result["result"], "artifacts": result["artifacts"]}, ensure_ascii=False))])
