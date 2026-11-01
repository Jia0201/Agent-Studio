"""受冻结授权约束的 AgentScope 工具，不实现另一套推理循环。"""

from collections.abc import Awaitable, Callable

from agentscope.message import TextBlock
from agentscope.permission import PermissionBehavior, PermissionDecision
from agentscope.tool import ToolBase, ToolChunk

from .factory import UnsupportedConfiguration
from .tool_identity import operation_id


class DelegateToMember(ToolBase):
    name = "delegate_to_member"
    description = "将明确任务交给已授权的子成员，并取得其实际执行结果；只能选择列出的目标。"
    is_concurrency_safe = False
    is_read_only = False
    is_external_tool = False
    is_mcp = False

    def __init__(self, member, run_id, invoke: Callable[[str, str, str], Awaitable[str]]):
        self.allowed = frozenset(member.allow_targets)
        self.run_id, self.invoke = run_id, invoke
        self.input_schema = {
            "type": "object", "additionalProperties": False,
            "properties": {
                "target": {"type": "string", "enum": list(member.allow_targets)},
                "task": {"type": "string", "minLength": 1, "maxLength": 50000},
            },
            "required": ["target", "task"],
        }

    async def check_permissions(self, tool_input, context):
        permitted = (set(tool_input) == {"target", "task"}
                     and isinstance(tool_input.get("target"), str)
                     and tool_input["target"] in self.allowed
                     and isinstance(tool_input.get("task"), str)
                     and 0 < len(tool_input["task"].strip()) <= 50000)
        return PermissionDecision(
            behavior=PermissionBehavior.ALLOW if permitted else PermissionBehavior.DENY,
            message="冻结版本已授权的成员委派" if permitted else "成员委派未授权或任务不合法",
        )

    async def __call__(self, target: str, task: str, **kwargs):
        # 工具参数也必须独立校验，不能仅依赖模型遵循 JSON Schema。
        if (target not in self.allowed or kwargs or not isinstance(task, str)
                or not 0 < len(task.strip()) <= 50000):
            raise UnsupportedConfiguration("DELEGATION_NOT_ALLOWED")
        result = await self.invoke(target, task, operation_id(self.run_id))
        return ToolChunk(content=[TextBlock(text=result)])
