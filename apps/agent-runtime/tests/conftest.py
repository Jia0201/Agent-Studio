"""Unit/HTTP fixtures use the real official service with an isolated test bus.

Remote integration tests start a separate process with the real Redis bus.
"""
import pytest
from agentscope.app.message_bus import InMemoryMessageBus
from ai_studio_agent_runtime.official_service import OfficialService, DurableEventsMixin


class ControlledBus(DurableEventsMixin, InMemoryMessageBus):
    pass


@pytest.fixture(autouse=True)
def official_service_test_bus(monkeypatch):
    monkeypatch.setattr("ai_studio_agent_runtime.runtime.OfficialService",
                        lambda: OfficialService(bus=ControlledBus()))
