"""仅控制面完成授权、冻结与持久准入后提供的沙箱合同。"""

import base64
import hashlib
import json
import unicodedata
from pathlib import PurePosixPath
from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, PrivateAttr, field_validator, model_validator


def unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError()
    return obj


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True)


class PackageFile(StrictModel):
    path: str = Field(min_length=1, max_length=240)
    content_base64: str = Field(alias="contentBase64", max_length=1400000)
    sha256: str = Field(pattern=r"^[a-f0-9]{64}$")

    @field_validator("path")
    @classmethod
    def safe_path(cls, value):
        path = PurePosixPath(value)
        if (path.is_absolute() or str(path) != value or ".." in path.parts
                or any(part.startswith(".") for part in path.parts)
                or any(char in value for char in ("\\", "\x00", "\n", "\r", ":"))):
            raise ValueError("资源路径必须为非隐藏的规范相对路径")
        return value

    def content(self):
        try:
            data = base64.b64decode(self.content_base64, validate=True)
        except ValueError as error:
            raise ValueError("文件内容编码不合法") from error
        if len(data) > 1024 * 1024 or hashlib.sha256(data).hexdigest() != self.sha256:
            raise ValueError("文件大小或内容摘要不匹配")
        return data


class NetworkPolicy(StrictModel):
    version_id: UUID = Field(alias="versionId")
    mode: Literal["deny", "approved_https"] = "deny"
    allowed_hosts: list[str] = Field(default_factory=list, alias="allowedHosts", max_length=32)
    max_requests: int = Field(default=8, alias="maxRequests", ge=0, le=32, strict=True)
    max_response_bytes: int = Field(default=262144, alias="maxResponseBytes", ge=1, le=1048576, strict=True)

    @field_validator("allowed_hosts")
    @classmethod
    def exact_hosts(cls, hosts):
        import re
        for host in hosts:
            if not re.fullmatch(r"(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}", host):
                raise ValueError("仅允许精确、规范的公网域名，不接受通配符、IP 或 URL")
        if len(hosts) != len(set(hosts)):
            raise ValueError("网络目标不能重复")
        return hosts


