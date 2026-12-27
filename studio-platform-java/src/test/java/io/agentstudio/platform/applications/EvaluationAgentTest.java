package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.execution.BuilderRuntime.Result;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

class EvaluationAgentTest {
    private static ObjectNode answer(double score, boolean meaningful, boolean review) {
        return JSON.createObjectNode().put("score", score).put("meaningful", meaningful)
                .put("needs_review", review).put("explanation", "符合约定的状态码");
    }

    private static ObjectNode grade(String answer) {
        return EvaluationAgent.verdict(new Result(answer, "session", "judge-run"), 0.7);
    }

    @Test
    void reviewAndMeaningTakePriorityOverTheUnroundedThreshold() {
        var passed = grade(answer(0.7, true, false).toString());
        assertEquals("good_case", passed.path("label").asText());
        assertEquals("judge-run", passed.path("run_id").asText());
        assertEquals(0.7, passed.path("threshold").asDouble());
        assertEquals("bad_case", grade(answer(0.69999, true, false).toString()).path("label").asText());
        assertEquals("review_required", grade(answer(1, true, true).toString()).path("label").asText());
        var unrelated = grade(answer(1, false, false).toString());
        assertEquals("not_meaningful", unrelated.path("label").asText());
        assertTrue(unrelated.path("needs_review").asBoolean());
    }

    @Test
    void theModelCannotSetItsOwnLabelOrBypassTheOutputContract() {
        String valid = answer(1, true, false).toString();
        for (String invalid : List.of("", "null", valid + valid, "{\"score\":0," + valid.substring(1),
                answer(1.01, true, false).toString(), answer(1, true, false).put("label","good_case").toString(),
                answer(1, true, false).put("score","1").toString(),
                answer(1, true, false).put("explanation"," ").toString())) {
            assertEquals("EVALUATION_INVALID_ANSWER", assertThrows(Failure.class, () -> grade(invalid)).getMessage());
        }
    }

    @Test
    void blockCredentialBearingMaterialsOrJudgeExplanationsAndFailedRuns() {
        var request = JSON.createObjectNode();
        String example = "Bearer " + UUID.randomUUID();
        request.putArray("materials").addObject().put("content",example);
        assertEquals("EVALUATION_SENSITIVE_CONTENT",
                assertThrows(Failure.class, () -> EvaluationAgent.checkContent(request)).getMessage());
        assertEquals("EVALUATION_SENSITIVE_CONTENT", assertThrows(Failure.class,
                () -> grade(answer(1, true, false).put("explanation",example).toString())).getMessage());
        var run = JSON.createObjectNode().put("status","failed");
        run.putObject("result").put("text", "partial");
        assertEquals("EVALUATION_TARGET_FAILED", assertThrows(Failure.class,
                () -> EvaluationAgent.transcript(run, JSON.createArrayNode(), 10)).getMessage());
    }

    @Test
    void bothEvaluationPathsReadToolNamesOnlyFromTheAcknowledgedRun() {
        var run = JSON.createObjectNode().put("id", "target").put("status", "succeeded");
        run.putObject("result").put("text", "ok");
        var events = JSON.createArrayNode();
        events.addObject().put("seq", 1).put("type", "session.run_started").putObject("payload").put("run_id", "target");
        events.addObject().put("seq", 2).put("type", "tool.call").put("source", "member_shipping")
                .putObject("payload").put("toolName", "load_skill_through_path")
                .putObject("arguments").put("input", "excluded");
        events.addObject().put("seq", 3).put("type", "tool.result").putObject("payload").put("output", "excluded");
        events.addObject().put("seq", 4).put("type", "agent.tool_use").putObject("payload").put("name", "lookup");
        events.addObject().put("seq", 5).put("type", "tool.call").putObject("payload")
                .put("name", "lookup").put("toolName", "lookup");
        events.addObject().put("seq", 6).put("type", "tool.call").putObject("payload")
                .put("run_id", "other").put("toolName", "foreign");
        var calls = EvaluationAgent.transcript(run, events, 1).path("tool_calls");
        assertEquals(List.of("load_skill_through_path", "lookup", "lookup"), calls.findValuesAsText("name"));
        for (var call : calls) {
            assertEquals("observed", call.path("status").asText());
            assertEquals(JSON.createObjectNode(), call.get("arguments"));
        }
        var test = JSON.createObjectNode();
        test.putArray("mustCall").add("load_skill_through_path").add("lookup");
        test.putArray("mustNotCall").add("foreign");
        var projection = AgentBatchResult.project(test, run, events);
        assertEquals("passed", projection.path("status").asText());
        assertEquals(2, projection.path("observedToolNames").size());
        assertFalse(projection.toString().contains("excluded"));
        test.withArray("mustNotCall").add("load_skill_through_path");
        assertEquals("failed", AgentBatchResult.project(test, run, events).path("status").asText());
    }

