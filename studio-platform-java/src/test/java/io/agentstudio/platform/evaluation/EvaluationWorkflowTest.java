package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class EvaluationWorkflowTest implements EvaluationRuntime {
    private final AgentApplicationsApiTest f = new AgentApplicationsApiTest();
    private final AtomicInteger generations = new AtomicInteger(), trials = new AtomicInteger(), reports = new AtomicInteger();
    private final List<String> judgeConversations = new ArrayList<>();
    private final List<String> targetKeys = new ArrayList<>();
    private HttpServer server;
    private EvaluationWorkflow workflow;
    private EvaluationClient client;
    private volatile JsonNode wire;
    private ObjectNode suite, job, approval;
    private boolean lost;
    private java.util.concurrent.ThreadPoolExecutor pool;
    private final AtomicInteger active = new AtomicInteger(), peak = new AtomicInteger();
    private final java.util.concurrent.CountDownLatch firstTwo = new java.util.concurrent.CountDownLatch(2);

    @Override public int parallelism() { return pool == null ? 1 : 2; }
    @Override public java.util.concurrent.Executor caseExecutor() {
        return pool == null ? Runnable::run : pool;
    }
    private Failure generationFailure;

    @BeforeEach
    void setup() throws Exception {
        f.setup();
        suite = (ObjectNode) JSON.readTree("""
                {"id":"suite-1","version_id":"sver-1","application_id":"app",
                "cases":[{"id":"q","input":"订单状态","expected_text":"已发货","rubrics":[]}],
                "evaluation_plan":{"scenario":"查询","criteria":"包含状态","threshold":0.7,"seeds":[{"input":"订单状态"}]}}
                """);
        job = JSON.createObjectNode().put("suite_id","suite-1").put("suite_version_id","sver-1")
                .put("candidate_version_id",id()).put("judge_deployment_id",id())
                .put("trials",1).put("confirmed_run_count",1);
        approval = job.deepCopy().retain("suite_id","suite_version_id");
        var token = id();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", x -> {
            try (x) {
                var headers = x.getRequestHeaders();
                if (!("Bearer " + token).equals(headers.getFirst("Authorization"))
                        || !f.actor.userId().equals(headers.getFirst("X-Studio-User-Id"))
                        || !f.actor.spaceId().equals(headers.getFirst("X-Studio-Space-Id"))
                        || !f.actor.tenantId().equals(headers.getFirst("X-Studio-Tenant-Id"))) {
                    x.sendResponseHeaders(403,-1);
                    return;
                }
                boolean post = x.getRequestMethod().equals("POST");
                String path = x.getRequestURI().getPath();
                if (post && path.equals("/v1/checks/results")) {
                    wire = JSON.readTree(x.getRequestBody());
                    var receipt = JSON.createObjectNode().put("id", "check-1").put("runner", "skill_agent");
                    for (String field : List.of("suite_id", "revision", "application_id")) receipt.set(field, wire.get(field));
                    byte[] response = JSON.writeValueAsBytes(receipt);
                    x.getResponseHeaders().set("Content-Type","application/json");
                    x.sendResponseHeaders(201, response.length);
                    x.getResponseBody().write(response);
                    return;
                }
                if (post && path.equals("/v1/experiments/judged")) {
                    wire = JSON.readTree(x.getRequestBody());
                    reports.incrementAndGet();
                } else if (post || !path.equals("/v1/suites/suite-1") && !path.equals("/v1/experiments/exp-1")) {
                    x.sendResponseHeaders(404,-1);
                    return;
                }
                byte[] data = JSON.writeValueAsBytes(path.startsWith("/v1/suites/") ? suite :
                        JSON.createObjectNode().put("id","exp-1").put("suite_version_id","sver-1"));
                x.getResponseHeaders().set("Content-Type","application/json");
                x.sendResponseHeaders(post ? 201 : 200, data.length);
                x.getResponseBody().write(data);
            }
        });
        server.start();
        client = new EvaluationClient(server.getAddress().getPort(), token, 3000);
        workflow = new EvaluationWorkflow(client, f.resources,this);
    }

    @Test
    void skillCasesCountActualTurnsAndSeparateEachTrial() throws Exception {
        var input = (ObjectNode) JSON.readTree("""
                {"id":"s1","revision":2,"trigger_queries":[{"id":"q1","query":"检查","should_trigger":true}],
                "benchmark_cases":[{"id":"b1","prompt":"查订单","expected_assertions":["已发货"]}]}
                """);
        var spec = JSON.createObjectNode().put("suite_id", "s1").put("revision", 2).put("kind", "skill_agent")
                .put("application_id", id()).put("candidate_version_id", id()).put("baseline_version_id", id())
                .put("judge_deployment_id", id()).put("threshold", 0.7).put("trials", 2).put("confirmed_run_count", 4);
        assertThrows(Failure.class, () -> EvaluationWorkflow.skillCases(input, spec));
        spec.put("confirmed_run_count", 6);
        var cases = EvaluationWorkflow.skillCases(input, spec);
        var keys = new HashSet<String>();
        var judges = new HashSet<String>();
        var request = EvaluationReceipts.Key.of(f.actor, "job", id());
        var batch = new EvaluationBatch(client, this, request, spec, (version, sample, key, conversation) -> {
            assertTrue(keys.add(key));
            assertTrue(judges.add(conversation));
            if (sample.has("query")) assertEquals(spec.get("candidate_version_id").asText(), version);
            return JSON.createObjectNode().put("run_id", id());
        }, cases.size());
        assertEquals("check-1", batch.run(cases, count -> {}));
        assertEquals(6, keys.size());
        assertEquals(2, wire.at("/results/0/attempts").size());
        assertFalse(wire.at("/results/0/attempts/0").has("baseline"));
        assertTrue(wire.at("/results/1/attempts/1").has("baseline"));
        assertFalse(wire.toString().contains("已发货"));
        assertThrows(Failure.class, () -> EvaluationWorkflow.skillCases(input, spec.deepCopy().put("revision", 3)));
        ((ObjectNode) input.at("/trigger_queries/0")).put("prompt", "other");
        assertThrows(Failure.class, () -> EvaluationWorkflow.skillCases(input, spec));
    }

    @AfterEach
    void close() {
        if (pool != null) StudioExecutors.stop(pool);
        if (server != null) server.stop(0);
    }

    public void execute(Runnable task) {
        task.run();
    }

    public ObjectNode generate(Actor actor, String key, JsonNode input) {
        generations.incrementAndGet();
        if (generationFailure != null) throw generationFailure;
        var answer = JSON.createObjectNode().put("run_id",id());
        answer.putArray("items").addObject().put("input","订单状态").put("expected_text","已发货").putArray("rubrics");
        return answer;
    }

    public Experiment prepare(Actor actor, JsonNode data, JsonNode request) {
        return (version, sample, key, judgeConversationId) -> {
            if (pool != null) {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                firstTwo.countDown();
                try {
                    if (!firstTwo.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IllegalStateException("Case workers did not overlap");
                } finally {
                    active.decrementAndGet();
                }
            }
            synchronized (this) {
                judgeConversations.add(judgeConversationId);
                targetKeys.add(key);
            }
            trials.incrementAndGet();
            if (lost) throw new java.io.IOException();
            var row = JSON.createObjectNode();
            var transcript = row.putObject("transcript").put("run_id",id()).put("session_id",id())
                    .put("latency_ms",20).put("output_text","已发货").put("status","completed");
            transcript.putArray("tool_calls");
            transcript.putObject("outcome");
            row.putObject("judge").put("run_id",id()).put("label","good_case").put("score",1)
                    .put("threshold",0.7).put("meaningful",true).put("needs_review",false).put("explanation","给出了状态");
            return row;
        };
    }

    @Test
    void parallelWindowKeepsCaseOrderAndDoesNotRepeatOnReceiptReplay() throws Exception {
        pool = StudioExecutors.defaults().workers(StudioExecutors.Lane.EVALUATION_CASE);
        for (int i = 1; i < 51; i++) {
            suite.withArray("cases").addObject().put("id", "q" + i)
                    .put("input", "订单状态" + i).put("expected_text", "已发货").putArray("rubrics");
        }
        job.put("confirmed_run_count", 51);
        call("approvals", id(), approval);
        var key = id();
        call("jobs", key, job);
        assertEquals("completed", call("jobs", key, job).path("status").asText());
        assertEquals(2, peak.get());
        assertEquals(51, trials.get());
        assertEquals(51, new HashSet<>(targetKeys).size());
        assertEquals(51, new HashSet<>(judgeConversations).size());
        assertEquals(1, reports.get());
        for (int i = 0; i < 51; i++)
            assertEquals(suite.get("cases").get(i).get("id"), wire.get("observations").get(i).get("case_id"));
    }

    @Test
    void sameQuestionCanUseDifferentContextAndRequiresExplicitTurnCount() throws Exception {
        var another = suite.withArray("cases").addObject().put("id","other")
                .put("input","订单状态").put("expected_text","已发货");
        another.putArray("rubrics");
        another.putArray("context_queries").add("上次下单是昨天");
        job.put("confirmed_run_count",2);
        call("approvals",id(),approval);
        assertThrows(Failure.class, () -> call("jobs",id(),job));
        job.put("context_mode","continue").put("confirmed_turn_count",2);
        assertThrows(Failure.class, () -> call("jobs",id(),job));
        assertEquals(0,trials.get());
        job.put("confirmed_turn_count",3);
        call("jobs",id(),job);
        assertEquals(2,trials.get());
        assertEquals("continue",wire.path("context_mode").asText());
    }

    private JsonNode call(String route, String key, ObjectNode body) throws Exception {
        return (JsonNode) workflow.handle(f.actor, "/v1/" + route, key, body).body();
    }

    @Test
    void missingGatewayIsUnavailableOnFirstAttemptAndReceiptReplay() throws Exception {
        assertGenerationFailureReplayed(503, "EVALUATION_RUNTIME_UNAVAILABLE", 503, "EVALUATION_RUNTIME_UNAVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"BUILDER_OPERATION_IN_PROGRESS", "BUILDER_DEFINITION_MISMATCH"})
    void generationConversationConflictsKeepTheirCodeOnReplay(String code) throws Exception {
        assertGenerationFailureReplayed(409, code, 409, code);
    }

    @ParameterizedTest
    @CsvSource({
        "409, BUILDER_DELIVERY_RESULT_UNKNOWN, 409, EVALUATION_RESULT_UNKNOWN",
        "504, BUILDER_RESULT_TIMEOUT, 409, EVALUATION_RESULT_UNKNOWN",
        "502, BUILDER_MODEL_FAILED, 422, EVALUATION_AGENT_FAILED"
    })
    void otherBuilderFailuresStayScopedToEvaluation(int status, String code, int expectedStatus, String expectedCode)
            throws Exception {
        assertGenerationFailureReplayed(status, code, expectedStatus, expectedCode);
    }

    private void assertGenerationFailureReplayed(int status, String code, int expectedStatus, String expectedCode)
            throws Exception {
        generationFailure = new Failure(status, code);
        String key = id();
        var request = JSON.createObjectNode().put("stage", "seed").put("deployment_id", id())
                .put("conversation_id", id()).put("scenario", "查询").put("criteria", "说明状态").put("count", 1);
        request.putArray("materials");
        for (int i = 0; i < 2; i++) {
            var failure = assertThrows(Failure.class, () -> call("generations", key, request));
            assertEquals(expectedStatus, failure.status);
            assertEquals(expectedCode, failure.getMessage());
            generationFailure = null;
        }
        var changed = request.deepCopy().put("count", 2);
        assertEquals("IDEMPOTENCY_CONFLICT",
                assertThrows(Failure.class, () -> call("generations", key, changed)).getMessage());
        assertEquals(1, generations.get());
    }

    @Test
    void generationRequiresExplicitSeedsAndReplaysTheEncryptedReceipt() throws Exception {
        String key = id();
        var request = JSON.createObjectNode().put("stage","seed").put("deployment_id",id())
                .put("scenario","查询").put("criteria","说明状态").put("count",1);
        request.putArray("materials").addObject().put("name","PRD.md").put("content","受控资料");
        var generated = call("generations",key,request);
        assertEquals(generated,call("generations",key,request));
        assertThrows(Failure.class, () -> call("generations",key,request.deepCopy().put("count",2)));
        request.put("stage","expand").set("seeds",generated.get("items"));
        assertThrows(Failure.class, () -> call("generations",id(),request));
        assertEquals(1, generations.get());
        call("generations",id(),request.put("confirmed_seeds",true));
        assertEquals(2, generations.get());
    }

    @Test
    void onlyApprovedVersionsRunAndNoBrowserObservationCanBeSubmitted() throws Exception {
        assertThrows(Failure.class, () -> EvaluationApi.route("POST", URI.create("/api/eval/v1/experiments/judged")));
        var invalid = job.deepCopy();
        invalid.putArray("observations");
        assertThrows(Failure.class, () -> call("jobs",id(),invalid));
        assertFalse(call("approvals/sver-1",null,null).get("approved").asBoolean());
        assertEquals("EVALUATION_APPROVAL_REQUIRED",
                assertThrows(Failure.class, () -> call("jobs",id(),job)).getMessage());
        call("approvals",id(),approval);
        assertTrue(call("approvals/sver-1",null,null).get("approved").asBoolean());
        assertThrows(Failure.class, () -> call("jobs",id(),job.deepCopy().put("trials",2)));
        assertEquals(0,trials.get());
        String key = id();
        job.put("baseline_version_id",id()).put("trials",2).put("confirmed_run_count",4);
        assertEquals("running",call("jobs",key,job).path("status").asText());
        assertEquals("exp-1",call("jobs/"+key,null,null).at("/experiment/id").asText());
        assertEquals("completed",call("jobs",key,job).path("status").asText());
        assertEquals(4,trials.get());
        assertEquals(1,reports.get());
        assertEquals(4, new HashSet<>(targetKeys).size());
        assertEquals(judgeConversations.get(0), judgeConversations.get(1));
        assertEquals(judgeConversations.get(2), judgeConversations.get(3));
        assertNotEquals(judgeConversations.get(0), judgeConversations.get(2));
        assertFalse(wire.toString().contains(judgeConversations.get(0)));
        assertEquals("baseline",wire.at("/observations/3/version_label").asText());
        assertFalse(wire.has("confirmed_run_count"));
        suite.put("version_id","sver-2");
        assertThrows(Failure.class, () -> call("jobs",id(),job));
        assertFalse(call("approvals/sver-2",null,null).get("approved").asBoolean());
        assertEquals(4,trials.get());
    }

    @Test
    void newJobsAndDistinctSidesNeverShareJudgeHistory() throws Exception {
        call("approvals", id(), approval);
        call("jobs", id(), job);
        call("jobs", id(), job);
        assertEquals(2, judgeConversations.size());
        assertNotEquals(judgeConversations.get(0), judgeConversations.get(1));
    }

    @Test
    void approvalRequiresDistinctSeedsWithMatchingCasesAndScoringEvidence() {
        var seed = (ObjectNode) suite.at("/evaluation_plan/seeds/0");
        seed.put("expected_text", "未发货");
        assertThrows(Failure.class, () -> call("approvals",id(),approval));
        seed.remove("expected_text");
        suite.withArray("/evaluation_plan/seeds").add(seed.deepCopy());
        assertThrows(Failure.class, () -> call("approvals",id(),approval));
        suite.withArray("/evaluation_plan/seeds").remove(1);
        ((ObjectNode) suite.at("/cases/0")).put("expected_text", "");
        assertEquals("EVALUATION_INVALID_CASES",
                assertThrows(Failure.class, () -> call("approvals",id(),approval)).getMessage());
        assertEquals(0,trials.get());
    }

    @Test
    void lostTargetIsNeverRetriedOrScored() throws Exception {
        lost = true;
        String key = id();
        call("approvals",id(),approval);
        call("jobs",key,job);
        assertEquals("unknown",call("jobs",key,job).path("status").asText());
        assertEquals(1,trials.get());
        assertEquals(0,reports.get());
    }
}
