"""Official Agent Service adapters for the platform's immutable Run authority.

No second database or credential store: records are projections of the granted
Run; writes are acknowledged by the existing epoch-fenced control plane.
"""
from __future__ import annotations

import asyncio
import os
import inspect
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Literal

from agentscope.agent import Agent, ContextConfig
from agentscope.app import create_app
from agentscope.app.message_bus import RedisMessageBus
from agentscope.app.message_bus._keys import MessageBusKeys
from agentscope.app.storage import (StorageBase, AgentRecord, AgentData, SessionRecord,
                                    SessionConfig, ChatModelConfig, CredentialRecord)
from agentscope.app.workspace_manager import WorkspaceManagerBase
from agentscope.credential import CredentialBase
from agentscope.event import AgentEvent
from agentscope.workspace import WorkspaceBase
from fastapi import HTTPException
from pydantic import TypeAdapter
from starlette.responses import JSONResponse

from .factory import model_spec, agent_options, UnsupportedConfiguration


@dataclass
class Invocation:
    member: object
    session_id: str
    user_id: str
    agent_id: str
    capture: object
    usage: object
    persist_event: object
    persist_state: object
    redact: object
    tools: list = field(default_factory=list)
    loaders: list = field(default_factory=list)
    middlewares: list = field(default_factory=list)
    state: object = None
    agent: object = None
    messages: dict = field(default_factory=dict)
    event_handler: object = None
    persistence_error: bool = False
    reply_completed: bool = False
    configuration_error: str | None = None

    def check(self, user_id, agent_id=None, session_id=None):
        if user_id != self.user_id or (agent_id is not None and agent_id != self.agent_id) or (
                session_id is not None and session_id != self.session_id):
            raise HTTPException(403, "RUN_SCOPE_MISMATCH")


_invocation: ContextVar[Invocation] = ContextVar("official_service_run_grant")
_events = TypeAdapter(AgentEvent)


def current() -> Invocation:
    try:
        return _invocation.get()
    except LookupError as error:
        raise HTTPException(403, "PLATFORM_RUN_GRANT_REQUIRED") from error


class PlatformCredential(CredentialBase):
    """Only an opaque reference is exposed to the official credential factory."""
    type: Literal["ai_studio_run_grant"] = "ai_studio_run_grant"

    @classmethod
    def get_chat_model_class(cls):
        binding = current()
        try:
            base, options = model_spec(binding.member, binding.session_id, binding.capture,
                binding.tools, binding.loaders, binding.middlewares, binding.usage)
        except UnsupportedConfiguration as error:
            binding.configuration_error = str(error)
            raise

        class GrantedModel(base):
            def __init__(self, **_kwargs):
                # All transport, parameter and credential choices come from the
                # immutable server grant, never from an official HTTP header.
                super().__init__(**options)

            @classmethod
            def list_models(cls, custom_yaml_dir=None):
                return []

        return GrantedModel


class PlatformAgent(Agent):
    """Official extension point: constrain construction, retain official loop."""
    def __init__(self, **kwargs):
        binding = current()
        options = agent_options(binding.member, binding.session_id, binding.tools,
                                binding.loaders, binding.middlewares)
        options["state"] = kwargs["state"]
        # Explicit toolkit replaces the service's default shell, planning,
        # scheduling and dynamic team tools. No fallback model is installed.
        super().__init__(model=kwargs["model"], **options)
        binding.agent = self


async def _not_supported(*_args, **_kwargs):
    raise HTTPException(403, "USE_PLATFORM_CONFIGURATION_API")


