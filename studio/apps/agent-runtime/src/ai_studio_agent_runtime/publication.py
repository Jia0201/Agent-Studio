"""Load immutable application configuration without performing paid inference.

Session Agents are constructed by official ChatService through its custom Agent
extension. This preflight uses the same storage/model/construction path but
does not claim that provider credentials or external tools have been tested.
"""
import os
from typing import Literal
from uuid import UUID
from pydantic import Field
from fastapi import HTTPException
from .contracts import ContractModel
from .execution_contracts import FrozenMember


class ApplicationLoad(ContractModel):
    application_version_id: UUID = Field(alias="applicationVersionId")
    content_hash: str = Field(alias="contentHash", pattern=r"^[a-f0-9]{64}$")
    expected_runtime_digest: str = Field(alias="expectedRuntimeDigest", pattern=r"^sha256:[a-f0-9]{64}$")
    template_key: Literal["single", "sequential", "parallel", "supervisor"] = Field(alias="templateKey")
    members: list[FrozenMember] = Field(min_length=1, max_length=32)


async def load_application(request: ApplicationLoad, service) -> dict:
    digest = os.getenv("AGENT_RUNTIME_IMAGE_DIGEST", "")
    if request.expected_runtime_digest != digest:
        raise HTTPException(status_code=409, detail="RUNTIME_BUILD_MISMATCH")
    keys = [member.key for member in request.members]
    if len(set(keys)) != len(keys) or (request.template_key == "single" and len(keys) != 1):
        raise HTTPException(status_code=422, detail="MEMBER_GRAPH_INVALID")

    try:
        await service.register(request)
    except Exception as error:
        raise HTTPException(status_code=422, detail="AGENTSCOPE_CONFIGURATION_REJECTED") from error
    return {"applicationVersionId": str(request.application_version_id), "contentHash": request.content_hash,
            "runtimeDigest": digest, "framework": "agentscope", "frameworkVersion": "2.0.8",
            "serviceEntry": "agentscope.app.create_app",
            "constructedMembers": len(keys), "modelCallPerformed": False, "resourceConnectionsTested": False}
