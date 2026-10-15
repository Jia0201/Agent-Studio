"""Versioned MCP namespace and allow-list adapter.

This slice resolves frozen descriptors only. It never starts local stdio
servers and does not broaden an allow-list after discovery.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from types import MappingProxyType
from typing import Mapping
from uuid import UUID


_NAME = re.compile(r"^[a-zA-Z_][a-zA-Z0-9_.-]{0,119}$")


class ToolBindingError(ValueError):
    pass


@dataclass(frozen=True)
class McpToolDescriptor:
    connection_version_id: UUID
    namespace: str
    tool_name: str
    schema_hash: str
    input_schema: Mapping[str, object]
    transport: str = "streamable_http"

    def __post_init__(self) -> None:
        if not _NAME.fullmatch(self.namespace) or not _NAME.fullmatch(self.tool_name):
            raise ToolBindingError("invalid MCP namespace or tool name")
        if self.transport != "streamable_http":
            raise ToolBindingError("runtime does not start stdio MCP servers")
        object.__setattr__(self, "input_schema", MappingProxyType(dict(self.input_schema)))

    @property
    def qualified_name(self) -> str:
        return f"{self.namespace}.{self.tool_name}"


class AllowedToolRegistry:
    """Immutable per-member tool resolution table."""

    def __init__(self, descriptors: tuple[McpToolDescriptor, ...]) -> None:
        tools: dict[str, McpToolDescriptor] = {}
        for descriptor in descriptors:
            if descriptor.qualified_name in tools:
                raise ToolBindingError("duplicate qualified MCP tool")
            tools[descriptor.qualified_name] = descriptor
        self._tools = MappingProxyType(tools)

    @property
    def qualified_names(self) -> tuple[str, ...]:
        return tuple(self._tools)

    def resolve(self, qualified_name: str) -> McpToolDescriptor:
        try:
            return self._tools[qualified_name]
        except KeyError as error:
            raise ToolBindingError("tool is not in the frozen allow-list") from error

