package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.applications.AgentTestingApi;
import io.agentstudio.platform.applications.EvaluationAgent;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.ExecutionResources;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Actual model pinning, private AgentScope definitions, published target and receipt matching.
 * Only the official runtime HTTP peer is a synthetic fixture. */
class EvaluationAgentIntegrationTest {
    private final EvaluationConfiguration evaluation = EvaluationConfiguration.from(Map.of(
            "STUDIO_EVAL_SEED_PROMPT", "seed override", "STUDIO_EVAL_JUDGE_PROMPT", "judge override"));
    private final Map<String,JsonNode> registered = new ConcurrentHashMap<>();
    private final Map<String,JsonNode> history = new ConcurrentHashMap<>();
    private final Map<String,String> systems = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();

    @Test
    void seedAndJudgeHaveSeparateDefinitionsAndOnlyTheJudgeSeesTheReference() throws Exception {
        var f = BuilderRuntimeTest.fixture();
        var actor = f.actor();
        var store = new ConfigurationStore(f.source());
        var target = (ObjectNode) AgentPublicationsTest.definition("查询助手");
        String version = id();
        target.putObject("presentation").put("versionId", version).put("kind", "single")
                .put("templateKey", "single").put("goal","查询").putObject("members")
                .putObject("main").put("role","main");
        var member = (ObjectNode) target.at("/members/0");
        member.put("systemPrompt", "只负责回答问题");
        member.putObject("model").put("id", f.deployment()).put("revision","1");
        var frozen = new ExecutionResources(f.resources()).freezeDefinition(actor.principal(), target);
        String application = store.save(actor.principal(), null, null, "create", frozen).path("id").asText();
        var publications = new AgentPublications(store, f.resources(), (a,s) -> AgentPublicationsTest.receipt(s));
        publications.publish(actor, application, JSON.createObjectNode().put("expectedRevision",1)
                .put("expectedDeploymentRevision",0), "publish");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            try (x) {
                String path = x.getRequestURI().getPath();
                var data = JSON.readTree(x.getRequestBody());
                var input = data instanceof ObjectNode n ? n : JSON.createObjectNode();
                JsonNode answer = respond(path, input);
                byte[] bytes = JSON.writeValueAsBytes(answer);
                x.sendResponseHeaders(answer == null ? 404 : 200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var official = new OfficialServiceClient(base, id()).dynamicScopes("default").runtime(base, id());
            var links = new ExecutionLinks(f.source(), store, new DefinitionCompiler(JSON.createObjectNode(), f.resources()), official);
            try (var testing = new AgentTestingApi(f.resources(), store, links)) {
                var agent = new EvaluationAgent(testing, false, evaluation);
                var request = JSON.createObjectNode().put("deployment_id", f.deployment()).put("count",1)
                        .put("stage","seed").put("scenario","订单查询").put("criteria","引用接口状态");
                request.putArray("materials").addObject().put("name","PRD.md").put("content","缺失订单返回 404");
                var seeds = agent.generate(actor, id(), request);
                assertEquals("查询缺失订单", seeds.at("/items/0/input").asText());
                var suite = JSON.createObjectNode().put("application_id", application);
                suite.putObject("evaluation_plan").put("scenario","订单").put("criteria","引用状态").put("threshold",0.7);
                var job = JSON.createObjectNode().put("candidate_version_id", version).put("judge_deployment_id", f.deployment());
                var observation = agent.prepare(actor, suite, job).observe(version,seeds.at("/items/0"),id());
                assertEquals("good_case", observation.at("/judge/label").asText());
                assertNotEquals(observation.at("/judge/run_id"), observation.at("/transcript/run_id"));
                assertEquals(3, messages.size());
                assertTrue(messages.get(0).contains("缺失订单返回 404"));
                assertEquals("查询缺失订单",messages.get(1));
                assertEquals("预期 404",JSON.readTree(messages.get(2)).get("expected_text").asText());
                assertEquals("返回 404",JSON.readTree(messages.get(2)).get("output_text").asText());
                assertEquals(3, registered.size());

                // An already compiled release must not start a chat after its deployment is removed.
                try (var c = f.source().getConnection();
                     var p = c.prepareStatement("UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?")) {
                    p.setString(1, f.deployment());
                    assertEquals(1, p.executeUpdate());
                }
                var unavailable = assertThrows(ConfigurationStore.Failure.class, () -> agent.prepare(actor, suite, job));
                assertEquals("EVALUATION_TARGET_MODEL_UNAVAILABLE", unavailable.getMessage());
                assertEquals(422, unavailable.status);
                assertEquals(3, messages.size());
            }
        } finally {
            server.stop(0);
        }
    }

    private JsonNode respond(String path, ObjectNode input) {
        var response = JSON.createObjectNode();
        if (path.equals("/api/workspaces")) return response.put("id","test-workspace");
        if (path.endsWith("/publish")) return response.put("version",1).put("digest","test-digest");
        if (path.startsWith("/api/v1/agents/")) return registered.get(path.substring("/api/v1/agents/".length()));
        if (path.equals("/api/v1/agents")) {
            var definition = (ObjectNode) input.remove("definition");
            response.set("agent",input.put("status","active"));
            response.set("definition",definition.put("version",1));
            registered.put(input.get("id").asText(), response);
        } else if (path.equals("/api/v1/chats")) {
            String session = id();
            var system = registered.get(input.get("agentId").asText()).at("/definition/system").asText();
            systems.put(session, system);
            history.put(session, JSON.createArrayNode());
            response.set("chat", input.put("id",session).put("sessionId",session).put("runtimeSessionId",session));
        } else if (path.endsWith("/turns")) {
            String session = path.split("/")[4];
            String system = systems.get(session), message = input.get("message").asText(), run = id();
            messages.add(message);
            String output = system.equals(evaluation.seedPrompt())
                    ? """
                    {"items":[{"input":"查询缺失订单","expected_text":"预期 404","rubrics":[]}]}
                    """ : system.equals(evaluation.judgePrompt())
                    ? """
                    {"meaningful":true,"needs_review":false,"score":0.8,"explanation":"符合接口定义"}
                    """ : "返回 404";
            var raw = JSON.createArrayNode();
            raw.addObject().put("seq",1).put("type","user.message").putObject("payload").put("text", message).put("turn_id",run);
            raw.addObject().put("seq",2).put("type","session.run_started").putObject("payload").put("run_id",run).put("turn_id",run);
            raw.addObject().put("seq",3).put("type","agent.message").putObject("payload").put("text",output);
            raw.addObject().put("seq",4).put("type","session.status_idle").putObject("payload");
            history.put(session,raw);
            response.put("sessionId",session).put("runtimeSessionId",session).put("chatId",session)
                    .put("inputEventSeq","1").put("runId", run).put("accepted",true);
        } else if (path.endsWith("/events")) {
            return history.get(path.split("/")[3]);
        }
        return response;
    }
}
