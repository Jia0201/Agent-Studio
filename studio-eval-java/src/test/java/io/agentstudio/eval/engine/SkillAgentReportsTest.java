package io.agentstudio.eval.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.persistence.EvalOrm;
import io.agentstudio.eval.persistence.EvalRepository;
import io.agentstudio.eval.persistence.EvalSchemaInitializer;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/** Exercises the internal result contract against a real versioned suite in an isolated store. */
class SkillAgentReportsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final EvalScope HERE = new EvalScope("tenant", "space", "member");
    private static final EvalScope OUTSIDE = new EvalScope("tenant", "other", "member");
    private static final String TASK = "/results/2/attempts/0";
    private EvalRepository repository;
    private ObjectNode job;

    @BeforeEach
    void init() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + uuid() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        EvalSchemaInitializer.applyScript(db, "db/eval-h2.sql");
        repository = new EvalRepository(db, EvalOrm.standalone(db, new EvalProperties(Map.of()).database()));
        var suite = repository.createSkillSuite(HERE, definition(), List.of());
        job = JSON.createObjectNode().put("kind", "skill_agent")
                .put("suite_id", suite.get("id").asText()).put("revision", suite.get("revision").asInt())
                .put("application_id", uuid()).put("candidate_version_id", uuid())
                .put("baseline_version_id", uuid()).put("judge_deployment_id", uuid())
                .put("threshold", 0.75).put("trials", 1).put("confirmed_run_count", 4);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static ObjectNode definition() {
        var suite = JSON.createObjectNode().put("name", "Order status");
        suite.putObject("skill").put("name", "order-status").put("skill_id", uuid())
                .put("published_version", "1").put("content_digest", "a".repeat(64));
        var triggers = suite.putArray("trigger_queries");
        triggers.addObject().put("id", "on").put("query", "Check order 42").put("should_trigger", true);
        triggers.addObject().put("id", "off").put("query", "Tell me a joke").put("should_trigger", false);
        suite.putArray("benchmark_cases").addObject().put("id", "status").put("prompt", "Where is order 42?")
                .putArray("expected_assertions").add("dispatched");
        return suite;
    }

    private static ObjectNode evidence(String activation, String output) {
        return JSON.createObjectNode().put("run_id", uuid()).put("activation", activation)
                .put("output", output).put("latency_ms", 12).put("tokens", 8);
    }

    private static ObjectNode judged(String activation, String output) {
        var result = evidence(activation, output).put("assertions_passed", true);
        result.putObject("judge").put("run_id", uuid()).put("score", 0.9).put("threshold", 0.75)
                .put("label", "good_case").put("meaningful", true).put("needs_review", false)
                .put("explanation", "The response reports the correct order status.");
        return result;
    }

    private ObjectNode payload(int trials) {
        var body = job.deepCopy().put("trials", trials).put("confirmed_run_count", 4 * trials);
        var results = body.putArray("results");
        var yes = results.addObject().put("case_id", "on").put("type", "trigger").putArray("attempts");
        var no = results.addObject().put("case_id", "off").put("type", "trigger").putArray("attempts");
        var task = results.addObject().put("case_id", "status").put("type", "benchmark").putArray("attempts");
        for (int i = 0; i < trials; i++) {
            yes.addObject().set("candidate", evidence("loaded", "Your order has shipped."));
            no.addObject().set("candidate", evidence("absent", "A joke."));
            var attempt = task.addObject();
            attempt.set("candidate", judged("loaded", "Order 42 was dispatched yesterday."));
            attempt.set("baseline", judged("absent", "Order 42 was dispatched."));
        }
        return body;
    }

    private ObjectNode save(ObjectNode body) {
        return ResourceChecks.save(repository, HERE, body, List.of());
    }

    private static ObjectNode object(JsonNode body, String pointer) {
        return (ObjectNode) body.at(pointer);
    }

    private void rejected(Consumer<ObjectNode> edit) {
        var body = payload(1);
        edit.accept(body);
        assertThrows(EvalApiException.class, () -> save(body));
        assertTrue(repository.listExperiments(HERE, null, 12, job.get("suite_id").asText()).isEmpty());
    }

    @Test
    void positiveAndNegativeTriggersAndPairedAnswersUseTheirOwnRunEvidence() {
        var body = payload(2);
        var saved = save(body.deepCopy());
        assertEquals("skill_agent", saved.path("runner").asText());
        assertEquals("pass", saved.path("release_gate").asText());
        assertEquals(3, saved.at("/summary/total_cases").asInt());
        assertEquals(3, saved.at("/summary/candidate_passed_cases").asInt());
        assertEquals(1, saved.at("/summary/baseline_cases").asInt());
        assertEquals(1, saved.at("/summary/baseline_passed_cases").asInt());
        assertEquals(3, saved.path("results").size());
        for (int i = 0; i < 3; i++) {
            var row = saved.get("results").get(i);
            assertTrue(row.path("passed").asBoolean());
            assertFalse(row.path("needs_review").asBoolean(true));
            assertEquals(2, row.path("attempts").size());
        }
        var read = repository.getExperiment(HERE, saved.get("id").asText());
        for (var side : List.of("candidate", "baseline")) {
            String path = TASK + "/" + side;
            assertEquals(body.at(path + "/output"), read.at(path + "/output"));
            assertEquals(body.at(path + "/judge/run_id"), read.at(path + "/judge/run_id"));
        }
        assertNull(repository.getExperiment(OUTSIDE, saved.get("id").asText()));
    }

    @Test
    void absenceOrFailureCannotPassAPositiveTriggerAndUnknownIsNotProofOfAbsence() {
        for (var activation : List.of("absent", "failed", "unknown")) {
            var body = payload(1);
            object(body, "/results/0/attempts/0/candidate").put("activation", activation);
            object(body, "/results/1/attempts/0/candidate").put("activation",
                    activation.equals("absent") ? "loaded" : activation);
            var saved = save(body);
            assertEquals(1, saved.at("/summary/candidate_passed_cases").asInt(-1));
            for (var index : List.of(0, 1)) {
                var row = saved.path("results").get(index);
                assertFalse(row.path("passed").asBoolean(true));
                if (activation.equals("unknown")) assertTrue(row.path("needs_review").asBoolean());
            }
            assertEquals("review_required", saved.path("release_gate").asText());
        }
    }

    @Test
    void anyFailedAttemptBlocksReleaseEvenIfOtherTrialsOrJudgesPassed() {
        for (var reason : List.of("not-loaded", "bad-case", "assertion")) {
            var body = payload(2);
            var candidate = object(body, "/results/2/attempts/1/candidate");
            switch (reason) {
                case "not-loaded" -> candidate.put("activation", "absent");
                case "bad-case" -> object(candidate, "/judge").put("label", "bad_case").put("score", 0.2)
                        .put("explanation", "The response describes the wrong order.");
                case "assertion" -> candidate.put("assertions_passed", false);
            }
            var saved = save(body);
            assertFalse(saved.at("/results/2/passed").asBoolean(true));
            assertEquals(2, saved.at("/summary/candidate_passed_cases").asInt());
            assertEquals("review_required", saved.path("release_gate").asText());
        }
    }

    @Test
    void metricsUseObservedTurnsAndOnlyFullyEvaluatedPairs() {
        var body = payload(2);
        object(body, "/results/0/attempts/1/candidate").put("activation", "unknown");
        object(body, "/results/1/attempts/1/candidate").put("activation", "loaded");
        object(body, TASK + "/baseline").put("assertions_passed", false);
        var summary = save(body).path("summary");
        assertEquals(4, summary.at("/triggers/attempts").asInt());
        assertEquals(1, summary.at("/triggers/unknown").asInt());
        assertEquals(0.5, summary.at("/triggers/precision").asDouble());
        assertEquals(1, summary.at("/triggers/recall").asDouble());
        assertEquals(2.0 / 3, summary.at("/triggers/f1").asDouble());
        assertEquals(1, summary.path("paired_cases").asInt());
        assertEquals(1, summary.path("pass_rate_delta").asDouble());

        var incomplete = payload(1);
        object(incomplete, "/results/0/attempts/0/candidate").put("activation", "unknown");
        object(incomplete, TASK + "/baseline").put("activation", "unknown");
        summary = save(incomplete).path("summary");
        assertFalse(summary.path("triggers").has("f1"));
        assertFalse(summary.has("pass_rate_delta"));
    }

    @Test
    void missingStoredInputsCannotBeReplacedByClaimedResults() {
        for (var field : List.of("prompt", "query")) {
            var raw = definition();
            object(raw, field.equals("prompt") ? "/benchmark_cases/0" : "/trigger_queries/0").remove(field);
            var suite = repository.createSkillSuite(HERE, raw, List.of());
            var body = payload(1).put("suite_id", suite.get("id").asText());
            assertThrows(EvalApiException.class, () -> save(body));
            assertTrue(repository.listExperiments(HERE, null, 12, suite.get("id").asText()).isEmpty());
        }
    }

    @Test
    void pendingAndNotMeaningfulJudgmentsRequireReviewDespiteHighScores() {
        for (var label : List.of("review_required", "not_meaningful")) {
            var body = payload(1);
            object(body, TASK + "/candidate/judge").put("label", label)
                    .put("needs_review", true).put("meaningful", label.equals("review_required"));
            var saved = save(body);
            assertTrue(saved.at("/results/2/needs_review").asBoolean());
            assertFalse(saved.at("/results/2/passed").asBoolean(true));
            assertEquals("review_required", saved.path("release_gate").asText());
        }
    }

    @Test
    void missingEvidenceAndExtraRawFieldsAreRejectedBeforeSaving() {
        for (var side : List.of("candidate", "baseline")) {
            for (var field : List.of("run_id", "output", "activation", "judge", "assertions_passed")) {
                rejected(body -> object(body, TASK + "/" + side).remove(field));
            }
            rejected(body -> object(body, TASK + "/" + side).putObject("arguments").put("raw", "not allowed"));
        }
        rejected(body -> body.remove("judge_deployment_id"));
        rejected(body -> object(body, TASK + "/candidate/judge").put("score", 0.2));
        rejected(body -> object(body, TASK + "/candidate/judge").put("threshold", 0.1));
        rejected(body -> object(body, TASK).remove("baseline"));
        rejected(body -> object(body, "/results/0/attempts/0").set("baseline", evidence("absent", "")));
        rejected(body -> object(body, "/results/0/attempts/0/candidate").put("assertions_passed", true));
        rejected(body -> object(body, "/results/0").put("passed", true));
    }

    @Test
    void incorrectVersionCountsOrderingAndReusedRunIdsCannotSupportAComparison() {
        rejected(body -> body.put("revision", 2));
        rejected(body -> body.put("baseline_version_id", body.get("candidate_version_id").asText()));
        rejected(body -> body.put("confirmed_run_count", 3));
        rejected(body -> body.put("trials", 2).put("confirmed_run_count", 8));
        rejected(body -> object(body, "/results/0").put("case_id", "off"));
        rejected(body -> object(body, TASK + "/candidate").put("run_id", body.at(TASK + "/baseline/run_id").asText()));
        rejected(body -> object(body, TASK + "/candidate/judge").put("run_id", body.at(TASK + "/candidate/run_id").asText()));
    }

    private String part(ObjectNode body, String batch, int offset, int count) {
        var input = job.deepCopy();
        input.putObject("batch").put("id", batch).put("offset", offset).put("count", count).put("total", 3);
        var rows = input.putArray("results");
        for (int i = offset; i < offset + count; i++) rows.add(body.get("results").get(i));
        return save(input).get("id").asText();
    }

    private ObjectNode assembly(String batch, String... parts) {
        var input = job.deepCopy();
        var refs = input.putObject("assembly").put("id", batch).putArray("parts");
        for (String id : parts) refs.add(id);
        return input;
    }

    @Test
    void theSameRunCannotCountTwiceAcrossDifferentParts() {
        var batch = uuid();
        var body = payload(1);
        object(body, TASK + "/candidate").put("run_id", body.at("/results/0/attempts/0/candidate/run_id").asText());
        String first = part(body, batch, 0, 2);
        String second = part(body, batch, 2, 1);
        assertThrows(EvalApiException.class, () -> save(assembly(batch, first, second)));
        assertTrue(repository.listExperiments(HERE, null, 12, job.get("suite_id").asText()).isEmpty());
    }

    @Test
    void onlyACompleteOrderedScopedAssemblyCanPublishAndItRetainsFailures() {
        String batch = uuid();
        var body = payload(1);
        object(body, "/results/0/attempts/0/candidate").put("activation", "absent");
        var first = part(body, batch, 0, 2);
        var second = part(body, batch, 2, 1);
        for (var wrong : List.of(assembly(batch, second, first), assembly(batch, first),
                assembly(batch, first, first), assembly(uuid(), first, second))) {
            assertThrows(EvalApiException.class, () -> save(wrong));
        }
        assertThrows(EvalApiException.class, () -> ResourceChecks.save(
                repository, OUTSIDE, assembly(batch, first, second), List.of()));
        assertTrue(repository.listExperiments(HERE, null, 12, job.get("suite_id").asText()).isEmpty());
        var summary = save(assembly(batch, first, second));
        assertEquals("skill_agent", summary.path("runner").asText());
        assertEquals(3, summary.at("/summary/total_cases").asInt());
        assertEquals(2, summary.at("/summary/candidate_passed_cases").asInt());
        assertEquals("review_required", summary.path("release_gate").asText());
        assertEquals(0, summary.at("/summary/triggers/f1").asDouble(-1));
        assertEquals(0, summary.at("/summary/pass_rate_delta").asDouble(-1));
    }
}
