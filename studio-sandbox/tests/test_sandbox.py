"""不启动 Docker、不调用外网的安全合同测试，不等同于 gVisor 部署验证。"""

import base64
import copy
import hashlib
import json
from contextlib import asynccontextmanager
from uuid import uuid4

import pytest
import httpx
from pydantic import ValidationError

from studio_sandbox.app import create_app
from studio_sandbox.contracts import ExecutionSpec, NetworkPolicy, PackageFile
from studio_sandbox.executor import GVisorExecutor
from studio_sandbox.gateway import ApprovedGateway, SandboxRejected, public_address


def specification():
    content = b'print("sandbox contract")'
    files = [{"path": "scripts/main.py", "contentBase64": base64.b64encode(content).decode(),
              "sha256": hashlib.sha256(content).hexdigest()}]
    inventory = [{"path": files[0]["path"], "sha256": files[0]["sha256"]}]
    return {"schemaVersion": "skill-sandbox/0.1.0", "executionId": str(uuid4()),
        "operationId": str(uuid4()), "leaseEpoch": 1, "tenantId": str(uuid4()), "workspaceId": str(uuid4()),
        "ownerUserId": str(uuid4()), "runId": str(uuid4()), "memberKey": "main",
        "resourceVersionId": str(uuid4()), "environmentVersionId": str(uuid4()),
        "packageHash": hashlib.sha256(json.dumps(inventory, separators=(",", ":")).encode()).hexdigest(),
        "image": "studio/skill-python@sha256:" + "a" * 64, "entrypoint": "scripts/main.py", "files": files,
        "input": {}, "network": {"versionId": str(uuid4()), "mode": "deny"}}


@pytest.mark.parametrize("path", ["/etc/passwd", "../main.py", "a/../main.py", "a//main.py", ".env", "a\\main.py", "a\n.py"])
def test_package_path_cannot_escape_or_alias(path):
    data = specification()["files"][0]
    data["path"] = path
    with pytest.raises(ValidationError):
        PackageFile.model_validate(data)


def test_hash_entrypoint_and_foreign_fields_are_checked():
    data = specification()
    assert ExecutionSpec.model_validate(data).files[0].content() == b'print("sandbox contract")'
    for change in ({"packageHash": "b" * 64}, {"entrypoint": "outside.py"}, {"apiKey": "must-not-enter"}):
        with pytest.raises(ValidationError):
            ExecutionSpec.model_validate({**data, **change})
    damaged = copy.deepcopy(data)
    damaged["files"][0]["sha256"] = "c" * 64
    with pytest.raises(ValidationError):
        ExecutionSpec.model_validate(damaged)


async def test_non_linux_refuses_without_running_any_command(monkeypatch):
    engine = GVisorExecutor(set())
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Darwin")
    with pytest.raises(SandboxRejected, match="REQUIRES_LINUX_GVISOR"):
        await engine.preflight(ExecutionSpec.model_validate(specification()))


async def test_unapproved_image_cannot_trigger_docker_or_pull(monkeypatch):
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    engine = GVisorExecutor(set())
    with pytest.raises(SandboxRejected, match="ENVIRONMENT_NOT_APPROVED"):
        await engine.preflight(ExecutionSpec.model_validate(specification()))


async def test_missing_runtime_does_not_fallback_to_runc(monkeypatch):
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    spec = ExecutionSpec.model_validate(specification())
    engine = GVisorExecutor({spec.image})
    calls = []

    async def command(*args, **kwargs):
        calls.append(args)
        return json.dumps({"runc": {"path": "runc"}})

    monkeypatch.setattr(engine, "command", command)
    with pytest.raises(SandboxRejected, match="GVISOR_UNAVAILABLE"):
        await engine.preflight(spec)
    assert len(calls) == 1


@pytest.mark.parametrize("arguments", [["--network=host"], ["-network=host"],
                                      ["--network", "host"], ["-network", "host"]])
async def test_host_network_runtime_settings_are_rejected_before_image_or_container(monkeypatch, arguments):
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    spec = ExecutionSpec.model_validate(specification())
    engine = GVisorExecutor({spec.image})
    calls = []

    async def command(*args, **kwargs):
        calls.append(args)
        return json.dumps({"runsc": {"path": "/usr/local/bin/runsc", "runtimeArgs": arguments}})

    monkeypatch.setattr(engine, "command", command)
    with pytest.raises(SandboxRejected, match="HOST_NETWORK_FORBIDDEN"):
        await engine.preflight(spec)
    assert [call[0] for call in calls] == ["info"]


@pytest.mark.parametrize("runtime", [{"path": "/usr/local/bin/not-runsc"},
                                    {"path": "runc"}, {"path": "runsc", "runtimeArgs": "--network=host"}])
