"""Opt-in Docker Desktop smoke, never collected by pytest.

JAVA_HOME=... .venv/bin/python -B tests/manual_gateway_docker.py --local-docker \
    --build /path/to/build/studio-agent-java --node-env /private/test/node.env.private \
    --node-port 8092 --scripts

Use only a dedicated loopback test node with throwaway credentials and trusted
local Maven artifacts. The pin broker, model, MCP and platform approval are
fixtures. The Java gateway, session workers and optional script containers are real.
"""

import argparse
import base64
import hashlib
import json
import os
import re
import secrets
import select
import subprocess
import sys
import tempfile
import threading
import time
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from uuid import uuid4

import httpx

HOST = "127.0.0.1"
PREFIX = "/internal/isolated/api/v1"
ENGINES = ("agentscope", "pi", "google-adk")
MAIN = "io.agentstudio.agent.runtime.gateway.AgentRuntimeMain"
SCRIPT = b'print("script-ok-" + STUDIO_INPUT["value"])\n'
ENTRY = "main.py"
INVENTORY = [{"path": ENTRY, "sha256": hashlib.sha256(SCRIPT).hexdigest()}]


def encode(obj):
    return json.dumps(obj, separators=(",", ":")).encode()


def check(condition, description):
    if not condition:
        raise SmokeError(description)


class SmokeError(Exception):
    """Messages are fixed strings and status codes only."""


