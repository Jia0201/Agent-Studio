"""Offline checks for the broker/platform boundary. No Docker or network requests."""
import asyncio
import json
import secrets
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import uuid4

import pytest

from program_policy import LANGUAGES, prepare
import test_session_service as sessions
from studio_sandbox.executor import GVisorExecutor
from test_sandbox import sandbox_client, specification
from test_session_service import APPROVED, PREVIEW

node = sessions.node


def test_starter_policy_creates_distinct_offline_environments():
    base = json.loads((Path(__file__).parents[1] / "config/policy.example.json").read_text())
    images = {language: f"registry.example.invalid/{language}@sha256:{i:064x}"
              for i, language in enumerate(LANGUAGES, 1)}
    result = prepare(base, images, False)
    assert result["maxScriptMode"] == "auto"
    assert len(set(result["languagePolicies"].values())) == 4
    assert prepare(result, images, False) == result
    assert all(p["network"]["mode"] == "deny" and p["network"]["maxRequests"] == 0 for p in result["policies"])


@pytest.mark.parametrize("text,accepted", [("x" * 36000, True), ("中" * 12000, True),
                                           ("中" * 21841 + "ab", True), ("中" * 21842, False)])
async def test_input_limit_measures_compact_utf8(node, monkeypatch, text, accepted):
    spec = specification()
    spec["input"] = {"text": text}
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", spec["image"])
    execute = AsyncMock(return_value={"status": "succeeded", "exitCode": 0, "stdout": "ok"})
    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        response = await client.post(APPROVED, json=spec)
    assert response.status_code == (200 if accepted else 422)
    assert execute.await_count == int(accepted)


@pytest.mark.parametrize("headers", [{}, {PREVIEW: "1"}])
async def test_capacity_receipt_identifies_only_the_request_that_never_started(node, monkeypatch, headers):
    first, second = specification(), specification()
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_APPROVED_IMAGES", first["image"])
    started, release = asyncio.Event(), asyncio.Event()

    async def run(*_):
        started.set()
        await asyncio.wait_for(release.wait(), 3)
        return {"status": "succeeded", "exitCode": 0, "stdout": "ok"}

    execute = AsyncMock(side_effect=run)
    monkeypatch.setattr(GVisorExecutor, "execute", execute)
    async with node.http(node.skill) as client:
        running = asyncio.create_task(client.post(APPROVED, json=first))
        try:
            await asyncio.wait_for(started.wait(), 2)
            response = await client.post(APPROVED, json=second, headers=headers)
            assert response.status_code == 429
            assert response.headers["X-Sandbox-Runtime"] == "runsc"
            assert response.json() == {"executionId": second["executionId"], "error": "SANDBOX_AT_CAPACITY"}
            assert execute.await_count == 1
        finally:
            release.set()
            assert (await running).status_code == 200
        assert (await client.post(APPROVED, json=second)).status_code == 200


@pytest.mark.parametrize("origin", ["http://broker.example.invalid", "http://127.0.0.1", "https://",
                                    "https://invalid.example:bad", "https://example.invalid/?query"])
async def test_legacy_control_must_use_secure_origin_in_production(monkeypatch, tmp_path, origin):
    key = secrets.token_hex(32)
    monkeypatch.setenv("STUDIO_ENV", "production")
    monkeypatch.setenv("STUDIO_SKILL_SANDBOX_ENABLED", "true")
    monkeypatch.setenv("SKILL_SANDBOX_AUTH_KEY", key)
    monkeypatch.setenv("SKILL_SANDBOX_CONTROL_PLANE_URL", origin)
    post = AsyncMock(side_effect=AssertionError("No control callback expected"))
    monkeypatch.setattr("httpx.AsyncClient.post", post)
    async with sandbox_client(monkeypatch, tmp_path) as client:
        response = await client.request("POST", "/internal/sandbox/execute",
            headers={"Authorization": "Bearer " + key},
            json={"executionId": str(uuid4()), "grantToken": secrets.token_hex(32)})
    assert response.status_code == 503
    assert response.json()["detail"] == "SANDBOX_CONTROL_PLANE_INVALID"
    post.assert_not_awaited()
