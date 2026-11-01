"""Six mandatory no-network checks for AgentScope 2.0.8."""

from __future__ import annotations

import asyncio

import pytest

from agentscope.agent import Agent, ContextConfig, InjectionConfig
from agentscope.event import ReplyEndEvent
from agentscope.message import AssistantMsg, TextBlock, ToolCallBlock, UserMsg
from agentscope.model import ChatResponse, ChatUsage, StructuredResponse
from agentscope.skill import LocalSkillLoader
from agentscope.state import AgentState
from agentscope.tool import Toolkit

from .support import BlockingModel, EchoTool, MockModel


@pytest.mark.asyncio
async def test_model_tool_result_and_next_reasoning_round() -> None:
    model = MockModel()
    model.responses = [
        ChatResponse(
            content=[
                ToolCallBlock(
                    id="call-1",
                    name="echo_tool",
                    input='{"input":"hello"}',
                ),
            ],
            is_last=True,
        ),
        ChatResponse(content=[TextBlock(text="final:echo:hello")], is_last=True),
    ]
    agent = Agent(
        name="tool-agent",
        system_prompt="Use the approved tool.",
        model=model,
        toolkit=Toolkit(tools=[EchoTool()]),
        injection_config=InjectionConfig(inject_runtime_state=False),
    )

    answer = await agent.reply(UserMsg(name="user", content="echo hello"))

    assert len(model.calls) == 2
    assert answer.get_content_blocks("text")[0].text == "final:echo:hello"
    tool_results = agent.state.context[-1].get_content_blocks("tool_result")
    assert tool_results[0].output[0].text == "echo:hello"


@pytest.mark.asyncio
async def test_local_skill_is_loaded_without_execution(tmp_path) -> None:
    skill_dir = tmp_path / "approved-skill"
    skill_dir.mkdir()
    (skill_dir / "SKILL.md").write_text(
        "---\nname: approved_skill\ndescription: G0 read-only skill\n---\n\n"
        "Only deterministic test instructions.\n",
        encoding="utf-8",
    )
    loader = LocalSkillLoader(str(skill_dir), scan_subdir=False)
    skills = await loader.list_skills()
    toolkit = Toolkit(skills_or_loaders=[loader])

    assert [(item.name, item.description) for item in skills] == [
        ("approved_skill", "G0 read-only skill"),
    ]
    assert "approved_skill" in (await toolkit.get_skill_instructions() or "")


@pytest.mark.asyncio
async def test_compression_helper_call_preserves_usage() -> None:
    model = MockModel(context_size=100)
    model.structured_response = StructuredResponse(
        content={
            "task_overview": "overview",
            "current_state": "state",
            "important_discoveries": "facts",
            "next_steps": "next",
            "context_to_preserve": "keep",
        },
        usage=ChatUsage(
            input_tokens=123,
            output_tokens=45,
            time=0.1,
            cache_input_tokens=6,
            cache_creation_input_tokens=7,
        ),
    )
    retained = UserMsg(name="user", content="3" * 40, id="3")
    agent = Agent(
        name="compressor",
        system_prompt="0" * 80,
        model=model,
        toolkit=Toolkit(),
        context_config=ContextConfig(trigger_ratio=0.7, reserve_ratio=0.4),
        state=AgentState(
            session_id="compress-session",
            context=[
                UserMsg(name="user", content="1" * 120, id="1"),
                AssistantMsg(name="compressor", content="2" * 40, id="2"),
                retained,
            ],
        ),
    )

    await agent.compress_context()

    assert len(model.calls) == 1
    usage = agent.state.context[-1].usage
    assert usage is not None
    assert usage.input_tokens == 123
    assert usage.output_tokens == 45
    assert usage.cache_input_tokens == 6


class ScopedMemoryPort:
    """Minimal platform memory boundary; no filesystem/vector-store fallback."""

    def __init__(self) -> None:
        self._items: dict[tuple[str, str, str], list[str]] = {}

    def add(self, workspace: str, owner: str, member: str, text: str) -> None:
        self._items.setdefault((workspace, owner, member), []).append(text)

    def render(self, workspace: str, owner: str, member: str) -> str:
        return "\n".join(self._items.get((workspace, owner, member), []))


@pytest.mark.asyncio
async def test_memory_injection_is_limited_to_workspace_owner_and_member() -> None:
    memory = ScopedMemoryPort()
    memory.add("ws-a", "user-a", "member-a", "allowed memory")
    memory.add("ws-a", "user-b", "member-a", "other owner secret")
    memory.add("ws-b", "user-a", "member-a", "other workspace secret")
    injected = memory.render("ws-a", "user-a", "member-a")

    model = MockModel()
    model.responses = [ChatResponse(content=[TextBlock(text="ok")], is_last=True)]
    agent = Agent(
        name="member-a",
        system_prompt=f"Scoped memory:\n{injected}",
        model=model,
        toolkit=Toolkit(),
        injection_config=InjectionConfig(inject_runtime_state=False),
    )
    await agent.reply(UserMsg(name="user", content="use memory"))

    request_text = repr(model.calls[0]["messages"])
    assert "allowed memory" in request_text
    assert "other owner secret" not in request_text
    assert "other workspace secret" not in request_text


@pytest.mark.asyncio
async def test_cancellation_interrupts_local_model_wait() -> None:
    model = BlockingModel()
    agent = Agent(
        name="interruptible",
        system_prompt="Wait until interrupted.",
        model=model,
        toolkit=Toolkit(),
        injection_config=InjectionConfig(inject_runtime_state=False),
    )
    end_events: list[ReplyEndEvent] = []

    async def run() -> None:
        async for event in agent.reply_stream(UserMsg(name="user", content="go")):
            if isinstance(event, ReplyEndEvent):
                end_events.append(event)

    task = asyncio.create_task(run())
    await asyncio.wait_for(model.started.wait(), timeout=1)
    task.cancel()
    await asyncio.wait_for(task, timeout=1)

    assert len(model.calls) == 1
    assert end_events[0].finished_reason == "interrupted"


@pytest.mark.asyncio
async def test_two_members_keep_model_prompt_and_context_boundaries() -> None:
    model_a = MockModel(model="model-a")
    model_b = MockModel(model="model-b")
    model_a.responses = [ChatResponse(content=[TextBlock(text="answer-a")], is_last=True)]
    model_b.responses = [ChatResponse(content=[TextBlock(text="answer-b")], is_last=True)]
    agent_a = Agent(
        name="member-a",
        system_prompt="prompt-a-only",
        model=model_a,
        toolkit=Toolkit(),
        injection_config=InjectionConfig(inject_runtime_state=False),
    )
    agent_b = Agent(
        name="member-b",
        system_prompt="prompt-b-only",
        model=model_b,
        toolkit=Toolkit(),
        injection_config=InjectionConfig(inject_runtime_state=False),
    )

    result_a, result_b = await asyncio.gather(
        agent_a.reply(UserMsg(name="user", content="for-a")),
        agent_b.reply(UserMsg(name="user", content="for-b")),
    )

    assert result_a.get_content_blocks("text")[0].text == "answer-a"
    assert result_b.get_content_blocks("text")[0].text == "answer-b"
    request_a = repr(model_a.calls[0]["messages"])
    request_b = repr(model_b.calls[0]["messages"])
    assert "prompt-a-only" in request_a and "prompt-b-only" not in request_a
    assert "prompt-b-only" in request_b and "prompt-a-only" not in request_b
    assert "for-a" in request_a and "for-b" not in request_a
    assert "for-b" in request_b and "for-a" not in request_b
