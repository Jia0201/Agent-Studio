"""与 TypeScript 使用同一正式执行fixture，不再各自猜测字段类型。"""
import copy
import json
from pathlib import Path

import pytest
from pydantic import ValidationError

from ai_studio_agent_runtime.execution_contracts import AuthorizedSnapshot, ExecutionRegistration, ExecutionFinish

ROOT = Path(__file__).resolve().parents[3]
FIXTURE = json.loads((ROOT / "packages/contracts/agent/fixtures/agent-execution.json").read_text())


def test_shared_wire_snapshot_register_and_finish():
    snapshot = AuthorizedSnapshot.model_validate(FIXTURE["authorizedSnapshot"])
    assert snapshot.members[0].model.parameter_definition_version == 3
    assert snapshot.members[0].model.parameters["temperature"] == 0
    assert "fixture-only-not-a-provider-key" not in snapshot.model_dump_json()
    assert ExecutionRegistration.model_validate(FIXTURE["register"]).lease_epoch == 1
    assert ExecutionFinish.model_validate(FIXTURE["finish"]).status == "succeeded"


def test_stored_snapshot_is_not_authorized_wire_response():
    with pytest.raises(ValidationError):
        AuthorizedSnapshot.model_validate(FIXTURE["storedSnapshot"])


def test_regression_requires_snapshot_hash_and_integer_definition_version():
    snapshot = copy.deepcopy(FIXTURE["authorizedSnapshot"])
    snapshot["members"][0]["model"]["parameterDefinitionVersion"] = "3"
    with pytest.raises(ValidationError):
        AuthorizedSnapshot.model_validate(snapshot)
    snapshot = copy.deepcopy(FIXTURE["authorizedSnapshot"])
    del snapshot["snapshotHash"]
    with pytest.raises(ValidationError):
        AuthorizedSnapshot.model_validate(snapshot)
