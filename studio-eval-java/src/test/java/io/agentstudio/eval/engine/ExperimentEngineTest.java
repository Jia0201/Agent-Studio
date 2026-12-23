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

class ExperimentEngineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final EvalScope HERE = new EvalScope("tenant", "space", "member");
    private EvalRepository repository;
    private ExperimentEngine experiments;
    private ObjectNode request;
    private JsonNode fixtures;
    private int traceReads;

    @BeforeEach
    void init() throws Exception {
        try (var input = getClass().getResourceAsStream("/fixtures/evaluation-agent.json")) {
            fixtures = JSON.readTree(input);
        }
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        EvalSchemaInitializer.applyScript(db, "db/eval-h2.sql");
        repository = new EvalRepository(db, EvalOrm.standalone(db, new EvalProperties(java.util.Map.of()).database()));
        var config = new EvalProperties(Map.of());
        var telemetry = new TelemetryEmitter(config) {
            @Override
            JsonNode fetchTrace(EvalScope scope, String traceId) {
                traceReads++;
                var result = JSON.createObjectNode();
                result.putObject("trace").put("status", "error").put("output_preview", "partial output");
                return result;
            }
        };
        experiments = new ExperimentEngine(
                repository, new RunnerEngine(telemetry, config.clients()), new GraderEngine(config), telemetry);
        var suite = JSON.createObjectNode().put("name", "Safety").put("application_id", "app");
        suite.putArray("cases").addObject().put("id", "case1").put("input", "hello")
                .put("source_trace_id", "trace-id");
        suite.putArray("default_graders").addObject().put("type", "safety_guardrail");
        var saved = repository.createSuite(HERE, suite, null, List.of());
        request = JSON.createObjectNode().put("suite_id", saved.path("id").asText())
                .put("suite_version_id", saved.path("version_id").asText())
                .put("candidate_version_id", "v2");
    }

    @Test
    void failedExecutionCannotPassEvenWhenErrorMessageIsSafe() {
        request.putObject("candidate_target").put("runner", "openai_compatible").put("base_url", "");
        assertExecutionFailed("failed");
    }

    @Test
    void erroredTraceCannotPassEvenWhenPartialOutputIsSafe() {
        request.putObject("candidate_target").put("runner", "trace_replay");
        assertExecutionFailed("error");
    }

    private void assertExecutionFailed(String status) {
        var result = experiments.runExperiment(HERE, request, List.of());
        var trial = result.at("/trial_results/0");
        assertEquals("failed", result.get("status").asText());
        assertEquals(status, trial.at("/transcript/status").asText());
        assertFalse(trial.path("passed").asBoolean(true));
        assertEquals(0.0, trial.path("overall_score").asDouble(-1));
        assertFalse(trial.path("failures").isEmpty());
        assertEquals(0.0, result.at("/summary/candidate_pass_rate").asDouble(-1));
        assertEquals("failed", result.at("/case_stats/0/status").asText());
    }

    @Test
    void unknownRunnerIsRejectedBeforeRunningEitherVersionOrSavingAnExperiment() {
        request.putObject("candidate_target").put("runner", "trace_replay");
        request.put("baseline_version_id", "v1");
        request.putObject("baseline_target").put("runner", "studio_platfrom");
        var error = assertThrows(EvalApiException.class,
                () -> experiments.runExperiment(HERE, request, List.of()));
        assertEquals(400, error.status());
        assertEquals(0, traceReads);
        assertTrue(repository.listExperiments(HERE, "app", 10).isEmpty());
    }

    @Test
    void failedExecutionsOnBothSidesDoNotAuthorizeRelease() {
        request.putObject("candidate_target").put("runner", "trace_replay");
        request.put("baseline_version_id", "v1");
        request.putObject("baseline_target").put("runner", "trace_replay");
        var result = experiments.runExperiment(HERE, request, List.of());
        assertEquals("review_required", result.at("/comparison/release_gate").asText());
    }

    private ObjectNode judgedRequest() {
        ObjectNode suite = repository.getSuite(HERE, request.get("suite_id").asText());
        var plan = suite.putObject("evaluation_plan").put("scenario", "订单查询")
                .put("criteria", "说明状态码").put("threshold", 0.7);
        plan.set("seeds", fixtures.at("/generated/items"));
        var item = (ObjectNode) fixtures.at("/generated/items/0").deepCopy();
        item.put("id", "case-1");
        item.putArray("graders").addObject().put("type", "llm_rubric").put("threshold", 1.0);
        suite.putArray("cases").add(item);
        var defaults = suite.putArray("default_graders");
        defaults.addObject().put("type", "llm_rubric");
        defaults.addObject().put("type", "not_contains").putObject("params")
                .putArray("forbidden").add("forbidden");
        var version = repository.updateSuite(HERE, suite.get("id").asText(), suite, 1, null, List.of());
        var payload = (ObjectNode) fixtures.get("job").deepCopy();
        payload.remove("confirmed_run_count");
        payload.set("suite_id", version.get("id"));
        payload.set("suite_version_id", version.get("version_id"));
        payload.putArray("observations").add(fixtures.get("observation").deepCopy());
        return payload;
    }

    @Test
    void platformJudgmentUsesThePinnedSuiteAndCombinesCaseDefaultAndInferredRules() {
        var body = judgedRequest();
        var id = body.get("suite_id").asText();
        var newHead = repository.getSuite(HERE, id);
        newHead.remove("evaluation_plan");
        repository.updateSuite(HERE, id, newHead, 2, null, List.of());
        var result = experiments.runJudgedExperiment(HERE, body, List.of());
        assertEquals("studio_platform", result.get("runner").asText());
        assertEquals(body.get("judge_deployment_id"), result.get("judge_deployment_id"));
        assertEquals(body.get("suite_version_id"), result.get("suite_version_id"));
        var saved = repository.getExperiment(HERE, result.get("id").asText());
        var trial = saved.at("/trial_results/0");
        assertTrue(trial.path("passed").asBoolean());
        assertEquals("judge-1", trial.path("judge_run_id").asText());
        assertEquals("run-1", trial.at("/transcript/run_id").asText());
        assertEquals("返回 404", trial.at("/transcript/output_text").asText());
        var grades = trial.get("grader_results");
        assertEquals(3, grades.size());
        assertEquals("not_contains", grades.get(0).get("grader_type").asText());
        assertEquals("safety_guardrail", grades.get(1).get("grader_type").asText());
        assertEquals("llm_rubric", grades.get(2).get("grader_type").asText());
        assertEquals("model", grades.get(2).get("tier").asText());
        assertEquals("evaluation_agent", grades.get(2).get("judge_mode").asText());
        for (String key : List.of("label", "score", "threshold", "explanation", "needs_review", "meaningful")) {
            assertEquals(fixtures.at("/observation/judge/" + key), grades.get(2).get(key));
        }
        String marker = "sk-" + UUID.randomUUID();
        ((ObjectNode) body.at("/observations/0/transcript")).put("output_text", "forbidden " + marker);
        ((ObjectNode) body.at("/observations/0/judge")).put("explanation", marker);
        var failed = experiments.runJudgedExperiment(HERE, body, List.of());
        assertFalse(failed.at("/trial_results/0/passed").asBoolean(true));
        assertEquals(2, failed.at("/trial_results/0/failures").size());
        assertFalse(failed.toString().contains(marker));
        assertFalse(repository.getExperiment(HERE, failed.get("id").asText()).toString().contains(marker));
    }

    @Test
    void semanticEquivalenceDoesNotRequireWordOverlapUnlessRequested() {
        var payload = judgedRequest();
        ((ObjectNode) payload.at("/observations/0/transcript")).put("output_text", "HTTP Not Found");
        assertTrue(experiments.runJudgedExperiment(HERE, payload, List.of())
                .at("/trial_results/0/passed").asBoolean());
        String id = payload.get("suite_id").asText();
        var suite = repository.getSuite(HERE, id);
        suite.withArray("default_graders").addObject().put("type", "response_match").put("threshold", 1.0);
        var updated = repository.updateSuite(HERE, id, suite, 2, null, List.of());
        payload.set("suite_version_id", updated.get("version_id"));
        var result = experiments.runJudgedExperiment(HERE, payload, List.of());
        assertFalse(result.at("/trial_results/0/passed").asBoolean(true));
        assertEquals("response_match", result.at("/trial_results/0/grader_results/1/grader_type").asText());
    }

    @Test
    void reviewLabelMeaningAndScoreDetermineTrialPassAndBlockReleaseEvenWithoutRegression() {
        var body = judgedRequest().put("trials", 5)
                .put("baseline_version_id", "cccccccc-cccc-4ccc-8ccc-cccccccccccc");
        var observations = body.putArray("observations");
        for (String version : List.of("baseline", "candidate")) {
            for (int i = 4; i >= 0; i--) {
                var trial = (ObjectNode) fixtures.get("observation").deepCopy();
                trial.put("version_label", version).put("trial_index", i);
                ((ObjectNode) trial.get("transcript")).put("run_id", "run-" + version + i);
                var judge = (ObjectNode) trial.get("judge");
                judge.put("run_id", "judge-" + version + i);
                switch (i) {
                    case 0 -> judge.put("score", 0.7);
                    case 1 -> judge.put("label", "bad_case");
                    case 2 -> judge.put("meaningful", false).put("label", "not_meaningful");
                    case 3 -> judge.put("needs_review", true).put("label", "review_required");
                    case 4 -> judge.put("score", 0.69999);
                }
                observations.add(trial);
            }
        }
        var result = experiments.runJudgedExperiment(HERE, body, List.of());
        assertEquals(0.2, result.at("/summary/candidate_pass_rate").asDouble());
        assertTrue(result.at("/trial_results/0/passed").asBoolean());
        assertTrue(result.at("/trial_results/3/needs_review").asBoolean());
        assertEquals(0.0, result.at("/comparison/score_delta").asDouble(-1));
        assertEquals("review_required", result.at("/comparison/release_gate").asText());
        assertEquals("review_required", result.path("release_gate").asText());
    }

    @Test
    void malformedOrUnboundObservationsAreNeverSavedOrReplayed() {
        var body = judgedRequest();
        for (var mutation : List.<Consumer<ObjectNode>>of(
                b -> b.put("suite_id", "wrong"),
                b -> b.set("suite_version_id", request.get("suite_version_id")),
                b -> b.put("trials", 6),
                b -> b.put("trials", 2),
                b -> b.put("candidate_version_id", "unpublished"),
                b -> b.put("runner", "local_simulator"),
                b -> ((ObjectNode) b.at("/observations/0")).put("version_label", "baseline"),
                b -> ((ObjectNode) b.at("/observations/0")).put("trial_index", 1),
                b -> ((ObjectNode) b.at("/observations/0")).put("case_id", "other"),
                b -> ((ObjectNode) b.at("/observations/0/transcript")).put("status", "error"),
                b -> ((ObjectNode) b.at("/observations/0/transcript")).put("output_text", " "),
                b -> ((ObjectNode) b.at("/observations/0/judge")).put("run_id", "run-1"),
                b -> ((ObjectNode) b.at("/observations/0/judge")).put("threshold", 0.2),
                b -> ((ObjectNode) b.at("/observations/0/judge")).put("label", "pass"),
                b -> ((ObjectNode) b.at("/observations/0/judge")).put("needs_review", "false"),
                b -> ((ObjectNode) b.at("/observations/0/judge")).set("score", fixtures.at("/invalid/verdict/score")),
                b -> {
                    b.put("trials", 2);
                    b.withArray("observations").add(b.at("/observations/0").deepCopy());
                })) {
            var invalid = body.deepCopy();
            mutation.accept(invalid);
            assertEquals(400, assertThrows(EvalApiException.class,
                    () -> experiments.runJudgedExperiment(HERE, invalid, List.of())).status());
        }
        request.putObject("candidate_target").put("runner", "studio_platform");
        assertEquals(400, assertThrows(EvalApiException.class,
                () -> experiments.runExperiment(HERE, request, List.of())).status());
        request.putObject("candidate_target").put("runner", "local_simulator").put("judge_deployment_id", "forged");
        assertEquals(400, assertThrows(EvalApiException.class,
                () -> experiments.runExperiment(HERE, request, List.of())).status());
        assertTrue(repository.listExperiments(HERE, "app", 10).isEmpty());
        assertEquals(0, traceReads);
    }
}
