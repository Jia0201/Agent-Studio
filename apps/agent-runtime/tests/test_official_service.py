"""Real official ChatService; in-memory bus and controlled HTTP transport only."""
import asyncio
import json
from uuid import uuid4

import httpx
import pytest
from agentscope.app.message_bus import InMemoryMessageBus
from agentscope.message import UserMsg
from agentscope.state import AgentState
from ai_studio_agent_runtime.execution_contracts import FrozenMember
from ai_studio_agent_runtime.official_service import (OfficialService, Invocation,
    DurableEventsMixin, PlatformStorage)
from .test_publication import payload


class TestBus(DurableEventsMixin, InMemoryMessageBus):
    __test__ = False


@pytest.mark.asyncio
async def test_official_service_constructs_isolated_agents_and_persists(monkeypatch):
    requests, events, states = [], [], []

    async def provider(request):
        body = json.loads(request.content); requests.append(body)
        chunks = [dict(id="response", object="chat.completion.chunk", created=1, model="test",
                       choices=[dict(index=0, delta={"content": "official answer"}, finish_reason=None)]),
                  dict(id="response", object="chat.completion.chunk", created=1, model="test",
                       choices=[dict(index=0, delta={}, finish_reason="stop")])]
        return httpx.Response(200, headers={"content-type": "text/event-stream"},
            content="".join("data: " + json.dumps(item) + "\n\n" for item in chunks) + "data: [DONE]\n\n")

    monkeypatch.setattr("ai_studio_agent_runtime.factory.PinnedTransport", lambda **_: httpx.MockTransport(provider))
    async def ignore(*_args): pass
    async def persist_state(state): states.append(state.model_dump(mode="json"))
    async def on_event(event): events.append(event)
    service = OfficialService(bus=TestBus())
    try:
        async def run(name):
            member = FrozenMember.model_validate({**payload()["members"][0], "name": name})
            sid = str(uuid4())
            invocation = Invocation(member, sid, "space:user", str(uuid4()), ignore, ignore,
                ignore, persist_state, lambda value: value, state=AgentState(session_id=sid))
            await service.run(invocation, UserMsg(name="user", content=name), on_event)
            assert type(invocation.agent).__name__ == "PlatformAgent"
            return invocation
        a, b = await asyncio.gather(run("team-a"), run("team-b"))
        assert a.agent is not b.agent
        assert a.state.session_id != b.state.session_id
        assert len(requests) == len(states) == 2
        assert sum(event.type == "REPLY_END" and event.finished_reason == "completed" for event in events) == 2
        assert all(not request.get("tools") for request in requests)
        assert {request["messages"][-1]["content"][0]["text"] for request in requests} == {"team-a", "team-b"}
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=service.app), base_url="http://internal") as client:
            assert (await client.post("/chat/", headers={"X-User-ID": "admin"}, json={})).status_code == 403
        with pytest.raises(Exception, match="PLATFORM_RUN_GRANT_REQUIRED"):
            await PlatformStorage().get_agent("space:user", a.agent_id)
    finally:
        await service.close()