class ExecutionSpec(StrictModel):
    schema_version: Literal["skill-sandbox/0.1.0"] = Field(alias="schemaVersion")
    execution_id: UUID = Field(alias="executionId")
    operation_id: UUID = Field(alias="operationId")
    lease_epoch: int = Field(alias="leaseEpoch", ge=1, le=9007199254740991, strict=True)
    tenant_id: UUID = Field(alias="tenantId")
    workspace_id: UUID = Field(alias="workspaceId")
    owner_user_id: UUID = Field(alias="ownerUserId")
    run_id: UUID = Field(alias="runId")
    member_key: str = Field(alias="memberKey", min_length=1, max_length=80)
    resource_version_id: UUID = Field(alias="resourceVersionId")
    package_hash: str = Field(alias="packageHash", pattern=r"^[a-f0-9]{64}$")
    environment_version_id: UUID = Field(alias="environmentVersionId")
    image: str = Field(pattern=r"^[a-zA-Z0-9./:_-]+@sha256:[a-f0-9]{64}$")
    entrypoint: str
    files: list[PackageFile] = Field(min_length=1, max_length=128)
    input: dict = Field(default_factory=dict)
    timeout_seconds: int = Field(default=60, alias="timeoutSeconds", ge=1, le=300, strict=True)
    max_output_bytes: int = Field(default=262144, alias="maxOutputBytes", ge=1024, le=1048576, strict=True)
    network: NetworkPolicy

    @model_validator(mode="after")
    def validate_package(self):
        paths = [file.path for file in self.files]
        program = isinstance(self, ApprovedExecutionSpec) and self.entrypoint in {"main.cjs", "Main.java", "main.sh"}
        if program and (len(paths) != 1 or self.network.mode != "deny" or self.network.max_requests != 0):
            raise ValueError("自主脚本只允许单文件离线运行")
        if len(paths) != len(set(paths)) or self.entrypoint not in paths or not (program or self.entrypoint.endswith(".py")):
            raise ValueError("脚本必须来自冻结资源包，路径不能重复")
        path_set = set(paths)
        if any(str(parent) in path_set for path in paths for parent in PurePosixPath(path).parents):
            raise ValueError("文件不能同时作为另一个文件的目录")
        if sum(len(file.content()) for file in self.files) > 2 * 1024 * 1024:
            raise ValueError("本执行器的资源包上限为 2 MiB")
        inventory = [{"path": file.path, "sha256": file.sha256} for file in sorted(self.files, key=lambda f: f.path)]
        digest = hashlib.sha256(json.dumps(inventory, separators=(",", ":"), ensure_ascii=False).encode()).hexdigest()
        if digest != self.package_hash:
            raise ValueError("资源包清单摘要不匹配")
        # Count the same compact UTF-8 JSON bytes as SkillExecution.validateInput.
        if len(json.dumps(self.input, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode()) > 65536:
            raise ValueError("运行输入超出限制")
        return self


MAX_PART = 1 << 20
MAX_BATCH = 2 << 20
MAX_FILES = 8
BIDI_CONTROLS = "\u061c\u200e\u200f\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069"


class FilePart(StrictModel):
    name: str = Field(min_length=1, max_length=128)
    size: int = Field(strict=True, ge=0, le=MAX_PART)
    sha256: str = Field(pattern=r"^[a-f0-9]{64}$")
    content_base64: str = Field(alias="contentBase64", max_length=4 * ((MAX_PART + 2) // 3), repr=False)

    @field_validator("name")
    @classmethod
    def filename(cls, name):
        if (name != name.strip() or name.startswith(".") or name.endswith(".")
                or len(name.encode()) > 240 or not unicodedata.is_normalized("NFC", name)
                or any(c in "/\\:" + BIDI_CONTROLS or unicodedata.category(c) == "Cc" for c in name)):
            raise ValueError("非法文件名")
        return name

    def content(self):
        data = base64.b64decode(self.content_base64, validate=True)
        if (len(data) != self.size or hashlib.sha256(data).hexdigest() != self.sha256
                or base64.b64encode(data).decode() != self.content_base64):
            raise ValueError("文件长度、摘要或编码不符")
        return data

    @classmethod
    def from_guest(cls, frame):
        encoded = frame["contentBase64"]
        if not isinstance(encoded, str):
            raise ValueError("文件编码不合法")
        part = cls(name=frame["outputKey"], size=len(base64.b64decode(encoded, validate=True)),
                   sha256=frame["sha256"], contentBase64=encoded)
        part.content()
        return part


class Attachment(FilePart):
    id: str = Field(pattern=r"^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$")


class ApprovedExecutionSpec(ExecutionSpec):
    """Only the platform's approved endpoint may opt into file exchange."""

    # Set only by the authenticated broker, never deserialized from the execution body.
    _program: bool = PrivateAttr(default=False)
    workspace_key: str | None = Field(default=None, alias="workspaceKey", pattern="^[a-f0-9]{64}$")
    collect_artifacts: bool = Field(default=False, strict=True, alias="collectArtifacts")
    attachments: list[Attachment] = Field(default_factory=list, max_length=MAX_FILES)

    @model_validator(mode="after")
    def validate_attachments(self):
        if "workspace_key" in self.model_fields_set and (not self.workspace_key or len(self.files) != 1
                or self.entrypoint not in {"main.py", "main.cjs", "Main.java", "main.sh"}
                or self.network.max_requests != 0 or self.network.mode != "deny"):
            raise ValueError("会话工作区只允许离线自主脚本")
        fields = {"collect_artifacts", "attachments"}
        provided = fields & self.model_fields_set
        if provided and (provided != fields or not self.collect_artifacts):
            raise ValueError("附件和产物收集必须一起启用")
        if (len({a.id for a in self.attachments}) != len(self.attachments)
                or len({a.name.casefold() for a in self.attachments}) != len(self.attachments)
                or sum(a.size for a in self.attachments) > MAX_BATCH):
            raise ValueError("附件重复或超出限额")
        for item in self.attachments:
            item.content()
        return self