def read_test_config(path, scripts):
    check(path.is_file() and not path.is_symlink() and path.stat().st_mode & 0o077 == 0,
          "private test file required")
    keys = {"STUDIO_ENV", "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "STUDIO_SESSION_SANDBOX_TOKEN"}
    if scripts:
        keys.update({"SKILL_SANDBOX_AUTH_KEY", "SKILL_SANDBOX_APPROVED_IMAGES"})
    config = {}
    for line in path.read_text().splitlines():
        key, _, value = line.partition("=")
        if key in keys:
            check(key not in config, "duplicate test setting")
            config[key] = value
    check(config.keys() == keys and config["STUDIO_ENV"] in {"test", "development"}
          and config["STUDIO_SESSION_SANDBOX_LOCAL_DOCKER"] == "true", "test profile required")
    if scripts:
        check(re.fullmatch(r"sha256:[a-f0-9]{64}", config["SKILL_SANDBOX_APPROVED_IMAGES"]),
              "one approved test image required")
        check(config["SKILL_SANDBOX_AUTH_KEY"] != config["STUDIO_SESSION_SANDBOX_TOKEN"],
              "distinct test identities required")
    return config


class Fixture:
    def __init__(self, config, port):
        self.config = config
        self.node = f"http://{HOST}:{port}"
        self.scripts = "SKILL_SANDBOX_AUTH_KEY" in config
        self.keys = {name: secrets.token_hex(32) for name in
                     ("control", "events", "platform", "model", "mcp", "script")}
        self.tenant, self.space, self.user = (str(uuid4()) for _ in range(3))
        self.owner = f"{self.tenant}/{self.space}/{self.user}"
        self.foreign = f"{self.tenant}/{self.space}/{uuid4()}"
        self.resource = str(uuid4())
        self.package = hashlib.sha256(encode(INVENTORY)).hexdigest()
        self.failure = None

    def configure(self, port):
        self.base = f"http://{HOST}:{port}"
        self.pin = encode({"modelName": "fixture", "baseUrl": self.base + "/v1",
                           "credentialRef": "platform-version", "protocol": "openai-chat"})
        self.fingerprint = hashlib.sha256(self.pin).hexdigest()

    def reset(self):
        self.tag = secrets.token_hex(8)
        self.counts = dict.fromkeys(("pin", "credential", "model", "catalog", "mcp", "script"), 0)
        self.session = None
        self.failure = None

    def no_secrets(self, data):
        check(not any(token.encode() in data for token in
                      [*self.keys.values(), self.config["STUDIO_SESSION_SANDBOX_TOKEN"],
                       self.config.get("SKILL_SANDBOX_AUTH_KEY", "x" * 128)]), "credential in payload")

    def model(self, body):
        names = ["lookup"] + (["run_report"] if self.scripts else [])
        check(sorted(t["function"]["name"] for t in body["tools"]) == names, "tool catalog drift")
        messages = body["messages"]
        users = [m["content"] for m in messages if m["role"] == "user"]
        outputs = [m for m in messages if m["role"] == "tool"]
        index = self.counts["model"]
        check(users == ["first-" + self.tag] + (["second-" + self.tag] if index > len(names) else []),
              "user history drift")
        check(len(outputs) == min(index, len(names)), "tool history drift")
        for i, output in enumerate(outputs):
            expected = ("mcp-ok-" if i == 0 else "script-ok-") + self.tag
            check(output["tool_call_id"] == f"call_{i}" and expected in output["content"],
                  "tool response mismatch")
        self.counts["model"] += 1
        message = {"role": "assistant"}
        if index < len(names):
            message["content"] = ""
            message["tool_calls"] = [{"id": f"call_{index}", "type": "function", "function": {
                "name": names[index], "arguments": encode({"value": self.tag}).decode()}}]
        else:
            if index > len(names):
                check(any(m["role"] == "assistant" and m["content"] == "one-" + self.tag
                          for m in messages), "assistant history drift")
            message["content"] = ("one-" if index == len(names) else "two-") + self.tag
        finish = "tool_calls" if "tool_calls" in message else "stop"
        return {"choices": [{"index": 0, "message": message, "finish_reason": finish}]}

    def mcp(self, request):
        check(request["jsonrpc"] == "2.0", "MCP version")
        if request["method"] == "tools/list":
            self.counts["catalog"] += 1
            result = {"tools": [{"name": "lookup", "description": "fixture", "inputSchema": {
                "type": "object", "properties": {"value": {"type": "string"}}}}]}
        else:
            check(request["method"] == "tools/call" and request["params"] ==
                  {"name": "lookup", "arguments": {"value": self.tag}}, "MCP call mismatch")
            self.counts["mcp"] += 1
            result = {"content": [{"type": "text", "text": "mcp-ok-" + self.tag}]}
        return {"jsonrpc": "2.0", "id": request["id"], "result": result}

    def script(self, request):
        check(self.scripts and self.counts["script"] == 0, "unexpected script dispatch")
        self.counts["script"] += 1
        check(request["officialRuntimeSessionId"] == self.session and
              request["tenantId"] == self.tenant and request["workspaceId"] == self.space and
              request["userId"] == self.user and request["memberKey"] == "main" and
              request["resourceVersionId"] == self.resource and request["input"] == {"value": self.tag},
              "script owner or binding mismatch")
        spec = {
            "schemaVersion": "skill-sandbox/0.1.0", "executionId": str(uuid4()), "leaseEpoch": 1,
            "operationId": request["operationId"], "runId": request["runId"], "memberKey": "main",
            "tenantId": self.tenant, "workspaceId": self.space, "ownerUserId": self.user,
            "environmentVersionId": str(uuid4()), "resourceVersionId": self.resource,
            "image": self.config["SKILL_SANDBOX_APPROVED_IMAGES"], "entrypoint": ENTRY,
            "files": [{**INVENTORY[0], "contentBase64": base64.b64encode(SCRIPT).decode()}],
            "input": request["input"], "packageHash": self.package, "timeoutSeconds": 20,
            "maxOutputBytes": 4096, "network": {"mode": "deny", "versionId": str(uuid4())},
        }
        with httpx.Client(trust_env=False, timeout=45) as client:
            response = client.post(self.node + "/internal/sandbox/approved-executions", json=spec,
                                   headers={"X-Required-Runtime": "runc", "Authorization":
                                            "Bearer " + self.config["SKILL_SANDBOX_AUTH_KEY"]})
        check(response.status_code == 200 and response.headers.get("X-Sandbox-Runtime") == "runc",
              f"script node HTTP {response.status_code}")
        value = response.json()
        check(value["status"] == "succeeded" and value["exitCode"] == 0 and
              value["stdout"].strip() == "script-ok-" + self.tag, "unexpected script output")
        return {"output": value["stdout"]}

    def dispatch(self, handler):
        pin_path = "/internal/agent-models/" + self.fingerprint
        routes = {
            ("GET", pin_path + "/pin"): "platform",
            ("GET", pin_path): "platform",
            ("POST", "/v1/chat/completions"): "model",
            ("POST", "/mcp/fixture/1"): "mcp",
            ("POST", "/internal/agent-skills/execute"): "script",
        }
        role = routes.get((handler.command, handler.path))
        check(role and handler.headers.get_all("Authorization") == ["Bearer " + self.keys[role]],
              "unexpected fixture path or service identity")
        if role == "platform":
            if handler.path.endswith("/pin"):
                self.counts["pin"] += 1
                return self.pin
            self.counts["credential"] += 1
            return encode({"fingerprint": self.fingerprint, "apiKey": self.keys["model"]})
        size = int(handler.headers["Content-Length"])
        check(0 < size <= 1 << 20, "unexpected fixture request size")
        raw = handler.rfile.read(size)
        self.no_secrets(raw)
        return encode(getattr(self, role)(json.loads(raw)))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *_):
        pass

    def do_GET(self):
        fixture = self.server.fixture
        try:
            data = fixture.dispatch(self)
            status = 200
        except Exception as exc:
            fixture.failure = str(exc) if isinstance(exc, SmokeError) else type(exc).__name__
            data, status = b"{}", 403
        self.send_response(status)
        self.send_header("Connection", "close")
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_POST = do_GET


