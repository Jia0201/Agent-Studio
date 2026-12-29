"""Offline code tools use a separate, read-only JSON input, never interpolation."""
import json
from pathlib import Path

import pytest
from pydantic import ValidationError

import test_sandbox_files as broker
from studio_sandbox.contracts import ApprovedExecutionSpec
from studio_sandbox.executor import GVisorExecutor
from studio_sandbox.gateway import SandboxRejected
from test_programs import program

client, docker = broker.client, broker.docker


def spec(entry: str, arguments: dict, *, marked: bool = True) -> ApprovedExecutionSpec:
    job = program(entry, "synthetic source", None)
    for key in ("workspaceKey", "attachments", "collectArtifacts"):
        job.pop(key)
    job["input"] = arguments
    result = ApprovedExecutionSpec.model_validate(job)
    result._program = marked
    return result


@pytest.mark.parametrize("entry", ["main.py", "main.cjs", "Main.java"])
@pytest.mark.parametrize("values", [{}, {"name": "李华", "comment": "\n\"$", "a": [0, None, False]}])
def test_input_is_frozen_separately(tmp_path: Path, entry: str, values: dict):
    root = tmp_path / "skill"
    engine = GVisorExecutor(set())
    job = spec(entry, {"toolArguments": values})
    envelope, snapshot = engine._stage_script(job, root)
    args = root / ".studio-tool-input.json"
    assert json.loads(args.read_text()) == values
    assert args.stat().st_mode & 0o777 == 0o444
    assert (root / entry).read_text() == "synthetic source"
    assert envelope["input"] == {} and snapshot is None
    assert engine.script_mounts(job, root) == {"/skill": root}
    root.chmod(0o755)


@pytest.mark.parametrize("marked,values", [(True, {}), (False, {"toolArguments": {"a": "ordinary skill"}})])
def test_old_job_is_unchanged(tmp_path: Path, marked: bool, values: dict):
    root = tmp_path / "skill"
    job = spec("main.py", values, marked=marked)
    envelope, _ = GVisorExecutor(set())._stage_script(job, root)
    assert envelope["input"] == values
    assert not (root / ".studio-tool-input.json").exists()
    root.chmod(0o755)


@pytest.mark.parametrize("entry,values", [
    ("main.sh", {"toolArguments": {}}),
    ("main.py", {"toolArguments": None}),
    ("main.py", {"toolArguments": {"value": "片" * 6000}}),
    ("main.cjs", {"toolArguments": []}),
    ("Main.java", {"toolArguments": {}, "path": "custom"}),
])
def test_reject_invalid_tool_input(tmp_path: Path, entry: str, values: dict):
    with pytest.raises(SandboxRejected):
        GVisorExecutor(set())._stage_script(spec(entry, values), tmp_path / "skill")


@pytest.mark.parametrize("value", [float("nan"), "\ud800"])
def test_invalid_json_rejected_before_staging_and_if_input_mutated(tmp_path: Path, value):
    root = tmp_path / "skill"
    with pytest.raises(ValidationError):
        spec("main.py", {"toolArguments": {"value": value}})
    job = spec("main.py", {"toolArguments": {}})
    job.input["toolArguments"]["value"] = value
    with pytest.raises(SandboxRejected):
        GVisorExecutor(set())._stage_script(job, root)
    assert not root.exists()


def test_workspace_cannot_be_combined_with_tool_input(tmp_path: Path):
    data = program("main.py", "synthetic source", "0" * 64)
    data["input"] = {"toolArguments": {}}
    job = ApprovedExecutionSpec.model_validate(data)
    job._program = True
    with pytest.raises(SandboxRejected):
        GVisorExecutor(set())._stage_script(job, tmp_path / "skill")


@pytest.mark.parametrize("entry,language", [("main.py", "python"), ("main.cjs", "node"), ("Main.java", "java")])
@pytest.mark.parametrize("case", ["normal", "wrong_image", "writable"])
async def test_broker_checks_the_actual_language_and_mount(client, docker, monkeypatch, entry, language, case):
    """Keep the real broker and executor, replacing only the container transport."""
    job = spec(entry, {"toolArguments": {"name": "李华"}})
    command = GVisorExecutor.command

    async def labelled(engine, *args):
        if args[-1] == "{{json .Config.Labels}}":
            return json.dumps({"studio.program": "shell" if case == "wrong_image" else language})
        return await command(engine, *args)

    monkeypatch.setattr(GVisorExecutor, "command", labelled)
    docker.writable = case == "writable"
    result = await client.post(broker.ROUTE, headers={"X-Studio-Program": "1", "X-Required-Runtime": "runsc"},
                               json=job.model_dump(by_alias=True, mode="json", exclude_unset=True))
    if case != "normal":
        assert result.status_code == 502
        assert "start" not in docker.events
        return
    assert result.status_code == 200
    assert docker.envelope == {"input": {}, "entrypoint": entry}
    assert [m["Destination"] for m in docker.mounts] == ["/skill"]
    assert docker.events.count("start") == 1 and docker.events[-1] == "rm"
    assert not any(p.exists() for p in docker.paths)
