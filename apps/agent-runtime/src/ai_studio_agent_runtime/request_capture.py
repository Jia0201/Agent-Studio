"""Final model-request construction and truthful capture boundary."""

from __future__ import annotations

import json
from dataclasses import dataclass
from enum import StrEnum
from typing import TypeAlias


JsonScalar: TypeAlias = str | int | float | bool | None


class SettingMode(StrEnum):
    INHERIT = "inherit"
    VENDOR_DEFAULT = "vendor_default"
    EXPLICIT = "explicit"
    OMIT = "omit"


@dataclass(frozen=True)
class SystemPromptSetting:
    mode: SettingMode
    value: str | None = None

    def __post_init__(self) -> None:
        if self.mode is SettingMode.EXPLICIT and self.value is None:
            raise ValueError("explicit system prompt requires a string value")
        if self.mode is not SettingMode.EXPLICIT and self.value is not None:
            raise ValueError("non-explicit system prompt cannot carry a value")


@dataclass(frozen=True)
class ParameterSetting:
    mode: SettingMode
    value: JsonScalar = None

    def __post_init__(self) -> None:
        if self.mode is SettingMode.EXPLICIT and self.value is None:
            raise ValueError("explicit parameter requires a value")
        if self.mode is not SettingMode.EXPLICIT and self.value is not None:
            raise ValueError("non-explicit parameter cannot carry a value")


@dataclass(frozen=True)
class ModelRequest:
    messages: tuple[dict[str, object], ...]
    parameters: dict[str, JsonScalar]


def build_model_request(
    *,
    system_prompt: SystemPromptSetting,
    history: tuple[dict[str, object], ...],
    parameters: dict[str, ParameterSetting],
) -> ModelRequest:
    """Resolve explicit values only; never use truthiness as presence."""

    messages: list[dict[str, object]] = []
    if system_prompt.mode is SettingMode.EXPLICIT:
        # Empty string is an intentional explicit value and remains observable.
        messages.append({"role": "system", "content": system_prompt.value})
    elif system_prompt.mode not in {
        SettingMode.OMIT,
        SettingMode.VENDOR_DEFAULT,
        SettingMode.INHERIT,
    }:
        raise ValueError("unsupported system prompt mode")
    messages.extend(history)
    resolved = {
        name: setting.value
        for name, setting in parameters.items()
        if setting.mode is SettingMode.EXPLICIT
    }
    return ModelRequest(messages=tuple(messages), parameters=resolved)


@dataclass(frozen=True)
class RequestCapture:
    completeness: str
    serialized_request: str | None
    safe_error_code: str | None = None


def capture_final_request(request: ModelRequest) -> RequestCapture:
    """Capture immediately before the model adapter network boundary."""

    try:
        serialized = json.dumps(
            {"messages": request.messages, "parameters": request.parameters},
            ensure_ascii=False,
            separators=(",", ":"),
        )
    except (TypeError, ValueError):
        return RequestCapture(
            completeness="not_captured",
            serialized_request=None,
            safe_error_code="FINAL_REQUEST_SERIALIZATION_FAILED",
        )
    return RequestCapture(completeness="complete", serialized_request=serialized)


@dataclass(frozen=True)
class RetryOwnership:
    owner: str
    max_attempts: int

    def __post_init__(self) -> None:
        if self.owner not in {"runtime", "platform"}:
            raise ValueError("retry owner must be runtime or platform")
        if self.max_attempts < 1:
            raise ValueError("max_attempts must be positive")

    def assert_runtime_may_retry(self) -> None:
        if self.owner != "runtime":
            raise RuntimeError("platform-owned request cannot be retried by runtime")
