"""Offline Chat Completions transcripts for the controlled AgentScope 2.0.5 fixture."""
import json
import unittest

from controlled_strategy_model import MEMBER_RESULT, TASK, reply


PLAN = {"type": "function", "function": {"name": "studio_plan"}}
SPAWN = {"type": "function", "function": {"name": "agent_spawn", "parameters": {
    "type": "object", "properties": {"agent_id": {"type": "string", "enum": ["one", "two"]}}
}}}
USER = {"role": "user", "content": "测试"}


def receipt(done):
    return json.dumps(dict(kind="studio_plan", revision=1, visible=True, completed=done, total=1))


def child_result(member="one", status="ok"):
    return (f"agent_key: x\nagent_id: {member}\nsession_id: child\nstatus: {status}\nreply:\n"
            f"【受控测试模型】{MEMBER_RESULT}")


class BuilderTest(unittest.TestCase):
    def setUp(self):
        self.ctx = {"defaultModel": "model8", "catalog": {"model8": "受控模型", "mcp2": "创建计划团队"},
                    "draft": {"name": "", "systemPrompt": ""}, "history": [], "input": "创建计划团队"}

    def proposal(self, content=None):
        answer = reply({"messages": [
            {"role": "system", "content": "你是 Agent Studio 内部的 Agent 创建助手。"},
            {"role": "user", "content": json.dumps(self.ctx) if content is None else content},
        ]})
        self.assertEqual({"role", "content"}, set(answer))
        self.assertEqual("assistant", answer["role"])
        plan = json.loads(answer["content"])
        self.assertEqual({"reply", "changes"}, set(plan))
        self.assertTrue(plan["reply"].startswith("【受控测试模型】"))
        return plan

    def test_first_turn_uses_current_model_and_approval_policy(self):
        changes = self.proposal()["changes"]
        self.assertEqual({"name", "systemPrompt", "deploymentId", "execution"}, set(changes))
        self.assertEqual(changes["deploymentId"], "model8")
        self.assertEqual(changes["execution"], {
            "mode": "plan", "collaboration": "teams", "leader": "", "maxIterations": 12,
            "timeoutSeconds": 300, "steps": 5, "replans": 2, "replan": True, "showProgress": True,
            "shareProgress": True, "discussion": True, "review": True, "reassign": False,
            "parallelism": 2, "rounds": 3,
            "members": [{"id": "reviewer", "name": "审核", "role": "复核结论", "deploymentId": ""}],
        })

    def test_preserves_manual_fields(self):
        self.ctx["catalog"]["model3"] = "已有模型"
        self.ctx["draft"].update(deploymentId="model3", name="我的团队", systemPrompt="保留")
        self.assertEqual(set(self.proposal()["changes"]), {"execution"})

    def test_requires_explicit_first_turn_command(self):
        self.ctx["draft"]["systemPrompt"] = "创建计划团队"
        for value in ["请创建计划团队", "你好", "创建计划团队?", None]:
            self.ctx["input"] = value
            plan = self.proposal()
            self.assertEqual(plan["changes"], {})
            self.assertIn("创建计划团队", plan["reply"])
        self.ctx.update(input="创建计划团队", history=[{"input": "创建计划团队"}])
        self.assertEqual(self.proposal()["changes"], {})

    def test_bad_context_or_unavailable_model_never_changes_draft(self):
        for content in ["创建计划团队", "null", "{}", "[]"]:
            self.assertEqual(self.proposal(content)["changes"], {})
        for alias in ["model99", "mcp2", "model", None]:
            self.ctx["defaultModel"] = alias
            self.assertEqual(self.proposal()["changes"], {})

    def test_plain_chat_is_not_builder(self):
        answer = reply({"messages": [{"role": "user", "content": json.dumps(self.ctx)}]})
        self.assertNotIn("changes", answer["content"])


class ControlledStrategyTest(unittest.TestCase):
    def setUp(self):
        self.body = {"messages": [USER], "tools": [PLAN]}

    def call(self, name, result):
        answer = reply(self.body)
        call, = answer["tool_calls"]
        self.assertEqual(name, call["function"]["name"])
        self.body["messages"].extend([answer, {"role": "tool", "tool_call_id": call["id"],
                                              "content": result}])
        return json.loads(call["function"]["arguments"])

    def test_team_plan_and_next_turn(self):
        self.assertEqual("create", self.call("studio_plan", receipt(0))["action"])
        self.body["tools"].append(SPAWN)
        self.assertEqual(self.call("agent_spawn", json.dumps(child_result())),
                         dict(phase="delegate", agent_id="one", task_id="check", task=TASK))
        self.assertEqual("advance", self.call("studio_plan", receipt(1))["action"])
        del self.body["tools"]
        final = reply(self.body)
        self.assertIn("汇总完成", final["content"])
        self.body["messages"].extend([final, USER])
        self.body["tools"] = [PLAN]
        self.assertEqual("create", self.call("studio_plan", receipt(0))["action"])

    def test_denial_does_not_dispatch_again_or_report_success(self):
        self.call("studio_plan", receipt(0))
        self.body["tools"].append(SPAWN)
        self.call("agent_spawn", "Tool execution was rejected by human approval or the approval timed out.")
        self.assertEqual("advance", self.call("studio_plan", receipt(1))["action"])
        self.body["tools"] = None
        self.assertIn("未收到成员结果", reply(self.body)["content"])

    def test_incomplete_or_wrong_call_ids_never_replay(self):
        self.body["tools"] = [SPAWN]
        self.call("agent_spawn", child_result())
        messages = self.body["messages"]
        result = messages.pop()
        self.assertNotIn("tool_calls", reply(self.body))
        messages.append(dict(result, tool_call_id="different"))
        self.assertIn("标识异常", reply(self.body)["content"])
        messages[-1:] = [result, result]
        self.assertIn("标识异常", reply(self.body)["content"])

    def test_child_recognizes_task_even_without_shared_progress(self):
        for suffix in ("", "\nShared progress: 0 tasks returned, plan 0/1"):
            text = f"Task (delegate): {TASK}{suffix}"
            self.assertIn(MEMBER_RESULT, reply({"messages": [
                {"role": "user", "content": [{"type": "text", "text": text}]}
            ]})["content"])

    def test_react_team_requires_matched_successful_child_result(self):
        self.body["tools"] = [SPAWN]
        self.call("agent_spawn", child_result())
        self.assertIn("汇总完成", reply(self.body)["content"])
        for output in [child_result("two"), child_result(status="error"), "denied", "timed_out"]:
            self.body["messages"][-1]["content"] = output
            self.assertIn("未收到成员结果", reply(self.body)["content"])

    def test_single_plan_requires_real_receipts(self):
        self.call("studio_plan", "PLAN_SCOPE_MISSING")
        self.assertIn("未返回有效回执", reply(self.body)["content"])
        self.body["messages"][-1]["content"] = receipt(0)
        self.call("studio_plan", receipt(1))
        self.body["tools"] = []
        self.assertIn("单人计划已完成", reply(self.body)["content"])


if __name__ == "__main__":
    unittest.main()