@contextmanager
def gateway(build, fixture):
    java = Path(os.environ["JAVA_HOME"]) / "bin/java"
    jar = build / "studio-agent-java-0.1.0.jar"
    libraries = build / "runtime-libs"
    check(java.is_file() and jar.is_file() and libraries.is_dir(), "missing Java runtime artifacts")
    env = {
        "PATH": os.defpath, "STUDIO_ENV": "test", "STUDIO_SESSION_SANDBOX_MODE": "required",
        "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER": "true", "STUDIO_SESSION_SANDBOX_URL": fixture.node,
        "STUDIO_SESSION_SANDBOX_TOKEN": fixture.config["STUDIO_SESSION_SANDBOX_TOKEN"],
        "STUDIO_AGENT_RUNTIME_TOKEN": fixture.keys["control"],
        "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN": fixture.keys["events"],
        "STUDIO_PLATFORM_RESOURCE_URL": fixture.base,
        "STUDIO_PLATFORM_RESOURCE_TOKEN": fixture.keys["platform"],
        "STUDIO_TRUSTED_MCP_ORIGIN": fixture.base,
        "STUDIO_MODEL_ALLOWED_ENDPOINTS": fixture.base + "/v1",
    }
    if fixture.scripts:
        env.update(STUDIO_SKILL_SANDBOX_ENABLED="true", STUDIO_SKILL_EXECUTION_TOKEN=fixture.keys["script"])
    with tempfile.TemporaryDirectory() as temp:
        args = [str(java), "-XX:TieredStopAtLevel=1", "-Duser.home=" + temp, "-Djava.io.tmpdir=" + temp,
                "-cp", str(jar) + os.pathsep + str(libraries / "*"), MAIN, "--host=" + HOST, "--port=0"]
        process = subprocess.Popen(args, cwd=temp, env={**env, "HOME": temp}, stdin=subprocess.DEVNULL,
                                   stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        try:
            check(select.select([process.stdout], [], [], 45)[0], "gateway start timeout")
            line = process.stdout.readline(512)
            match = re.search(rb"gateway listening on 127\.0\.0\.1:([0-9]+) ", line)
            check(match, "gateway did not start from packaged classpath")
            with httpx.Client(base_url="http://" + HOST + ":" + match.group(1).decode(),
                              trust_env=False, timeout=45) as client:
                yield client
        finally:
            process.terminate()
            try:
                process.wait(timeout=30)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
            process.stdout.close()


def exercise(client, fixture, runtime):
    fixture.reset()
    agent = str(uuid4())

    def request(method, path, status, body=None, *, foreign=False):
        headers = {"Authorization": "Bearer " + fixture.keys["control"],
                   "X-Studio-Owner": fixture.foreign if foreign else fixture.owner}
        response = client.request(method, PREFIX + path, headers=headers, json=body,
                                  params={"tenant": fixture.tenant, "namespace": fixture.space})
        check(response.status_code == status, f"{method} {path.split('/')[1]} HTTP {response.status_code}")
        fixture.no_secrets(response.content)
        return response.json()

    definition = {
        "model": "studio:" + fixture.fingerprint, "maxIters": 6, "system": "Controlled session",
        "mcpServers": [{"name": "fixture", "url": fixture.base + "/mcp/fixture/1",
                        "headers": {"Authorization": "Bearer " + fixture.keys["mcp"]},
                        "enableTools": ["lookup"]}],
    }
    if fixture.scripts:
        binding = {"name": "run_report", "description": "controlled", "memberKey": "main",
                   "resourceVersionId": fixture.resource, "packageHash": fixture.package}
        definition["definitionFiles"] = {"studio/skill-scripts.json": encode([binding]).decode()}
    request("POST", "/agents", 201, {"id": agent, "runtime": runtime, "definition": definition})
    request("GET", "/agents/" + agent, 404, foreign=True)
    request("GET", "/agents/" + agent, 200)
    request("POST", "/chats", 400, {"agentId": agent, "runtime": runtime}, foreign=True)
    other = next(engine for engine in ENGINES if engine != runtime)
    request("POST", "/chats", 400, {"agentId": agent, "runtime": other})
    chat = request("POST", "/chats", 201, {"agentId": agent, "runtime": runtime})["chat"]
    fixture.session = chat["sessionId"]
    session = "/sessions/" + fixture.session
    turns = "/chats/" + chat["id"] + "/turns"
    try:
        check(chat["runtime"] == runtime and re.fullmatch(r"sbx_[0-9a-f]{32}", fixture.session),
              "session runtime mismatch")
        request("POST", turns, 404, {"message": "denied"}, foreign=True)
        request("GET", session + "/events", 404, foreign=True)
        request("DELETE", session, 404, foreign=True)
        for prompt, answer in (("first-", "one-"), ("second-", "two-")):
            receipt = request("POST", turns, 202, {"message": prompt + fixture.tag})
            check(receipt["isolation"] == "session" and receipt["runtime"] == runtime,
                  "gateway not isolated")
            deadline = time.monotonic() + 140
            while time.monotonic() < deadline:
                events = request("GET", session + "/events", 200)["events"]
                terminal = next((event for event in events if event.get("runId") == receipt["runId"]
                                 and event["type"] in {"session.run_finished", "session.run_failed",
                                                       "session.run_cancelled"}), None)
                if terminal:
                    if terminal["type"] != "session.run_finished":
                        print(runtime, "terminal", terminal["type"], "tool_calls",
                              sum(e["type"] == "tool.call" for e in events),
                              "tool_results", sum(e["type"] == "tool.result" for e in events),
                              file=sys.stderr)
                    check(terminal["type"] == "session.run_finished" and
                          terminal["payload"]["output"] == answer + fixture.tag,
                          fixture.failure or "unexpected terminal event")
                    break
                time.sleep(.2)
            else:
                raise SmokeError("turn timeout")
        count = 3 + int(fixture.scripts)
        check(fixture.counts == dict(model=count, pin=count, credential=count, catalog=1, mcp=1,
                                     script=int(fixture.scripts)), "callback count mismatch")
    finally:
        check(request("DELETE", session, 200).get("status") == "closed", "cleanup not confirmed")
    request("GET", session + "/events", 404)
    print(runtime, "turns=2 mcp=1", f"scripts={int(fixture.scripts)}",
          "history=ok foreign=denied cleanup=closed", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local-docker", action="store_true", required=True)
    parser.add_argument("--build", type=Path, required=True)
    parser.add_argument("--node-env", type=Path, required=True)
    parser.add_argument("--node-port", type=int, required=True)
    parser.add_argument("--scripts", action="store_true")
    args = parser.parse_args()
    check(1 <= args.node_port <= 65535, "invalid loopback node port")
    config = read_test_config(args.node_env, args.scripts)
    fixture = Fixture(config, args.node_port)
    with ThreadingHTTPServer((HOST, 0), Handler) as server:
        server.fixture = fixture
        fixture.configure(server.server_port)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with gateway(args.build.resolve(), fixture) as client:
                for runtime in ENGINES:
                    try:
                        exercise(client, fixture, runtime)
                    except Exception:
                        print(runtime, "fixture_counts", fixture.counts, file=sys.stderr)
                        raise
        finally:
            server.shutdown()
            thread.join()


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        print("Gateway smoke failed:", str(error) if isinstance(error, SmokeError) else type(error).__name__,
              file=sys.stderr)
        sys.exit(1)
