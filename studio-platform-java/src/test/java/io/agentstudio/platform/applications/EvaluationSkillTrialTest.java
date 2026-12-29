package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class EvaluationSkillTrialTest {
    private static final String LOAD = "load_skill_through_path";
    private static final String RESOURCE_VERSION = UUID.randomUUID().toString();

    private static ObjectNode definition(String name, String... skills) {
        var node = JSON.createObjectNode();
        node.putObject("presentation").put("versionId", name);
        var member = node.putArray("members").addObject().put("systemPrompt", "请核对订单");
        member.putObject("model").put("id", "selected-model");
        var attached = member.putArray("skills");
        for (String id : skills) attached.addObject().put("id", id).put("revision", "2");
        return node;
    }

    private static EvaluationSkillEvidence bind(ObjectNode candidate, ObjectNode baseline) throws Exception {
        var pin = JSON.createObjectNode().put("skill_id", "orders").put("published_version", "2");
        return EvaluationSkillEvidence.bind(pin, RESOURCE_VERSION, candidate, baseline);
    }

    private static EvaluationSkillEvidence binding() throws Exception {
        return bind(definition("with", "orders"), definition("without"));
    }

    private static ObjectNode call(String name) {
        var action = JSON.createObjectNode().put("type", "tool.call");
        action.putObject("payload").put("toolName", name).put("toolCallId", "action").put("input", "private");
        return action;
    }

    private static ObjectNode result(String name, boolean error) {
        var action = JSON.createObjectNode().put("type", "tool.result");
        action.putObject("payload").put("toolName", name).put("tool_call_id", "action")
                .put("output", "private").put("isError", error);
        return action;
    }

    private static EvaluationTarget target(String output, ObjectNode... tools) {
        var run = JSON.createObjectNode().put("id", "target").put("status", "succeeded");
        run.putObject("result").put("text", output);
        var events = JSON.createArrayNode();
        events.addObject().put("type", "session.run_started").put("seq", 1).putObject("payload").put("run_id", "target");
        for (var tool : tools) events.add(tool.deepCopy().put("seq", events.size() + 1));
        events.addObject().put("type", "session.status_idle").put("seq", events.size()).putObject("payload")
                .put("run_id", "target");
        return new EvaluationTarget(run, events, 137);
    }

    private static ObjectNode task() {
        var sample = JSON.createObjectNode().put("prompt", "订单发货了吗？").put("id", "case-one");
        sample.putArray("expected_assertions").add("已发货");
        sample.putArray("forbidden_patterns").add("已签收");
        sample.putArray("rubrics").add("说明状态");
        return sample;
    }

    @Test
    void fixedPairOnlyDiffersInSkillAndNeverMutatesPublishedDefinitions() throws Exception {
        var candidate = definition("a", "other", "orders");
        var baseline = definition("b", "other");
        var original = candidate.deepCopy();
        bind(candidate, baseline);
        assertEquals(original, candidate);
        assertEquals(definition("b", "other"), baseline);
        assertThrows(Failure.class, () -> bind(baseline, null));
        assertThrows(Failure.class, () -> bind(candidate, candidate));
        assertThrows(Failure.class, () -> bind(candidate, definition("b")));
        ((ObjectNode) baseline.at("/members/0/model")).put("id", "different");
        assertThrows(Failure.class, () -> bind(candidate, baseline));
        ((ObjectNode) candidate.at("/members/0/skills/1")).put("revision", "1");
        assertThrows(Failure.class, () -> bind(candidate, null));
    }

    @Test
    void activationUsesMatchedSuccessfulEventsForTheSameResourceOnly() throws Exception {
        var evidence = binding();
        assertEquals("absent", evidence.activation(target("我已加载并执行 Skill"), true));
        assertEquals("unknown", evidence.activation(target("ok", call(LOAD)), true));
        assertEquals("unknown", evidence.activation(target("ok", result(LOAD, false)), true));
        var foreign = result(LOAD, false);
        ((ObjectNode) foreign.path("payload")).put("run_id", "foreign");
        assertEquals("unknown", evidence.activation(target("ok", call(LOAD), foreign), true));
        var conflict = result(LOAD, false);
        ((ObjectNode) conflict.path("payload")).put("toolCallId", "other");
        assertEquals("unknown", evidence.activation(target("ok", call(LOAD), conflict), true));
        assertEquals("failed", evidence.activation(target("ok", call(LOAD), result(LOAD, true)), true));
        assertEquals("loaded", evidence.activation(target("ok", call(LOAD), result(LOAD, false)), true));
        var multiple = bind(definition("with", "other", "orders"), null);
        assertEquals("unknown", multiple.activation(target("ok", call(LOAD), result(LOAD, false)), true));
        String script = "studio_skill_" + hash(RESOURCE_VERSION).substring(0, 24);
        assertEquals("loaded", multiple.activation(target("ok", call(script), result(script, false)), true));
        assertEquals("unknown", multiple.activation(target("ok", call(script), result(script, false)), false));
    }

    @Test
    void triggerSendsOnlyOriginalQuestionAndNeverCallsJudgeOrBaseline() throws Exception {
        var calls = new AtomicInteger();
        var trial = new EvaluationSkillTrial("candidate", "baseline", binding(), 0.8,
                (version, input, key) -> {
                    calls.incrementAndGet();
                    assertEquals("candidate", version);
                    assertEquals("查询订单", input);
                    assertEquals("trial", key);
                    return target("消息已收到", call(LOAD), result(LOAD, false));
                }, null);
        var query = JSON.createObjectNode().put("query", "查询订单").put("should_trigger", false);
        var row = trial.observe("candidate", query, "trial");
        assertEquals("loaded", row.get("activation").asText());
        assertFalse(row.has("judge"));
        assertFalse(row.has("tokens"));
        assertEquals(137, row.get("latency_ms").asLong());
        assertEquals("target", row.get("run_id").asText());
        assertThrows(Failure.class, () -> trial.observe("baseline", query, "another"));
        assertEquals(1, calls.get());
    }

    @Test
    void independentTargetAndJudgeCallsKeepExpectationsAwayFromTheTarget() throws Exception {
        var dispatched = new ArrayList<String>();
        var judged = new ArrayList<String>();
        String output = "test@example.invalid " + "📦".repeat(300) + "已发货";
        var trial = new EvaluationSkillTrial("a", "b", binding(), 0.8, (version, input, key) -> {
            assertEquals("订单发货了吗？", input);
            dispatched.add(version + "/" + key);
            return version.equals("a") ? target(output, call(LOAD), result(LOAD, false)) : target("已发货，已签收");
        }, (context, key, conversation) -> {
            var data = JSON.readTree(context);
            assertEquals("订单发货了吗？", data.get("input").asText());
            assertEquals("已发货", data.at("/criteria/expected_assertions/0").asText());
            assertFalse(context.contains("private"));
            assertFalse(context.contains("case-one"));
            assertFalse(context.contains("threshold"));
            if (conversation.equals("judge-a")) assertEquals(output, data.get("output_text").asText());
            judged.add(conversation + "/" + key);
            var verdict = JSON.createObjectNode().put("score", 0.9).put("meaningful", true)
                    .put("needs_review", false).put("explanation", "说明".repeat(180));
            return new BuilderRuntime.Result(verdict.toString(), "session", "judge-run");
        });
        var row = trial.observe("a", task(), "trial-a", "judge-a");
        assertTrue(row.get("assertions_passed").booleanValue());
        assertEquals("good_case", row.at("/judge/label").asText());
        assertEquals("judge-run", row.at("/judge/run_id").asText());
        assertFalse(row.toString().contains("test@example.invalid"));
        assertFalse(row.toString().contains("private"));
        String summary = row.get("output").asText();
        assertEquals(256, summary.codePointCount(0, summary.length()));
        assertEquals(256, row.at("/judge/explanation").textValue().length());
        var baseline = trial.observe("b", task(), "trial-b", "judge-b");
        assertEquals("absent", baseline.get("activation").asText());
        assertFalse(baseline.get("assertions_passed").booleanValue());
        assertEquals(List.of("a/trial-a", "b/trial-b"), dispatched);
        assertEquals(List.of("judge-a/" + hash("skill/judge/trial-a"), "judge-b/" + hash("skill/judge/trial-b")), judged);
    }

    @Test
    void rubricOnlyCaseIsJudgedWithoutInventingLiteralChecks() throws Exception {
        var suite = JSON.createObjectNode();
        suite.putArray("trigger_queries");
        var row = suite.putArray("benchmark_cases").addObject().put("prompt", "查询订单");
        row.putArray("rubrics").add("说明状态");
        EvaluationSkillTrial.validate(suite);
        var trial = new EvaluationSkillTrial("candidate", null, binding(), 0.8,
                (version, input, key) -> target("已发货", call(LOAD), result(LOAD, false)),
                (context, key, conversation) -> {
                    assertEquals("说明状态", JSON.readTree(context).at("/rubrics/0").asText());
                    var verdict = JSON.createObjectNode().put("score", 0.6).put("meaningful", true)
                            .put("needs_review", false).put("explanation", "缺少单号");
                    return new BuilderRuntime.Result(verdict.toString(), "session", "judge-run");
                });
        var result = trial.observe("candidate", row, "trial", "judge");
        assertTrue(result.get("assertions_passed").booleanValue());
        assertEquals("bad_case", result.at("/judge/label").asText());
        row.remove("rubrics");
        assertThrows(Failure.class, () -> EvaluationSkillTrial.validate(suite));
        row.putArray("expected_assertions").add("已发货");
        EvaluationSkillTrial.validate(suite);
    }

    @Test
    void malformedOrSensitiveInputsAreRejectedBeforeDispatch() {
        var suite = JSON.createObjectNode();
        suite.putArray("trigger_queries").addObject().put("query", "查询订单").put("should_trigger", true);
        suite.putArray("benchmark_cases").add(task());
        EvaluationSkillTrial.validate(suite);
        var item = (ObjectNode) suite.at("/benchmark_cases/0");
        item.put("query", "ambiguous");
        assertThrows(Failure.class, () -> EvaluationSkillTrial.validate(suite));
        item.remove("query");
        item.put("prompt", "Bearer " + UUID.randomUUID());
        assertThrows(Failure.class, () -> EvaluationSkillTrial.validate(suite));
        item.put("prompt", "query").putArray("expected_assertions").add("  ");
        assertThrows(Failure.class, () -> EvaluationSkillTrial.validate(suite));
    }
}
