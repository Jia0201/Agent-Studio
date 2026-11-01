"""No-network AgentScope test doubles used by the G0 verification suite."""

from __future__ import annotations

import asyncio
from collections.abc import AsyncGenerator
from typing import Any, Type

from pydantic import BaseModel

from agentscope.credential import CredentialBase
from agentscope.formatter import FormatterBase, OpenAIChatFormatter
from agentscope.message import Msg, TextBlock
from agentscope.model import ChatModelBase, ChatResponse, StructuredResponse
from agentscope.permission import PermissionBehavior, PermissionContext, PermissionDecision
from agentscope.tool import ToolBase, ToolChunk


class MockCredential(CredentialBase):
    @classmethod
    def get_chat_model_class(cls) -> Type[ChatModelBase]:
        return MockModel


class MockModel(ChatModelBase):
    """Deterministic ChatModelBase implementation with request capture."""

    class Parameters(BaseModel):
        pass

    def __init__(
        self,
        *,
        model: str = "mock-model",
        context_size: int = 1000,
        formatter: FormatterBase | None = None,
    ) -> None:
        super().__init__(
            credential=MockCredential(),
            model=model,
            stream=False,
            max_retries=0,
            parameters=self.Parameters(),
            context_size=context_size,
        )
        self.formatter = formatter or OpenAIChatFormatter()
        self.responses: list[ChatResponse | BaseException] = []
        self.structured_response: StructuredResponse | None = None
        self.calls: list[dict[str, Any]] = []

    async def _call_api(
        self,
        model_name: str,
        messages: list[Msg],
        **kwargs: Any,
    ) -> ChatResponse | AsyncGenerator[ChatResponse, None]:
        self.calls.append(
            {"model": model_name, "messages": messages, "kwargs": kwargs},
        )
        response = self.responses.pop(0)
        if isinstance(response, BaseException):
            raise response
        return response

    async def _call_api_with_structured_output(
        self,
        model_name: str,
        messages: list[Msg],
        structured_model: Type[BaseModel] | dict,
        **kwargs: Any,
    ) -> StructuredResponse:
        self.calls.append(
            {
                "model": model_name,
                "messages": messages,
                "structured_model": structured_model,
                "kwargs": kwargs,
            },
        )
        assert self.structured_response is not None
        return self.structured_response


class BlockingModel(MockModel):
    """Model with a visible cancellation point."""

    def __init__(self) -> None:
        super().__init__()
        self.started = asyncio.Event()

    async def _call_api(
        self,
        model_name: str,
        messages: list[Msg],
        **kwargs: Any,
    ) -> ChatResponse:
        self.calls.append(
            {"model": model_name, "messages": messages, "kwargs": kwargs},
        )
        self.started.set()
        await asyncio.Event().wait()
        raise AssertionError("unreachable")


class EchoTool(ToolBase):
    name: str = "echo_tool"
    description: str = "Return a deterministic echo for contract testing"
    input_schema: dict[str, Any] = {
        "type": "object",
        "properties": {"input": {"type": "string"}},
        "required": ["input"],
    }
    is_concurrency_safe: bool = False
    is_read_only: bool = True
    is_external_tool: bool = False
    is_mcp: bool = False

    async def check_permissions(
        self,
        tool_input: dict[str, Any],
        context: PermissionContext,
    ) -> PermissionDecision:
        return PermissionDecision(
            behavior=PermissionBehavior.ALLOW,
            decision_reason="G0 deterministic read-only tool",
            message="allowed",
        )

    async def __call__(self, input: str, **kwargs: Any) -> ToolChunk:
        return ToolChunk(content=[TextBlock(text=f"echo:{input}")])