async def test_runtime_name_is_not_substring_and_arguments_are_typed(monkeypatch, runtime):
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    spec = ExecutionSpec.model_validate(specification())
    engine = GVisorExecutor({spec.image})

    async def command(*args, **kwargs):
        assert args[0] == "info"
        return json.dumps({"runsc": runtime})

    monkeypatch.setattr(engine, "command", command)
    with pytest.raises(SandboxRejected):
        await engine.preflight(spec)


@pytest.mark.parametrize("volumes", [{"/data": {}}, {}, None])
async def test_preflight_rejects_anonymous_image_volumes_without_starting_container(monkeypatch, volumes):
    monkeypatch.setattr("studio_sandbox.executor.platform.system", lambda: "Linux")
    spec = ExecutionSpec.model_validate(specification())
    engine = GVisorExecutor({spec.image})
    calls = []

    async def command(*args, **kwargs):
        calls.append(args)
        return json.dumps({"runsc": {"path": "runsc"}} if args[0] == "info" else {"Volumes": volumes})

    monkeypatch.setattr(engine, "command", command)
    if volumes:
        with pytest.raises(SandboxRejected, match="IMAGE_VOLUMES_FORBIDDEN"):
            await engine.preflight(spec)
    else:
        await engine.preflight(spec)
    assert [call[0] for call in calls] == ["info", "image"]


def test_fixed_container_command_has_no_network_host_mounts_or_shell():
    spec = ExecutionSpec.model_validate(specification())
    arguments = GVisorExecutor({spec.image}).create_arguments(spec, "/tmp/test-package", "test-only")
    assert {"--runtime=runsc", "--network=none", "--read-only", "--pull=never", "--cap-drop=ALL",
            "--security-opt=no-new-privileges:true", "--memory=512m", "--pids-limit=64"} <= set(arguments)
    assert "--privileged" not in arguments
    assert not any("docker.sock" in argument for argument in arguments)
    assert arguments[-4:] == [spec.image, "-I", "-B", "/opt/studio/runner.py"]
    assert all(argument not in {"sh", "bash", "-c"} for argument in arguments)


async def test_gateway_default_deny_never_resolves_or_fetches():
    events = []
    async def report(event):
        events.append(event)
    gateway = ApprovedGateway(NetworkPolicy.model_validate({"versionId": str(uuid4())}), report)
    with pytest.raises(SandboxRejected, match="DISABLED"):
        await gateway.request({"url": "https://example.com", "method": "GET"})
    assert events == []


@pytest.mark.parametrize("url", ["http://example.com", "https://other.example.com", "https://example.com:8080",
    "https://user:pass@example.com", "https://example.com/#fragment", "https://127.0.0.1"])
async def test_gateway_rejects_bypassing_exact_https_policy(url):
    async def report(_event):
        raise AssertionError("不应发出网络事件")
    gateway = ApprovedGateway(NetworkPolicy.model_validate({"versionId": str(uuid4()),
        "mode": "approved_https", "allowedHosts": ["example.com"]}), report)
    with pytest.raises(SandboxRejected, match="URL_NOT_ALLOWED"):
        await gateway.request({"url": url, "method": "GET"})


async def test_dns_rebinding_private_and_mixed_answers_are_rejected(monkeypatch):
    class Loop:
        async def getaddrinfo(self, *_args, **_kwargs):
            return [(2, 1, 6, "", ("93.184.215.14", 443)), (2, 1, 6, "", ("169.254.169.254", 443))]
    monkeypatch.setattr("studio_sandbox.gateway.asyncio.get_running_loop", lambda: Loop())
    with pytest.raises(SandboxRejected, match="NOT_PUBLIC"):
        await public_address("example.com")


async def test_approved_gateway_pins_address_records_actual_response_and_enforces_quota(monkeypatch):
    events, requests = [], []
    class ResponseBody(httpx.AsyncByteStream):
        async def __aiter__(self):
            yield b"approved content"

    async def report(event):
        events.append(event)
    async def address(_host):
        return "93.184.215.14"
    async def upstream(request):
        requests.append(request)
        return httpx.Response(200, stream=ResponseBody(), headers={"content-type": "text/plain", "set-cookie": "private"})
    original_client = httpx.AsyncClient
    monkeypatch.setattr("studio_sandbox.gateway.public_address", address)
    monkeypatch.setattr("studio_sandbox.gateway.httpx.AsyncClient", lambda **kwargs:
                        original_client(transport=httpx.MockTransport(upstream), **kwargs))
    gateway = ApprovedGateway(NetworkPolicy.model_validate({"versionId": str(uuid4()),
        "mode": "approved_https", "allowedHosts": ["example.com"], "maxRequests": 1}), report)
    result = await gateway.request({"url": "https://example.com/reference", "method": "GET"})
    assert base64.b64decode(result["bodyBase64"]) == b"approved content"
    assert result["status"] == 200 and "set-cookie" not in result
    assert requests[0].url.host == "93.184.215.14"
    assert requests[0].headers["host"] == "example.com"
    assert requests[0].headers["accept-encoding"] == "identity"
    assert requests[0].extensions["sni_hostname"] == "example.com"
    assert [event["type"] for event in events] == ["egress.started", "egress.completed"]
    with pytest.raises(SandboxRejected, match="QUOTA_EXCEEDED"):
        await gateway.request({"url": "https://example.com/reference", "method": "GET"})
    assert len(requests) == 1


