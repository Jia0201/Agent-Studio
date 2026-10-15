"""Frozen platform definitions -> real AgentScope objects, not a second ReAct loop."""

import asyncio
import ipaddress
import json
import os
import socket
from collections.abc import Awaitable, Callable

import httpx
import httpx2
from agentscope.agent import Agent, ContextConfig, InjectionConfig, ReActConfig
from agentscope.credential import AnthropicCredential, OpenAICredential
from agentscope.model import AnthropicChatModel, OpenAIChatModel, OpenAIResponseModel
from agentscope.formatter import DashScopeChatFormatter
from agentscope.state import AgentState
from agentscope.tool import Toolkit

from .execution_contracts import FrozenMember
from .context_observation import model_call_purpose


class UnsupportedConfiguration(RuntimeError):
    pass


class PinnedTransport(httpx.AsyncHTTPTransport):
    """Re-resolve and pin public destinations without forwarding redirects."""

    async def handle_async_request(self, request: httpx.Request) -> httpx.Response:
        url = request.url
        origin = f"{url.scheme}://{url.host}:{url.port or (443 if url.scheme == 'https' else 80)}"
        allowed = set(filter(None, os.getenv("AGENT_MODEL_TEST_ORIGINS", "").split(",")))
        if origin in allowed:
            return await super().handle_async_request(request)
        if url.scheme != "https":
            raise UnsupportedConfiguration("MODEL_REQUIRES_HTTPS")
        addresses = await asyncio.get_running_loop().getaddrinfo(
            url.host, url.port or 443, type=socket.SOCK_STREAM,
        )
        ips = [item[4][0] for item in addresses]
        if not ips or any(not ipaddress.ip_address(ip).is_global for ip in ips):
            raise UnsupportedConfiguration("MODEL_ADDRESS_NOT_PUBLIC")
        request.headers["host"] = url.netloc.decode()
        request.extensions["sni_hostname"] = url.host
        request.url = url.copy_with(host=ips[0])
        return await super().handle_async_request(request)


class AnthropicTransport(httpx2.AsyncBaseTransport):
    """Locked Anthropic SDK uses httpx2; reuse the same pinned network boundary."""

    def __init__(self):
        self.transport = PinnedTransport(retries=0)

    async def handle_async_request(self, request):
        outgoing = httpx.Request(request.method, str(request.url), headers=request.headers.raw,
                                 content=await request.aread(), extensions=dict(request.extensions))
        response = await self.transport.handle_async_request(outgoing)

        class Stream(httpx2.AsyncByteStream):
            async def __aiter__(self):
                async for chunk in response.stream:
                    yield chunk

            async def aclose(self):
                await response.aclose()

        return httpx2.Response(response.status_code, headers=response.headers.raw,
                               stream=Stream(), extensions=response.extensions)

    async def aclose(self):
        await self.transport.aclose()


class UsageCaptureStream(httpx.AsyncByteStream):
    """Pass provider bytes unchanged while archiving only actually returned usage."""

    def __init__(self, stream, callback, is_json=False):
        self.stream, self.callback, self.is_json = stream, callback, is_json

    async def __aiter__(self):
        pending = b""
        async for chunk in self.stream:
            pending += chunk
            if self.is_json:
                if len(pending) > 2 * 1024 * 1024:
                    raise UnsupportedConfiguration("MODEL_JSON_RESPONSE_TOO_LARGE")
                yield chunk
                continue
            while b"\n" in pending:
                line, pending = pending.split(b"\n", 1)
                if line.startswith(b"data:"):
                    try:
                        item = json.loads(line[5:].strip())
                    except (ValueError, UnicodeError):
                        continue
                    if isinstance(item, dict) and isinstance(item.get("usage"), dict):
                        await self.callback(item["usage"])
                    elif isinstance(item, dict) and item.get("type") == "message_start":
                        message = item.get("message", {})
                        if isinstance(message, dict) and isinstance(message.get("usage"), dict):
                            await self.callback(message["usage"])
                    elif isinstance(item, dict) and isinstance(item.get("response"), dict):
                        raw_usage = item["response"].get("usage")
                        if isinstance(raw_usage, dict):
                            await self.callback(raw_usage)
            # Incomplete oversized event cannot be used as a fabricated usage record.
            if len(pending) > 1024 * 1024:
                raise UnsupportedConfiguration("MODEL_STREAM_EVENT_TOO_LARGE")
            yield chunk
        if self.is_json:
            try:
                data = json.loads(pending)
            except (ValueError, UnicodeError):
                return
            if isinstance(data, dict) and isinstance(data.get("usage"), dict):
                await self.callback(data["usage"])

    async def aclose(self):
        await self.stream.aclose()


class AnthropicUsageCaptureStream(UsageCaptureStream, httpx2.AsyncByteStream):
    pass