class PlatformStorage(StorageBase):
    """A grant-scoped projection, not an independent in-memory source of truth."""
    upsert_credential = list_credentials = delete_credential = _not_supported
    upsert_mcp = list_mcps = get_mcp = get_mcp_by_name = delete_mcp = _not_supported
    upsert_skill = list_skills = get_skill = get_skill_by_name = delete_skill = _not_supported
    upsert_agent = delete_agent = upsert_session = delete_session = _not_supported
    set_session_team_id = _not_supported
    list_sessions = list_sessions_by_schedule = list_sessions_by_channel = _not_supported
    upsert_schedule = get_schedule = list_schedules = delete_schedule = list_all_schedules = _not_supported
    upsert_team = get_team = list_teams = delete_team = _not_supported
    upsert_knowledge_base = get_knowledge_base = list_knowledge_bases = delete_knowledge_base = _not_supported
    upsert_knowledge_document = get_knowledge_document = list_knowledge_documents = delete_knowledge_document = _not_supported
    update_knowledge_document_status = acquire_knowledge_document_lease = renew_knowledge_document_lease = _not_supported
    release_knowledge_document_lease = list_knowledge_documents_with_expired_lease = list_knowledge_documents_pending_since = _not_supported

    async def get_agent(self, user_id, agent_id):
        b = current(); b.check(user_id, agent_id)
        options = agent_options(b.member, b.session_id)
        return AgentRecord(id=agent_id, user_id=user_id, data=AgentData(id=agent_id,
            name=b.member.name, system_prompt=b.member.system_prompt,
            context_config=options["context_config"] or ContextConfig(), react_config=options["react_config"]))

    async def list_agents(self, user_id):
        b = current(); b.check(user_id)
        return [await self.get_agent(user_id, b.agent_id)]

    async def get_credential(self, user_id, credential_id):
        b = current(); b.check(user_id)
        if credential_id != b.agent_id:
            raise HTTPException(403, "CREDENTIAL_SCOPE_MISMATCH")
        return CredentialRecord(id=credential_id, user_id=user_id,
            data={"type": "ai_studio_run_grant", "id": credential_id})

    async def get_session(self, user_id, agent_id, session_id):
        b = current(); b.check(user_id, agent_id, session_id)
        return SessionRecord(id=session_id, user_id=user_id, agent_id=agent_id, state=b.state,
            config=SessionConfig(workspace_id=session_id, name=b.member.name,
                chat_model_config=ChatModelConfig(type="ai_studio_run_grant",
                    credential_id=agent_id, model=b.member.model.model, parameters={})))

    async def update_session_state(self, user_id, agent_id, session_id, state):
        b = current(); b.check(user_id, agent_id, session_id)
        # Official Service persists even interrupted turns. Keep their message
        # evidence, but never label a partial state as a resumable checkpoint.
        if not b.reply_completed or b.persistence_error:
            return
        try:
            await b.persist_state(state)
            b.state = state
        except BaseException:
            b.persistence_error = True
            raise

    async def upsert_message(self, user_id, session_id, message):
        b = current(); b.check(user_id, session_id=session_id)
        try:
            await b.persist_event("service.message.persisted", {"message": message.model_dump(mode="json")}, b.member.key)
            b.messages[message.id] = message
            return message.id
        except BaseException:
            b.persistence_error = True
            raise

    async def get_message(self, user_id, session_id, message_id):
        b = current(); b.check(user_id, session_id=session_id)
        return b.messages.get(message_id)

    async def list_messages(self, user_id, session_id, **_kwargs):
        b = current(); b.check(user_id, session_id=session_id)
        return list(b.messages.values())


class RestrictedWorkspace(WorkspaceBase):
    """No host backend. Approved tools/loaders are installed by PlatformAgent."""
    def __init__(self, workspace_id):
        super().__init__(workspace_id=workspace_id)
        self.workdir = "/platform/no-host-access"

    async def initialize(self): self.is_alive = True
    async def close(self): self.is_alive = False
    async def get_instructions(self): return ""
    async def list_tools(self): return []
    async def list_skills(self, **_kwargs): return []
    async def list_mcps(self, **_kwargs): return []
    add_mcp = remove_mcp = _not_supported


class PlatformWorkspaces(WorkspaceManagerBase):
    async def get_workspace(self, user_id, agent_id, session_id, workspace_id=None):
        current().check(user_id, agent_id, session_id)
        workspace = RestrictedWorkspace(session_id)
        await workspace.initialize()
        return workspace

    async def close(self, workspace_id): pass
    async def close_all(self): pass


class DurableEventsMixin:
    async def log_append(self, key, payload, **kwargs):
        binding = _invocation.get(None)
        if binding is not None and key == MessageBusKeys.session_events(binding.session_id):
            try:
                await binding.event_handler(_events.validate_python(payload))
                if payload.get("type") == "REPLY_END":
                    binding.reply_completed = payload.get("finished_reason") == "completed"
            except BaseException:
                binding.persistence_error = True
                raise
            payload = binding.redact(payload)
        return await super().log_append(key, payload, **kwargs)

    async def publish(self, channel, payload):
        binding = _invocation.get(None)
        if binding is not None:
            payload = binding.redact(payload)
        return await super().publish(channel, payload)


class NamespacedRedisBus(RedisMessageBus):
    pass


def _namespace_method(name):
    operation = getattr(RedisMessageBus, name)
    key_name = list(inspect.signature(operation).parameters)[1]

    def scoped(self, *args, **kwargs):
        prefix = os.environ["REDIS_KEY_PREFIX"] + ":official:"
        if args:
            args = (prefix + args[0], *args[1:])
        else:
            kwargs[key_name] = prefix + kwargs[key_name]
        return operation(self, *args, **kwargs)
    return scoped


