"""Python counterpart of packages/contracts/agent/executions.ts."""

from typing import Any, Literal
from uuid import UUID

from pydantic import Field, SecretStr, model_validator

from .contracts import ContractModel


class BuiltinIcon(ContractModel):
    kind: Literal['builtin']
    name: Literal['bot', 'headset', 'sparkles', 'briefcase', 'book', 'code', 'heart', 'globe']


class UploadedIcon(ContractModel):
    kind: Literal['upload']
    asset_id: UUID = Field(alias='assetId')


class Presentation(ContractModel):
    name: str = Field(min_length=1, max_length=80)
    icon: BuiltinIcon | UploadedIcon | None = None


class FrozenModel(ContractModel):
    binding_id: UUID = Field(alias="bindingId")
    adapter: Literal["openai_chat", "anthropic_chat", "openai_responses"]
    model: str = Field(min_length=1)
    request_url: str = Field(alias="requestUrl")
    parameters: dict[str, Any]
    parameter_dialect: Literal["standard", "qwen", "deepseek", "mimo", "kimi", "anthropic", "gemini"] | None = Field(default=None, alias="parameterDialect")
    timeout_ms: int = Field(alias="timeoutMs", ge=1000, le=300000, strict=True)
    credential_id: UUID = Field(alias="credentialId")
    deployment_id: UUID = Field(alias="deploymentId")
    deployment_version: int = Field(alias="deploymentVersion", gt=0, strict=True)
    credential_hash: str = Field(alias="credentialHash", pattern=r"^[a-f0-9]{64}$")
    parameter_definition_version: int = Field(alias="parameterDefinitionVersion", ge=0, strict=True)
    mock: bool = Field(strict=True)
    api_key: SecretStr = Field(alias="apiKey", exclude=True, min_length=1)


class MemberExecutionPolicy(ContractModel):
    max_turns: int = Field(alias="maxTurns", ge=1, le=100, strict=True)
    timeout_seconds: int = Field(alias="timeoutSeconds", ge=1, le=3600, strict=True)


class MemberContextPolicy(ContractModel):
    trigger_ratio: float = Field(alias="triggerRatio", gt=0, le=0.9, strict=True)
    reserve_ratio: float = Field(alias="reserveRatio", gt=0, lt=0.9, strict=True)
    tool_result_limit: int = Field(alias="toolResultLimit", ge=1, le=1000000, strict=True)

    @model_validator(mode="after")
    def validate_ratios(self):
        if self.reserve_ratio >= self.trigger_ratio:
            raise ValueError("保留比例必须小于压缩触发比例")
        return self


class FrozenMember(ContractModel):
    icon: BuiltinIcon | UploadedIcon | None = None
    key: str = Field(min_length=1, max_length=80)
    name: str = Field(min_length=1, max_length=80)
    system_prompt: str = Field(alias="systemPrompt", max_length=50000)
    model: FrozenModel
    tools: list[dict[str, Any]] = Field(max_length=32)
    skill_version_ids: list[UUID] = Field(alias="skillVersionIds", max_length=32)
    mcp_connection_ids: list[UUID] = Field(alias="mcpConnectionIds", max_length=32)
    memory_resource_ids: list[UUID] = Field(default_factory=list, alias="memoryResourceIds", max_length=8)
    memory_write: Literal["off", "append_reply"] = Field(default="off", alias="memoryWrite")
    allow_targets: list[str] = Field(default_factory=list, alias="allowTargets", max_length=31)
    execution_policy: MemberExecutionPolicy = Field(default_factory=lambda: MemberExecutionPolicy(
        maxTurns=50, timeoutSeconds=300), alias="executionPolicy")
    context_policy: MemberContextPolicy | None = Field(default=None, alias="contextPolicy")

    @model_validator(mode="before")
    @classmethod
    def optional_policy_must_not_be_null(cls, value):
        if isinstance(value, dict) and any(key in value and value[key] is None
                                         for key in ("contextPolicy", "executionPolicy", "allowTargets")):
            raise ValueError("可选策略字段应省略，不能为 null")
        return value

    @model_validator(mode="after")
    def validate_targets(self):
        if len(self.allow_targets) != len(set(self.allow_targets)) or self.key in self.allow_targets:
            raise ValueError("委派目标不能重复或指向自身")
        return self


class FrozenInput(ContractModel):
    text: str = Field(max_length=50000)


class AuthorizedSnapshot(ContractModel):
    """Internal wire response, not the stored frozen snapshot (contains scoped secrets)."""
    snapshot_hash: str = Field(alias="snapshotHash", pattern=r"^[a-f0-9]{64}$")
    presentation: Presentation | None = None
    schema_version: Literal["agent-execution/0.1.0"] = Field(alias="schemaVersion")
    run_id: UUID = Field(alias="runId")
    application_version_id: UUID = Field(alias="applicationVersionId")
    session_id: UUID = Field(alias="sessionId")
    goal: str = Field(max_length=500)
    input: FrozenInput
    template_key: Literal["single", "sequential", "parallel", "supervisor"] = Field(alias="templateKey")
    members: list[FrozenMember] = Field(min_length=1, max_length=32)

    @model_validator(mode="after")
    def validate_member_graph(self):
        keys = [member.key for member in self.members]
        if len(set(keys)) != len(keys):
            raise ValueError("成员标识不能重复")
        for index, member in enumerate(self.members):
            if member.allow_targets:
                if self.template_key != "supervisor" or index != 0:
                    raise ValueError("当前只支持主成员向直属子成员委派")
                if set(member.allow_targets) - set(keys[1:]):
                    raise ValueError("委派目标必须属于冻结版本中的直属子成员")
        return self


class ExecutionRegistration(ContractModel):
    runtime_execution_key: str = Field(alias="runtimeExecutionKey", min_length=1, max_length=180)
    dispatch_revision: int = Field(alias="dispatchRevision", gt=0, strict=True)
    lease_epoch: int = Field(alias="leaseEpoch", ge=0, le=9007199254740991, strict=True)
    runtime_id: str = Field(alias="runtimeId", min_length=1, max_length=120)
    runtime_image_digest: str = Field(alias="runtimeImageDigest", pattern=r"^sha256:[a-f0-9]{64}$")


class ExecutionResult(ContractModel):
    text: str = Field(max_length=200000)


class ExecutionFinish(ContractModel):
    status: Literal["succeeded", "failed", "cancelled", "unknown"]
    result: ExecutionResult | None = None
    error_code: str | None = Field(default=None, alias="errorCode", pattern=r"^[A-Z][A-Z0-9_]{0,79}$")
    safe_message: str | None = Field(default=None, alias="safeMessage", max_length=2000)

    @model_validator(mode="before")
    @classmethod
    def no_explicit_null(cls, value):
        if isinstance(value, dict) and any(item is None for item in value.values()):
            raise ValueError("optional finish fields must be absent, not null")
        return value
