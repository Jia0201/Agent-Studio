"""Controlled WP-05/WP-06 adapter ports; platform APIs remain the authority."""

from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol
from uuid import UUID


@dataclass(frozen=True)
class ResourceScope:
    workspace_id: UUID
    owner_user_id: UUID
    application_version_id: UUID
    member_key: str


@dataclass(frozen=True)
class SkillBinding:
    resource_version_id: UUID
    content_hash: str
    name: str
    description: str
    instructions: str


class SkillResourcePort(Protocol):
    """Fetch only already-authorized immutable Skill resource versions."""

    async def load_skill(
        self,
        scope: ResourceScope,
        resource_version_id: UUID,
    ) -> SkillBinding: ...


@dataclass(frozen=True)
class MemoryQuery:
    scope: ResourceScope
    session_id: UUID
    query_text: str
    limit: int


@dataclass(frozen=True)
class MemoryItem:
    memory_version_id: UUID
    text: str
    content_hash: str
    selected: bool


class MemoryPort(Protocol):
    """Query platform-scoped memory; no direct DB or MinIO credentials."""

    async def query(self, request: MemoryQuery) -> tuple[MemoryItem, ...]: ...


def selected_memory_text(items: tuple[MemoryItem, ...]) -> str:
    """Render only control-plane-selected versions into model context."""

    return "\n".join(item.text for item in items if item.selected)
