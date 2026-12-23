package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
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

    private static final class ManagedTurn {
        final ObjectNode link = JSON.createObjectNode().put("runner", "managed").put("officialChatId", "chat")
                .put("officialSessionId", "control").put("officialRuntimeSessionId", "runtime");
        final ObjectNode receipt = JSON.createObjectNode().put("chatId", "chat").put("status", "running")
                .put("sessionId", "control").put("runtimeSessionId", "runtime")
                .put("inputEventSeq", "1").put("inputEventId", "evt_1");
        final ArrayNode events = JSON.createArrayNode();

        ManagedTurn() {
            receipt.putObject("studio").put("requestKey", "trial").put("beforeSequence", "0");
            event("user.message").put("text", "question");
            event("session.status_running").put("status", "running");
            var error = event("session.error").putObject("error").put("code", "turn_failed")
                    .put("type", "api_error").put("message", "internal detail")
                    .put("session_id", "runtime").put("retry_status", "not_retrying");
            event("session.status_terminated").put("status", "terminated")
                    .putObject("stopReason").set("error", error.deepCopy());
        }

        ObjectNode event(String type) {
            String seq = Integer.toString(events.size() + 1);
            return events.addObject().put("type", type).put("seq", seq).put("id", "evt_" + seq)
                    .put("sessionId", "runtime").putObject("payload");
        }

        void check() {
            EvaluationAgent.checkManagedStartupFailure(link, receipt, "trial", "question", events);
        }
    }

    @Test
    void managedModelSetupFailureBeforeRunStartedReturnsOnlyThePublicFailure() {
        var turn = new ManagedTurn();
        var failure = assertThrows(Failure.class, turn::check);
        assertEquals(422, failure.status);
        assertEquals("EVALUATION_TARGET_FAILED", failure.getMessage());
    }

    @Test
    void preRunFailureRequiresThisManagedChatAndTheExactAcknowledgedInput() {
        for (var field : List.of("chatId", "sessionId", "runtimeSessionId", "inputEventSeq", "inputEventId")) {
            var turn = new ManagedTurn();
            turn.receipt.put(field, "other");
            assertDoesNotThrow(turn::check, field);
            turn.receipt.remove(field);
            assertDoesNotThrow(turn::check, field);
        }
        var turn = new ManagedTurn();
        turn.link.remove("runner");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        turn.receipt.put("runId", "already-admitted");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.receipt.get("studio")).put("requestKey", "other");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.receipt.get("studio")).put("beforeSequence", "5");
        assertDoesNotThrow(turn::check);
    }

    @Test
    void missingOrAmbiguousManagedEventsNeverProvePreRunFailure() {
        for (int i = 0; i < 4; i++) {
            var turn = new ManagedTurn();
            turn.events.remove(i);
            assertDoesNotThrow(turn::check);
        }
        var turn = new ManagedTurn();
        turn.event("session.run_started").put("run_id", "another-run");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.get(2)).put("id", "evt_1");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.get(3)).put("seq", "5");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.get(2)).put("source", "child");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.get(3)).put("sessionId", "other");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.at("/0/payload")).put("text", "other");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.at("/1/payload")).put("run_id", "started");
        assertDoesNotThrow(turn::check);
        turn = new ManagedTurn();
        ((ObjectNode) turn.events.at("/3/payload/stopReason/error")).put("code", "unrelated");
        assertDoesNotThrow(turn::check);
    }
}
