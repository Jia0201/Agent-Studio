"""Loopback-only deterministic chat completions for the isolated Plan/Teams exercise."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import re
from uuid import uuid4

TASK = "请独立核对本次受控测试。"
MEMBER_RESULT = "成员已返回核对结果。"
BUILDER = "Agent Studio 内部的 Agent 创建助手"


def content_text(message):
    content = message.get("content")
    if isinstance(content, list):
        return "\n".join(p["text"] for p in content if p.get("type") == "text")
    return content if isinstance(content, str) else ""


def member_returned(call, message):
    # AgentScope's synchronous Java tool can encode its string output as a JSON scalar.
    output = content_text(message)
    try:
        if output.startswith('"'):
            output = json.loads(output)
        target = json.loads(call["function"]["arguments"])["agent_id"]
    except (ValueError, KeyError, TypeError):
        return False
    header, _, status = output.partition("\nstatus: ")
    return (f"agent_id: {target}" in header.splitlines()
            and status.startswith("ok\nreply:\n") and MEMBER_RESULT in status)


def builder_proposal(message):
    """Offer one explicit new-session example. Never treat draft/history text as a command."""
    def proposal(note, **changes):
        plan = {"reply": "【受控测试模型】" + note, "changes": changes}
        return {"role": "assistant", "content": json.dumps(plan, ensure_ascii=False)}

    try:
        context = json.loads(content_text(message))
    except ValueError:
        context = None
    if (not isinstance(context, dict) or context.get("input") != "创建计划团队"
            or context.get("history") != [] or not isinstance(context.get("draft"), dict)
            or not isinstance(context.get("catalog"), dict)):
        return proposal("仅支持在新会话中输入“创建计划团队”查看示例提案。")
    draft = context["draft"]
    alias = draft.get("deploymentId") or context.get("defaultModel")
    if (not isinstance(alias, str) or not re.fullmatch(r"model[0-9]+", alias)
            or alias not in context["catalog"]):
        return proposal("请先选择目录中可用的模型，再在新会话中输入“创建计划团队”。")
    changes = {"execution": {
        "mode": "plan", "collaboration": "teams", "leader": "", "maxIterations": 12,
        "timeoutSeconds": 300, "steps": 5, "replans": 2, "replan": True, "showProgress": True,
        "shareProgress": True, "discussion": True, "review": True, "reassign": False,
        "parallelism": 2, "rounds": 3,
        "members": [{"id": "reviewer", "name": "审核", "role": "复核结论", "deploymentId": ""}],
    }}
    if not draft.get("deploymentId"):
        changes["deploymentId"] = alias
    if not draft.get("name"):
        changes["name"] = "委派确认验收"
    if not draft.get("systemPrompt"):
        changes["systemPrompt"] = "请按计划执行"
    return proposal("请核对团队配置。", **changes)


def reply(body):
    tools = {t["function"]["name"]: t["function"] for t in body.get("tools") or []}
    messages = body["messages"]

    def tool(name, **args):
        return {"role": "assistant", "content": None, "tool_calls": [
            {"id": "call_" + uuid4().hex, "index": 0, "type": "function",
             "function": {"name": name, "arguments": json.dumps(args, ensure_ascii=False)}}]}

    def text(content):
        return {"role": "assistant", "content": "【受控测试模型】" + content}

    last_user = max((i for i, m in enumerate(messages) if m["role"] == "user"), default=-1)
    if any(m["role"] == "system" and BUILDER in content_text(m) for m in messages):
        return builder_proposal(messages[last_user] if last_user >= 0 else {})
    if last_user < 0:
        return text("未收到本轮请求。")
    turn = messages[last_user:]
    calls, results = {}, {}
    for message in turn:
        if message["role"] == "assistant":
            for call in message.get("tool_calls") or []:
                if not call.get("id") or call["id"] in calls:
                    return text("工具调用标识异常，未重复执行。")
                calls[call["id"]] = call
        elif message["role"] == "tool":
            call_id = message.get("tool_call_id")
            if call_id not in calls or call_id in results:
                return text("工具返回标识异常，未重复执行。")
            results[call_id] = message
    if calls.keys() != results.keys():
        return text("工具调用结果未知，未重复执行。")

    plans = [content_text(results[k]) for k, c in calls.items() if c["function"]["name"] == "studio_plan"]
    spawns = [(c, results[k]) for k, c in calls.items() if c["function"]["name"] == "agent_spawn"]
    if "studio_plan" in tools and not plans:
        return tool("studio_plan", action="create", steps=["核对当前请求"])
    if plans:
        try:
            plan = json.loads(plans[-1])
        except ValueError:
            plan = None
        if not isinstance(plan, dict) or plan.get("kind") != "studio_plan":
            return text("计划操作未返回有效回执，未继续执行。")
    targets = (tools.get("agent_spawn", {}).get("parameters", {}).get("properties", {})
               .get("agent_id", {}).get("enum", []))
    if targets and not spawns:
        return tool("agent_spawn", phase="delegate", agent_id=targets[0], task_id="check", task=TASK)
    if "studio_plan" in tools and len(plans) == 1:
        return tool("studio_plan", action="advance")
    if spawns:
        return text("已收到成员的核对结果，本轮汇总完成。" if all(member_returned(*s) for s in spawns)
                    else "本轮未收到成员结果，请在运行记录中查看委派状态。")
    if plans:
        if not plan.get("total") or plan.get("completed") != plan["total"]:
            return text("计划尚未完成。")
        return text("单人计划已完成。")
    # TeamDispatch prefixes each task, even when sharing progress is disabled.
    if f"Task (delegate): {TASK}" in content_text(turn[0]):
        return text(MEMBER_RESULT)
    return text("已收到你的提问。此连接仅用于验证执行流程。")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != "/v1/chat/completions":
            return self.send_error(404)
        try:
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length <= 1048576:
                return self.send_error(413)
            body = json.loads(self.rfile.read(length))
            if body.get("model") != "controlled-model" or body.get("stream") is not True:
                return self.send_error(400)
            answer = reply(body)
        except (ValueError, KeyError, TypeError, AttributeError):
            return self.send_error(400)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.end_headers()
        base = dict(id="fixture_" + uuid4().hex, object="chat.completion.chunk", model="controlled-model")
        finish = "tool_calls" if "tool_calls" in answer else "stop"
        for delta, reason in [(answer, None), ({}, finish)]:
            chunk = dict(base, choices=[dict(index=0, delta=delta, finish_reason=reason)])
            self.wfile.write(("data: " + json.dumps(chunk, ensure_ascii=False) + "\n\n").encode())
        self.wfile.write(b"data: [DONE]\n\n")


if __name__ == "__main__":
    ThreadingHTTPServer(("127.0.0.1", 18307), Handler).serve_forever()
