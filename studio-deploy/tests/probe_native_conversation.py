#!/usr/bin/env python3
"""Exercise the local Java platform with a new, retained, controlled-test Agent.

python3 studio-deploy/tests/probe_native_conversation.py --engine managed
Repeat with --engine pi or --engine google-adk for single-member gateway sessions.
Each invocation submits one synthetic message. No vendor, UI or delegation claim.
"""

import argparse
from http.client import HTTPConnection, HTTPException
import json
import os
from pathlib import Path
import re
import stat
import sys
import time
import uuid


STATE = Path(__file__).resolve().parents[2] / ".local/v2-runtime"
ENGINES = {
    "managed": "agentscope-service-java-2.0.5",
    "pi": "pi-agent-java-0.1.0",
    "google-adk": "google-adk-java-1.16.0",
}
MODEL = {"id": "controlled-model", "revision": "1"}
ANSWER = "受控模型回复：已收到消息。"


class ProbeError(Exception):
    pass


def check(condition, reason):
    if not condition:
        raise ProbeError(reason)


def identifier(value):
    check(isinstance(value, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,128}", value), "invalid ID")
    return value


def controlled_identity():
    # No administrator bootstrap, account passwords, model keys or fallback identity.
    with os.fdopen(os.open(STATE / "principals.json", os.O_RDONLY | os.O_NOFOLLOW)) as stream:
        meta = os.fstat(stream.fileno())
        check(stat.S_ISREG(meta.st_mode) and meta.st_uid == os.geteuid()
              and not meta.st_mode & 0o077 and meta.st_size <= 65536, "unsafe principal file")
        matches = [entry for entry in json.load(stream)
                   if all(entry.get(field) == "controlled-test"
                          for field in ("tenantId", "workspaceId", "userId"))]
    check(len(matches) == 1 and re.fullmatch(r"[!-~]{32,4096}", matches[0]["token"]),
          "missing unique controlled-test principal")
    return matches[0]["token"]


def request(method, path, *, body=None, expected=200, token=None, port=18100):
    # HTTPConnection never follows redirects or retries an ambiguous POST.
    headers = {"Accept": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if method == "POST":
        headers.update({"Content-Type": "application/json", "Idempotency-Key": uuid.uuid4().hex})
    conn = HTTPConnection("127.0.0.1", port, timeout=90)
    try:
        conn.request(method, path, json.dumps(body).encode() if body is not None else None, headers)
        response = conn.getresponse()
        data = response.read(4 * 1024 * 1024 + 1)
        check(len(data) <= 4 * 1024 * 1024, "response too large")
        if response.status != expected:
            code = ""
            try:
                detail = json.loads(data)
                if isinstance(detail, dict):
                    code = detail.get("code") or detail.get("error")
            except ValueError:
                pass
            if not isinstance(code, str) or not re.fullmatch(r"[A-Z][A-Z_0-9]{2,96}", code):
                code = "UNEXPECTED_RESPONSE"
            raise ProbeError(f"HTTP {response.status} {code}")
        return json.loads(data)
    finally:
        conn.close()


def definition(engine, marker):
    def member(key, name, targets):
        return {"key": key, "name": name, "model": MODEL, "systemPrompt": "请直接用文字回答。",
                "parameters": {"temperature": 0}, "skills": [], "mcpBindings": [], "allowTargets": targets}

    managed = engine == "managed"
    members = [member("main", "主智能体", ["analyst"] if managed else [])]
    if managed:
        members.append(member("analyst", "分析员", []))
    return {"schemaVersion": "agent-definition/1", "name": f"受控联调 {engine} {marker[:8]}",
            "runtime": "agentscope" if managed else engine, "entryMemberKey": "main", "members": members,
            "limits": {"maxIterations": 8, "timeoutMs": 120000}}


def verify_route(session, engine, saved):
    check(session["agentId"] == saved["id"] and session["configurationRevision"] == saved["revision"],
          "session revision mismatch")
    check(session["engine"] == ENGINES[engine], "engine mismatch")
    control, runtime = session["officialSessionId"], session["officialRuntimeSessionId"]
    check(control and runtime, "missing service session IDs")
    if engine == "managed":
        check(session.get("runner") == "managed" and
              not any(item.startswith(("exec_", "sbx_")) for item in (control, runtime)),
              "expected native AgentScope session")
    else:
        check(control == runtime and re.fullmatch(r"exec_[0-9a-f]{32}", control)
              and not session.get("runner"), "expected execution gateway session")


def event_type(event):
    return event.get("type") or event.get("eventType")


def verify_events(events, receipt, text, engine):
    """Only a matched input receipt and a single root turn can prove this request."""
    root = [event for event in sorted(events, key=lambda item: int(item["seq"]))
            if not event.get("source") and not event["payload"].get("source")
            and not event["payload"].get("member_instance_id")]
    kinds = [event_type(event) for event in root]
    check(not set(kinds).intersection({"session.error", "session.interrupted", "session.status_terminated",
                                       "session.run_failed", "session.run_cancelled"}), "run failed or interrupted")
    if "session.run_started" not in kinds:
        return None
    start = kinds.index("session.run_started")
    if "session.status_idle" not in kinds[start:]:
        return None
    check(kinds.count("user.message") == kinds.count("session.run_started") == 1, "ambiguous turn")
    message = root[kinds.index("user.message")]
    check(str(message["seq"]) == str(receipt["inputEventSeq"]) and message["payload"]["text"] == text
          and (not receipt.get("inputEventId") or message["id"] == receipt["inputEventId"]),
          "message does not match the accepted input")
    meta = root[start]["payload"]
    run_id = identifier(meta["run_id"])
    if engine == "managed":
        check(int(root[start]["seq"]) == int(message["seq"]) + 2
              and kinds[start-1] == "session.status_running"
              and int(root[start-1]["seq"]) == int(message["seq"]) + 1, "missing managed admission sequence")
    else:
        check(receipt["runId"] == run_id == message["payload"]["run_id"]
              and meta["runtime"] == engine and meta["engine"] == ENGINES[engine],
              "gateway event does not match the selected engine or turn")
    check(all(event["payload"].get("run_id") in (None, "", run_id) for event in root[start:]),
          "conflicting run evidence")
    turn = kinds[start:]
    turn = turn[:turn.index("session.status_idle")]
    check("span.model_request_start" in turn and "span.model_request_end" in turn
          and turn.index("span.model_request_start") < turn.index("span.model_request_end")
          and turn.count("span.model_request_start") == turn.count("span.model_request_end"),
          "missing model request or completion evidence")
    messages = [root[start+i]["payload"].get("text") for i, kind in enumerate(turn) if kind == "agent.message"]
    check(messages and messages[-1] == ANSWER, "controlled output mismatch")
    return {"runId": run_id, "modelCalls": turn.count("span.model_request_end"), "outputMatched": True}


def probe(engine, report):
    check(request("GET", "/healthz", port=18107).get("profile") == "controlled-test",
          "controlled model unavailable")
    check(request("GET", "/healthz").get("service") == "studio-platform-java", "not the Java platform")
    token = controlled_identity()
    marker = uuid.uuid4().hex
    text = "介绍一下你的核心能力与适用场景。受控验证 " + marker
    report["stage"] = "create-agent"
    draft = definition(engine, marker)
    saved = request("POST", "/v2/agents", token=token, body=draft, expected=201)
    report["agentId"] = identifier(saved["id"])
    check(saved["revision"] == "1" and saved["definition"]["members"] == draft["members"],
          "unexpected saved configuration")
    report["stage"] = "create-session"
    session = request("POST", "/v2/sessions", token=token, expected=201,
                      body={"agentId": saved["id"], "configurationRevision": saved["revision"]})
    report["sessionId"] = identifier(session["id"])
    verify_route(session, engine, saved)
    report["engine"] = session["engine"]
    path = "/v2/sessions/" + report["sessionId"]
    report["stage"] = "submit-once"
    receipt = request("POST", path + "/messages", token=token, body={"text": text}, expected=202)
    check(str(receipt["inputEventSeq"]).isdigit() and int(receipt["inputEventSeq"]) > 0,
          "no authoritative submission receipt")
    report["inputEventSeq"] = str(receipt["inputEventSeq"])
    report["stage"] = "wait-for-evidence"
    deadline = time.monotonic() + 125
    while time.monotonic() < deadline:
        evidence = request("GET", path + "/evidence", token=token)
        check(evidence["session"] == session
              and evidence["configuration"]["contentSha256"] == saved["contentSha256"],
              "session or revision changed")
        result = verify_events(evidence["runtimeEvents"], receipt, text, engine)
        if result:
            break
        time.sleep(2)
    else:
        raise ProbeError("no terminal evidence within deadline")
    report.update(result)
    report["stage"] = "read-back"
    check(request("GET", path, token=token) == session, "could not recover session")
    check(verify_events(request("GET", path + "/evidence", token=token)["runtimeEvents"],
                        receipt, text, engine) == result, "could not recover run")
    report.update(stage="complete", readBack=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--engine", required=True, choices=ENGINES)
    args = parser.parse_args()
    report = {"profile": "controlled-test", "requested": args.engine, "stage": "preflight"}
    try:
        probe(args.engine, report)
    except (ProbeError, OSError, HTTPException, ValueError, TypeError, KeyError, AttributeError) as error:
        report["error"] = str(error) if isinstance(error, ProbeError) else type(error).__name__
        report["result"] = "failed-no-replay"
        print(json.dumps(report), file=sys.stderr)
        return 1
    print(json.dumps(report | {"result": "pass"}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