async def test_gateway_rejects_redirect_instead_of_forwarding_auth_or_following(monkeypatch):
    events = []
    async def report(event):
        events.append(event)
    async def address(_host):
        return "93.184.215.14"
    async def upstream(_request):
        return httpx.Response(302, headers={"location": "http://169.254.169.254/latest/meta-data/"})
    original_client = httpx.AsyncClient
    monkeypatch.setattr("studio_sandbox.gateway.public_address", address)
    monkeypatch.setattr("studio_sandbox.gateway.httpx.AsyncClient", lambda **kwargs:
                        original_client(transport=httpx.MockTransport(upstream), **kwargs))
    gateway = ApprovedGateway(NetworkPolicy.model_validate({"versionId": str(uuid4()),
        "mode": "approved_https", "allowedHosts": ["example.com"]}), report)
    with pytest.raises(SandboxRejected, match="REDIRECT_NOT_ALLOWED"):
        await gateway.request({"url": "https://example.com/reference", "method": "GET"})
    assert len(events) == 1


async def test_gateway_does_not_fetch_if_platform_event_ack_fails(monkeypatch):
    async def report(_event):
        raise SandboxRejected("STALE_LEASE")

    async def address(_host):
        return "93.184.215.14"

    def no_client(**_kwargs):
        raise AssertionError("未取得持久事件确认时不得创建上游连接")

    monkeypatch.setattr("studio_sandbox.gateway.public_address", address)
    monkeypatch.setattr("studio_sandbox.gateway.httpx.AsyncClient", no_client)
    gateway = ApprovedGateway(NetworkPolicy.model_validate({"versionId": str(uuid4()),
        "mode": "approved_https", "allowedHosts": ["example.com"]}), report)
    with pytest.raises(SandboxRejected, match="STALE_LEASE"):
        await gateway.request({"url": "https://example.com/reference", "method": "GET"})


async def test_gateway_rejects_encoded_response_before_reading_or_decoding(monkeypatch):
    events = []

    async def report(event):
        events.append(event)

    async def address(_host):
        return "93.184.215.14"

    class UntrustedBody(httpx.AsyncByteStream):
        async def __aiter__(self):
            raise AssertionError("拒绝压缩响应时不得读取或解码正文")
            yield b""

    async def upstream(_request):
        return httpx.Response(200, headers={"content-encoding": "gzip"}, stream=UntrustedBody())

    original_client = httpx.AsyncClient
    monkeypatch.setattr("studio_sandbox.gateway.public_address", address)
    monkeypatch.setattr("studio_sandbox.gateway.httpx.AsyncClient", lambda **kwargs:
                        original_client(transport=httpx.MockTransport(upstream), **kwargs))
    gateway = ApprovedGateway(NetworkPolicy.model_validate({"versionId": str(uuid4()),
        "mode": "approved_https", "allowedHosts": ["example.com"]}), report)
    with pytest.raises(SandboxRejected, match="COMPRESSED_RESPONSE_NOT_ALLOWED"):
        await gateway.request({"url": "https://example.com/reference", "method": "GET"})
    assert [event["type"] for event in events] == ["egress.started"]


@asynccontextmanager
async def sandbox_client(monkeypatch, tmp_path):
    monkeypatch.setenv("STUDIO_SANDBOX_WORKSPACE_ROOT", str(tmp_path / "store"))
    app = create_app()
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://testserver") as client:
            yield client


async def test_service_auth_and_missing_platform_binding_fail_closed(monkeypatch, tmp_path):
    monkeypatch.setenv("SKILL_SANDBOX_AUTH_KEY", "test-only-internal-identity-00000000")
    monkeypatch.delenv("SKILL_SANDBOX_CONTROL_PLANE_URL", raising=False)
    async with sandbox_client(monkeypatch, tmp_path) as client:
        body = {"executionId": str(uuid4()), "grantToken": "test-only-scoped-grant-000000000000"}
        assert (await client.post("/internal/sandbox/execute", json=body)).status_code == 401
        response = await client.post("/internal/sandbox/execute", json=body,
            headers={"Authorization": "Bearer test-only-internal-identity-00000000"})
        assert response.status_code == 503
        assert response.json()["detail"] == "SANDBOX_CONTROL_PLANE_NOT_CONFIGURED"
        invalid = await client.post("/internal/sandbox/execute", json={**body, "apiKey": "never-echo-this"},
            headers={"Authorization": "Bearer test-only-internal-identity-00000000"})
        assert invalid.status_code == 422
        assert "never-echo-this" not in invalid.text
