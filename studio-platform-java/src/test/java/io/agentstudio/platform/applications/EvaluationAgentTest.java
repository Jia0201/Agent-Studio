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
}
