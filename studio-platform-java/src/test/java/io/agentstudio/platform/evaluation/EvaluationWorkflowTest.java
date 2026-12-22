package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentApplicationsApiTest;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

class EvaluationWorkflowTest implements EvaluationRuntime {
    private final AgentApplicationsApiTest f = new AgentApplicationsApiTest();
    private final AtomicInteger generations = new AtomicInteger(), trials = new AtomicInteger(), reports = new AtomicInteger();
    private HttpServer server;
    private EvaluationWorkflow workflow;
    private volatile JsonNode wire;
    private ObjectNode suite, job, approval;
    private boolean lost;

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
        workflow = new EvaluationWorkflow(new EvaluationClient(server.getAddress().getPort(), token, 3000), f.resources,this);
    }

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
    }

    public void execute(Runnable task) {
        task.run();
    }

    public ObjectNode generate(Actor actor, String key, JsonNode input) {
        generations.incrementAndGet();
        var answer = JSON.createObjectNode().put("run_id",id());
        answer.putArray("items").addObject().put("input","订单状态").put("expected_text","已发货").putArray("rubrics");
        return answer;
    }

    public Experiment prepare(Actor actor, JsonNode data, JsonNode request) {
        return (version, sample, key) -> {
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

    private JsonNode call(String route, String key, ObjectNode body) throws Exception {
        return (JsonNode) workflow.handle(f.actor, "/v1/" + route, key, body).body();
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
        assertEquals("baseline",wire.at("/observations/3/version_label").asText());
        assertFalse(wire.has("confirmed_run_count"));
        suite.put("version_id","sver-2");
        assertThrows(Failure.class, () -> call("jobs",id(),job));
        assertFalse(call("approvals/sver-2",null,null).get("approved").asBoolean());
        assertEquals(4,trials.get());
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