    @Test
    void incompleteOrConflictingNamesCannotProvideToolEvidence() {
        var run = JSON.createObjectNode().put("id", "target").put("status", "succeeded");
        run.putObject("result").put("text", "ok");
        var test = JSON.createObjectNode();
        test.putArray("mustNotCall").add("forbidden");
        for (var payload : List.of(JSON.createObjectNode(), JSON.createObjectNode().put("toolName", " "),
                JSON.createObjectNode().put("name", 9), JSON.createObjectNode().put("toolName", true),
                JSON.createObjectNode().put("toolName", "n".repeat(257)),
                JSON.createObjectNode().put("toolName", "allowed").putNull("name"),
                JSON.createObjectNode().put("toolName", "").put("name", "allowed"),
                JSON.createObjectNode().put("toolName", "forbidden").put("name", "allowed"))) {
            var events = JSON.createArrayNode();
            events.addObject().put("seq", 1).put("type", "session.run_started").putObject("payload").put("run_id", "target");
            events.addObject().put("seq", 2).put("type", "tool.call").set("payload", payload);
            assertEquals("EVALUATION_TARGET_FAILED", assertThrows(Failure.class,
                    () -> EvaluationAgent.transcript(run, events, 1)).getMessage());
            assertEquals("observation_unavailable", AgentBatchResult.project(test, run, events).path("status").asText());
        }
    }

    @Test
    void onlyTheAcknowledgedTurnCanProvideAnAnswer() {
        var link = JSON.createObjectNode().put("id", "session");
        var version = JSON.createObjectNode();
        version.putObject("definition").putObject("presentation").put("versionId", "version");
        var receipt = JSON.createObjectNode().put("runId", "run").put("inputEventSeq", "8");
        receipt.putObject("studio").put("requestKey", "trial").put("beforeSequence", "7");
        var events = JSON.createArrayNode();
        events.addObject().put("seq", 8).put("type", "user.message").putObject("payload")
                .put("text", "question").put("run_id", "run");
        events.addObject().put("seq", 9).put("type", "session.run_started").putObject("payload").put("run_id", "run");
        events.addObject().put("seq", 10).put("type", "agent.message").putObject("payload")
                .put("text", "answer").put("run_id", "run");
        events.addObject().put("seq", 11).put("type", "session.status_idle").putObject("payload").put("run_id", "run");
        var run = EvaluationTarget.acknowledgedTarget(link, version, receipt, "trial", events);
        assertEquals("answer", EvaluationAgent.transcript(run, events, 10).get("output_text").asText());

        for (var invalid : List.of(receipt.deepCopy().put("runId", "other"),
                receipt.deepCopy().put("inputEventSeq", "1"), receipt.deepCopy().putNull("studio"))) {
            assertEquals("EVALUATION_RESULT_UNKNOWN", assertThrows(Failure.class,
                    () -> EvaluationTarget.acknowledgedTarget(link, version, invalid, "trial", events)).getMessage());
        }
        for (var event : events) EvaluationTarget.verifyEvent(link, version, receipt, event);
        for (String field : List.of("runId", "run_id", "sessionId", "application_version_id")) {
            var conflicting = (ObjectNode) events.get(2).deepCopy();
            if (field.equals("application_version_id")) ((ObjectNode) conflicting.get("payload")).put(field, "other");
            else conflicting.put(field, "other");
            assertEquals("EVALUATION_RESULT_UNKNOWN", assertThrows(Failure.class,
                    () -> EvaluationTarget.verifyEvent(link, version, receipt, conflicting)).getMessage());
        }
        events.add(events.get(1));
        assertThrows(Failure.class, () -> EvaluationTarget.acknowledgedTarget(link, version, receipt, "trial", events));
    }
}
