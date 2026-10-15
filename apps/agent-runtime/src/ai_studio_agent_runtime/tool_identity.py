"""Associate actual framework tool calls with stable platform operation IDs."""

from contextvars import ContextVar
from uuid import uuid5

from agentscope.middleware import MiddlewareBase


current_tool_call: ContextVar[str | None] = ContextVar("current_agent_tool_call", default=None)
current_tool_scope: ContextVar[str | None] = ContextVar("current_agent_tool_scope", default=None)


def operation_id(run_id):
    identity = current_tool_call.get()
    if not identity:
        raise RuntimeError("TOOL_CALL_IDENTITY_MISSING")
    scope = current_tool_scope.get()
    return str(uuid5(run_id, f"{scope}:{identity}" if scope else identity))


class ToolIdentityMiddleware(MiddlewareBase):
    def __init__(self, scope=None):
        self.scope = scope

    async def on_acting(self, agent, input_kwargs, next_handler):
        token = current_tool_call.set(input_kwargs["tool_call"].id)
        scope_token = current_tool_scope.set(self.scope() if self.scope else None)
        try:
            async for item in next_handler():
                yield item
        finally:
            current_tool_call.reset(token)
            current_tool_scope.reset(scope_token)
