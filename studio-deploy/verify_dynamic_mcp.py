"""Controlled HTTP acceptance for scoped Java MCP; no vendor/business calls."""

import json
import pathlib
import urllib.request
import urllib.error
import uuid
from datetime import datetime, timezone

ROOT = pathlib.Path(__file__).resolve().parents[1]
STATE = ROOT / ".local/v2-runtime"
BASE = "http://127.0.0.1:18105"
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def request(path, token, body):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    try:
        with OPENER.open(
            urllib.request.Request(BASE + path, data=json.dumps(body).encode(), headers=headers),
            timeout=20,
        ) as response:
            return response.status, json.load(response)
    except urllib.error.HTTPError as error:
        return error.code, json.load(error)


def main():
    identity = json.loads((STATE / "service-identity.json").read_text())
    marker = "controlled-" + uuid.uuid4().hex
    body = {
        "scope": {
            "tenantId": "controlled-test",
            "workspaceId": "controlled-test",
            "applicationId": marker,
        },
        "connectionId": marker,
        "revision": "1",
        "endpoint": "http://127.0.0.1:18106/mcp",
        "approvedReadOnlyTools": ["lookup_order"],
    }
    assert request("/internal/v1/bindings", None, body)[0] == 401
    status, binding = request("/internal/v1/bindings", identity["mcpPlatformToken"], body)
    assert status == 200, ("registration", status, binding.get("error"))
    token = binding["consumerToken"]
    assert request("/internal/v1/bindings", token, body)[0] == 401
    assert request("/v1/discover", token, {"endpoint": body["endpoint"]})[0] == 403
    assert (
        request(
            "/internal/v1/bindings",
            identity["mcpPlatformToken"],
            dict(body, approvedReadOnlyTools=["delete_order"]),
        )[0]
        == 403
    )
    path = "/v1/bindings/" + marker + "/1/calls"
    call = {"operationId": marker, "tool": "lookup_order", "arguments": {"orderId": marker}}

    def count():
        return sum(
            json.loads(line).get("arguments", {}).get("orderId") == marker
            for line in (STATE / "controlled-tool-calls.jsonl").read_text().splitlines()
        )

    before = count()
    first = request(path, token, call)
    assert first[0] == 200
    assert request(path, token, call) == first
    assert count() - before == 1
    assert request(path, token, dict(call, arguments={"orderId": "changed"}))[0] == 409
    assert request(path, token, dict(call, tool="delete_order"))[0] == 403
    assert request("/v1/bindings/other/1/calls", token, call)[0] == 403
    report = {
        "at": datetime.now(timezone.utc).isoformat(),
        "mode": "controlled remote MCP fixture through Java SDK gateway",
        "result": "pass",
        "bindingId": marker,
        "checks": [
            "service-only registration",
            "independent operator read-only approval",
            "binding-scoped consumer cannot manage or cross binding",
            "actual lookup_order call",
            "duplicate operation not repeated",
            "changed request conflicts",
            "unauthorized tool denied",
        ],
    }
    output = ROOT / "output/runs/mcp" / ("dynamic-mcp-" + marker + ".json")
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps({"result": "pass", "evidence": str(output)}))


if __name__ == "__main__":
    main()