def model_spec(
    member: FrozenMember, session_id: str,
    capture: Callable[[dict], Awaitable[None]],
    tools: list | None = None,
    skill_loaders: list | None = None,
    middlewares: list | None = None,
    usage: Callable[[dict], Awaitable[None]] | None = None,
):
    if member.skill_version_ids and skill_loaders is None:
        raise UnsupportedConfiguration("RESOURCE_BINDING_NOT_IMPLEMENTED")
    if member.tools and tools is None:
        raise UnsupportedConfiguration("TOOL_BINDING_NOT_IMPLEMENTED")
    model = member.model
    anthropic = model.adapter == "anthropic_chat"
    responses = model.adapter == "openai_responses"
    http = httpx2 if anthropic else httpx
    url = http.URL(model.request_url)
    if url.username or url.password or url.query or url.fragment:
        raise UnsupportedConfiguration("MODEL_URL_CONTAINS_UNSAFE_COMPONENT")
    allowed = {"temperature", "top_p", "top_k", "max_tokens", "max_completion_tokens",
               "reasoning_effort", "thinking", "enable_thinking", "parallel_tool_calls"}
    if set(model.parameters) - allowed:
        raise UnsupportedConfiguration("MODEL_PARAMETER_NOT_SUPPORTED")
    if responses and set(model.parameters) - {"temperature", "top_p", "max_tokens",
                                             "reasoning_effort", "parallel_tool_calls"}:
        raise UnsupportedConfiguration("RESPONSES_PARAMETER_NOT_SUPPORTED")
    if anthropic:
        if set(model.parameters) - {"temperature", "top_p", "top_k", "max_tokens", "thinking"}:
            raise UnsupportedConfiguration("ANTHROPIC_PARAMETER_NOT_SUPPORTED")
        maximum = model.parameters.get("max_tokens")
        if type(maximum) is not int or maximum <= 0:
            raise UnsupportedConfiguration("ANTHROPIC_MAX_TOKENS_REQUIRED")

    async def prepare(request: httpx.Request) -> None:
        # SDK is only permitted to make this one operation. Full URL remains exact.
        operation_path = "/messages" if anthropic else "/responses" if responses else "/chat/completions"
        if request.method != "POST" or not request.url.path.endswith(operation_path):
            raise UnsupportedConfiguration("MODEL_OPERATION_NOT_ALLOWED")
        body = json.loads(request.content)
        body.update(model.parameters)
        if responses:
            # 不继承 SDK 隐含参数；显式设置才发送，工具及格式由 AgentScope 负责。
            for key in ("max_output_tokens", "reasoning", "temperature", "top_p"):
                body.pop(key, None)
            if "max_tokens" in model.parameters:
                body["max_output_tokens"] = body.pop("max_tokens")
            if "reasoning_effort" in model.parameters:
                body["reasoning"] = {"effort": body.pop("reasoning_effort")}
            for key in ("temperature", "top_p"):
                if key in model.parameters:
                    body[key] = model.parameters[key]
            body["store"] = False
        # Empty frozen system content explicitly means no system message.
        if not member.system_prompt:
            if anthropic:
                body.pop("system", None)
            elif responses:
                body.pop("instructions", None)
                body["input"] = [m for m in body["input"] if m.get("role") != "system"]
            else:
                body["messages"] = [m for m in body["messages"]
                                    if m.get("role") != "system" or m.get("content")]
        data = json.dumps(body, ensure_ascii=False).encode()
        request.url = url
        request.headers["host"] = url.netloc.decode()
        request.headers["content-length"] = str(len(data))
        request.stream = http.ByteStream(data)
        request._content = data
        # Archive before sending; archive failure must abort generation, not fake completeness.
        await capture({"url": str(url), "method": "POST", "body": body,
                       "purpose": model_call_purpose.get()})

    async def response_hook(response: httpx.Response) -> None:
        if usage is not None and response.is_success:
            stream_type = AnthropicUsageCaptureStream if anthropic else UsageCaptureStream
            response.stream = stream_type(response.stream, usage,
                "application/json" in response.headers.get("content-type", ""))

    client = http.AsyncClient(
        transport=AnthropicTransport() if anthropic else PinnedTransport(retries=0), follow_redirects=False,
        timeout=model.timeout_ms / 1000,
        event_hooks={"request": [prepare], "response": [response_hook]},
    )
    if anthropic:
        return AnthropicChatModel, dict(
            credential=AnthropicCredential(api_key=model.api_key, base_url="https://adapter.invalid/v1"),
            model=model.model, stream=True, max_retries=0,
            parameters=AnthropicChatModel.Parameters(max_tokens=model.parameters["max_tokens"]),
            client_kwargs={"http_client": client, "max_retries": 0},
        )
    else:
        model_class = OpenAIResponseModel if responses else OpenAIChatModel
        return model_class, dict(
            credential=OpenAICredential(api_key=model.api_key, base_url="https://adapter.invalid/v1"),
            model=model.model, stream=True, max_retries=0,
            client_kwargs={"http_client": client, "max_retries": 0},
            **({"formatter": DashScopeChatFormatter(input_types=["text/plain", "application/x-thinking"])}
               if not responses and model.parameter_dialect in {"qwen", "deepseek", "mimo", "kimi"}
               else {}),
        )


def agent_options(member, session_id, tools=None, skill_loaders=None, middlewares=None):
    context = member.context_policy
    return dict(
        name=member.name, system_prompt=member.system_prompt,
        toolkit=Toolkit(tools=tools or [], skills_or_loaders=skill_loaders or []),
        middlewares=middlewares or [], state=AgentState(session_id=session_id),
        injection_config=InjectionConfig(inject_runtime_state=False),
        react_config=ReActConfig(max_iters=member.execution_policy.max_turns,
                                 interruption_raise_cancelled_error=True),
        context_config=ContextConfig(
            trigger_ratio=context.trigger_ratio,
            reserve_ratio=context.reserve_ratio,
            context_buffer_ratio=min(0.2, context.trigger_ratio / 2),
            tool_result_limit=context.tool_result_limit,
            compression_fallback_to_truncation=False,
        ) if context else None,
    )


async def build_agent(member, session_id, capture, tools=None, skill_loaders=None,
                      middlewares=None, usage=None) -> Agent:
    """Construction-only helper for configuration validation; never executes."""
    model_class, options = model_spec(member, session_id, capture, tools, skill_loaders, middlewares, usage)
    return Agent(model=model_class(**options), **agent_options(member, session_id, tools, skill_loaders, middlewares))