# Scope every documented bus primitive, including global wakeup/cancel queues.
for _name in ("queue_push", "queue_drain", "queue_delete", "log_append", "log_read", "log_trim",
              "registry_set", "registry_set_if", "registry_pop", "registry_del", "registry_exists",
              "registry_getall", "registry_get", "registry_drop", "publish", "subscribe",
              "acquire_lock", "is_locked", "try_lock", "unlock"):
    setattr(NamespacedRedisBus, _name, _namespace_method(_name))


class PlatformRedisBus(DurableEventsMixin, NamespacedRedisBus):
    pass


class OfficialService:
    def __init__(self, bus=None):
        if bus is None:
            # Deliberately no localhost database fallback.
            host = os.getenv("REDIS_HOST")
            if not host or not os.getenv("REDIS_KEY_PREFIX"):
                raise RuntimeError("OFFICIAL_SERVICE_REDIS_NOT_CONFIGURED")
            options = {"username": os.getenv("REDIS_USERNAME") or None, "socket_connect_timeout": 5}
            if os.getenv("REDIS_TLS_MODE") == "required":
                from redis.asyncio import SSLConnection
                options.update(connection_class=SSLConnection, ssl_cert_reqs="required",
                    ssl_check_hostname=True, ssl_ca_certs=os.getenv("REDIS_TLS_CA_FILE") or None)
            bus = PlatformRedisBus(host=host, port=int(os.getenv("REDIS_PORT", "6379")),
                db=int(os.getenv("REDIS_DB", "0")), password=os.getenv("REDIS_PASSWORD") or None, **options)
        self.app = create_app(storage=PlatformStorage(), message_bus=bus,
            workspace_manager=PlatformWorkspaces(), custom_agent_cls=PlatformAgent,
            extra_credentials=[PlatformCredential], enable_scheduler=False,
            enable_index_worker=False, enable_channel_worker=False)
        self.bus = bus

        @self.app.middleware("http")
        async def deny_direct_http(_request, _next):
            # The durable platform Run endpoint is the only ingress. In
            # particular X-User-ID must never create authority here.
            return JSONResponse({"detail": "PLATFORM_RUN_GRANT_REQUIRED"}, status_code=403)

        self._lifespan = None
        self._start_lock = asyncio.Lock()
        self.registrations = {}

    async def open(self):
        async with self._start_lock:
            if self._lifespan is None:
                scope = self.app.router.lifespan_context(self.app)
                await scope.__aenter__()
                self._lifespan = scope
            await self.bus.registry_exists('health', 'readiness')

    async def run(self, binding, message, event_handler):
        await self.open()
        binding.event_handler = event_handler
        binding.persistence_error = False
        binding.reply_completed = False
        binding.configuration_error = None
        token = _invocation.set(binding)
        try:
            await self.app.state.chat_service.run(user_id=binding.user_id,
                session_id=binding.session_id, agent_id=binding.agent_id, input_msg=message)
            if binding.configuration_error:
                raise UnsupportedConfiguration(binding.configuration_error)
            if binding.persistence_error:
                raise RuntimeError("OFFICIAL_SERVICE_PERSISTENCE_FAILED")
        finally:
            _invocation.reset(token)
            if binding.agent is not None:
                await binding.agent.model.client.close()

    async def register(self, request):
        """Validate the same official storage/model/construction path, no inference."""
        from agentscope.app._service._model import get_model
        from agentscope.state import AgentState
        await self.open()
        async def reject(*_args):
            raise RuntimeError("PUBLICATION_MUST_NOT_EXECUTE")
        for member in request.members:
            sid = f"publication:{request.application_version_id}:{member.key}"
            binding = Invocation(member, sid, "publication", sid, reject, reject,
                reject, reject, lambda value: value, state=AgentState(session_id=sid))
            token = _invocation.set(binding)
            model = None
            try:
                record = await self.app.state.storage.get_session(binding.user_id, binding.agent_id, sid)
                model = await get_model(binding.user_id, record.config.chat_model_config,
                    self.app.state.resource_access_service)
                PlatformAgent(model=model, state=record.state)
            finally:
                _invocation.reset(token)
                if model is not None: await model.client.close()
        self.registrations[str(request.application_version_id)] = request.content_hash

    async def close(self):
        if self._lifespan is not None:
            await self._lifespan.__aexit__(None, None, None)
            self._lifespan = None
