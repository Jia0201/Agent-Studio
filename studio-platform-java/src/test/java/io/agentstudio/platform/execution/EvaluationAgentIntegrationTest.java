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
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.ExecutionResources;
import io.agentstudio.platform.resources.EvaluationSkillSourceFixture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Real pinning and registration against a synthetic, owner-scoped Agent execution gateway. */
class EvaluationAgentIntegrationTest extends EvaluationGatewayFixture {
    @Test
    void nativeClientCannotRunAnyEvaluationAndFullIsolationCannotBeDowngraded() throws Exception {
        var f = BuilderRuntimeTest.fixture();
        var store = new ConfigurationStore(f.source());
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            try (x) {
                violations.add(x.getRequestURI().getPath());
                x.sendResponseHeaders(503, -1);
            }
        });
        server.start();
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            for (var mode : List.of(SessionMode.OFF, SessionMode.EXECUTION, SessionMode.REQUIRED)) {
                var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode.setting));
                var official = new OfficialServiceClient(base, id(), JSON.createArrayNode(), 8, origins)
                        .dynamicScopes("default");
                // Native, a downgrade from full isolation, and a scoped client missing its runtime.
                if (mode != SessionMode.REQUIRED) official.runtime(base, id());
                official.eventPort(base.getPort());
                var links = new ExecutionLinks(f.source(), store, new DefinitionCompiler(JSON.createObjectNode(),
                        f.resources()), official);
                try (var testing = new AgentTestingApi(f.resources(), store, links)) {
                    var agent = new EvaluationAgent(testing, mode == SessionMode.EXECUTION, evaluation);
                    var body = JSON.createObjectNode().put("deployment_id", f.deployment());
                    for (String stage : List.of("seed", "expand")) {
                        var failure = assertThrows(ConfigurationStore.Failure.class,
                                () -> agent.generate(f.actor(), id(), body.put("stage", stage)));
                        assertEquals(503, failure.status);
                        assertEquals("EVALUATION_RUNTIME_UNAVAILABLE", failure.getMessage());
                    }
                    assertEquals("EVALUATION_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                            () -> agent.prepare(f.actor(), body, body)).getMessage());
                    if (mode != SessionMode.EXECUTION) {
                        assertEquals("EVALUATION_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                                () -> links.builderRuntime(f.resources()).evaluation(
                                        f.actor(), f.deployment(), evaluation, false)).getMessage());
                    }
                }
            }
            assertTrue(violations.isEmpty(), violations::toString);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @EnumSource(value = SessionMode.class, names = {"EXECUTION", "REQUIRED"})
    void seedExpansionTargetAndJudgeUseGatewayAndOnlyJudgeSeesReference(SessionMode mode) throws Exception {
        var f = BuilderRuntimeTest.fixture();
        var actor = f.actor();
        String owner = String.join("/", actor.tenantId(), actor.spaceId(), actor.userId());
        var store = new ConfigurationStore(f.source());
        var target = (ObjectNode) AgentPublicationsTest.definition("查询助手");
        String version = id();
        target.putObject("presentation").put("versionId", version).put("kind", "single")
                .put("templateKey", "single").put("goal","查询").putObject("members")
                .putObject("main").put("role","main");
        var member = (ObjectNode) target.at("/members/0");
        member.put("systemPrompt", "只负责回答问题");
        member.putObject("model").put("id", f.deployment()).put("revision","1");
        var resources = new ExecutionResources(f.resources());
        String baseline = id();
        var previous = target.deepCopy();
        ((ObjectNode) previous.get("presentation")).put("versionId", baseline);
        ((ObjectNode) previous.at("/members/0")).put("systemPrompt", "历史回答口径");
        String application = store.save(actor.principal(), null, null, "create",
                resources.freezeDefinition(actor.principal(), previous)).path("id").asText();
        var publications = new AgentPublications(store, f.resources(), (a,s) -> AgentPublicationsTest.receipt(s));
        publications.publish(actor, application, JSON.createObjectNode().put("expectedRevision",1)
                .put("expectedDeploymentRevision",0), "publish-baseline");
        var skill = new EvaluationSkillSourceFixture(f.resources(), actor);
        member.putArray("skills").addObject().put("id", skill.pin.get("skill_id").asText())
                .put("revision", skill.pin.get("published_version").asText());
        store.save(actor.principal(), application, 1L, "update", resources.freezeDefinition(actor.principal(), target));
        publications.publish(actor, application, JSON.createObjectNode().put("expectedRevision",2)
                .put("expectedDeploymentRevision",1), "publish-candidate");
        var server = gateway(mode, owner);
        try (var sockets = new SkillTurnSocketFixture()) {
            String token = id();
            String controlToken = id();
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode.setting));
            var official = new OfficialServiceClient(base, controlToken, JSON.createArrayNode(), 8, origins)
                    .dynamicScopes("default").runtime(base, token);
            var peer = new FutureTask<Void>(() -> {
                try {
                    serveTurns(sockets, owner, token, controlToken, mode);
                    return null;
                } finally {
                    sockets.close();
                }
            });
            var links = new ExecutionLinks(f.source(), store,
                    new DefinitionCompiler(JSON.createObjectNode(), f.resources()).skillFiles(skill.files::resolve), official);
            try (var testing = new AgentTestingApi(f.resources(), store, links)) {
                var agent = new EvaluationAgent(testing, mode == SessionMode.REQUIRED, evaluation);
                var request = JSON.createObjectNode().put("deployment_id", f.deployment()).put("count",1)
                        .put("conversation_id", id())
                        .put("stage","seed").put("scenario","订单查询").put("criteria","引用接口状态");
                request.putArray("materials").addObject().put("name","PRD.md").put("content","缺失订单返回 404");
                assertEquals("EVALUATION_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                        () -> agent.generate(actor, id(), request)).getMessage());
                official.eventPort(sockets.port());
                // The gateway already has both releases. Evaluation must reuse these registrations.
                for (long revision : List.of(1L, 2L))
                    links.preparePublication(store.byRevision(actor.principal(), application, revision));
                assertEquals(2, registered.size());
                var thread = new Thread(peer, "eval-test-peer");
                thread.setDaemon(true);
                thread.start();
                var seeds = agent.generate(actor, id(), request);
                assertEquals("查询缺失订单", seeds.at("/items/0/input").asText());
                request.put("stage", "expand").put("confirmed_seeds", true).set("seeds", seeds.get("items"));
                var expanded = agent.generate(actor, id(), request);
                assertEquals("另一个不存在的订单", expanded.at("/items/0/input").asText());
                var suite = JSON.createObjectNode().put("application_id", application);
                suite.putObject("evaluation_plan").put("scenario","订单").put("criteria","引用状态").put("threshold",0.7);
                var job = JSON.createObjectNode().put("candidate_version_id", version)
                        .put("baseline_version_id", baseline).put("judge_deployment_id", f.deployment());
                var experiment = agent.prepare(actor, suite, job);
                String candidateJudge = id(), baselineJudge = id();
                var observation = experiment.observe(version, seeds.at("/items/0"), id(), candidateJudge);
                var next = experiment.observe(version, expanded.at("/items/0"), id(), candidateJudge);
                var comparison = experiment.observe(baseline, seeds.at("/items/0"), id(), baselineJudge);
                var previousNext = experiment.observe(baseline, expanded.at("/items/0"), id(), baselineJudge);
                assertEquals("good_case", observation.at("/judge/label").asText());
                assertNotEquals(observation.at("/judge/run_id"), observation.at("/transcript/run_id"));
                assertNotEquals(observation.at("/judge/run_id"), next.at("/judge/run_id"));
                assertNotEquals(comparison.at("/judge/run_id"), previousNext.at("/judge/run_id"));
                assertNotEquals(observation.at("/judge/run_id"), comparison.at("/judge/run_id"));
                var skillSuite = JSON.createObjectNode();
                skillSuite.set("skill", skill.pin);
                var query = skillSuite.putArray("trigger_queries").addObject()
                        .put("query", "检查订单状态").put("should_trigger", true);
                var task = skillSuite.putArray("benchmark_cases").addObject().put("prompt", "读取订单");
                task.putArray("expected_assertions").add("404");
                var skillJob = job.deepCopy().put("application_id", application).put("threshold", 0.7);
                // This historical version has a different system prompt and is not a valid no-Skill control.
                assertEquals("EVALUATION_SKILL_BASELINE_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                        () -> agent.prepareSkill(actor, skillSuite, skillJob, skill.versionId)).getMessage());
                assertEquals(10, messages.size());
                skillJob.remove("baseline_version_id");
                var live = agent.prepareSkill(actor, skillSuite, skillJob, skill.versionId);
                var trigger = live.observe(version, query, id(), id());
                assertEquals("loaded", trigger.path("activation").asText());
                assertFalse(trigger.has("judge"));
                var actual = live.observe(version, task, id(), id());
                assertEquals("loaded", actual.path("activation").asText());
                assertTrue(actual.path("assertions_passed").asBoolean());
                assertEquals("good_case", actual.at("/judge/label").asText());
                assertNotEquals(actual.path("run_id"), actual.at("/judge/run_id"));
                assertFalse(actual.toString().contains("excluded-tool-content"));
                assertEquals("检查订单状态", messages.get(10));
                assertEquals("读取订单", messages.get(11));
                var evidence = JSON.readTree(messages.get(12));
                assertEquals("404", evidence.at("/criteria/expected_assertions/0").asText());
                assertEquals("loaded", evidence.path("skill_activation").asText());
                assertFalse(messages.get(12).contains("excluded-tool-content"));
                peer.get(10, TimeUnit.SECONDS);
                assertEquals(13, messages.size());
                assertEquals(10, sessions.size());
                assertEquals(10, turnSessions.stream().distinct().count());
                assertEquals(turnSessions.get(0), turnSessions.get(1));
                assertEquals(turnSessions.get(3), turnSessions.get(5));
                assertEquals(turnSessions.get(7), turnSessions.get(9));
                assertNotEquals(turnSessions.get(3), turnSessions.get(7));
                for (int index : List.of(0, 3, 7)) {
                    var events = history.get(turnSessions.get(index));
                    assertEquals(8, events.size());
                    assertEquals(5, events.get(4).get("seq").asInt());
                }
                assertTrue(messages.get(0).contains("缺失订单返回 404"));
                assertEquals("expand", JSON.readTree(messages.get(1)).path("stage").asText());
                assertFalse(JSON.readTree(messages.get(1)).has("conversation_id"));
                assertEquals("查询缺失订单",messages.get(2));
                assertEquals("预期 404",JSON.readTree(messages.get(3)).get("expected_text").asText());
                assertEquals("返回 404",JSON.readTree(messages.get(3)).get("output_text").asText());
                var calls = JSON.readTree(messages.get(3)).path("tool_calls");
                assertEquals(1, calls.size());
                assertEquals("load_skill_through_path", calls.at("/0/name").textValue());
                assertEquals(JSON.createObjectNode(), calls.at("/0/arguments"));
                assertFalse(messages.get(3).contains("excluded-tool-content"));
                assertEquals("另一个不存在的订单", messages.get(4));
                assertEquals(messages.get(4), JSON.readTree(messages.get(5)).get("input").asText());
                assertFalse(JSON.readTree(messages.get(5)).has("threshold"));
                assertEquals("查询缺失订单", messages.get(6));
                assertEquals("历史版本未找到订单",JSON.readTree(messages.get(7)).get("output_text").asText());
                assertTrue(JSON.readTree(messages.get(7)).path("tool_calls").isEmpty());
                assertEquals(messages.get(4), messages.get(8));
                assertEquals(4, registered.size());
                assertTrue(closed.isEmpty(), closed::toString);
                assertTrue(violations.isEmpty(), violations::toString);

                // An already compiled release must not start a chat after its deployment is removed.
                try (var c = f.source().getConnection();
                     var p = c.prepareStatement("UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?")) {
                    p.setString(1, f.deployment());
                    assertEquals(1, p.executeUpdate());
                }
                var unavailable = assertThrows(ConfigurationStore.Failure.class, () -> agent.prepare(actor, suite, job));
                assertEquals("EVALUATION_TARGET_MODEL_UNAVAILABLE", unavailable.getMessage());
                assertEquals(422, unavailable.status);
                assertEquals(13, messages.size());
            } catch (Exception failure) {
                if (peer.isDone()) peer.get();
                throw failure;
            }
        } finally {
            server.stop(0);
        }
    }

    private void serveTurns(SkillTurnSocketFixture sockets, String owner, String token, String controlToken, SessionMode mode)
            throws Exception {
        for (int turn = 0; turn < 13; turn++) {
            String session;
            JsonNode events;
            try (var connection = sockets.accept(owner, token, controlToken)) {
                var command = connection.command();
                assertEquals("submit", command.path("op").asText());
                String chat = command.path("chatId").asText();
                session = sessions.get(chat);
                var receipt = answer(mode, session, (ObjectNode) command.get("turn"));
                connection.emit(((ObjectNode) receipt).put("chatId", chat));
                events = history.get(session);
                if (turn != 2) {
                    int start = receipt.get("inputEventSeq").asInt() - 1;
                    for (int i = start; i < events.size(); i++) connection.emit(events.get(i));
                    awaitClientClose(connection);
                    continue;
                }
                // Drop the candidate's socket after admission and two events.
                connection.emit(events.get(0));
                connection.emit(events.get(1));
                connection.disconnect();
            }
            try (var subscription = sockets.accept(owner, token, null)) {
                var command = subscription.command();
                assertEquals("subscribe", command.path("op").asText());
                assertEquals(session, command.path("sessionId").asText());
                // The client resumes from the last consumed frame, which may be behind the sender.
                int cursor = command.path("after").asInt(-1);
                assertTrue(cursor >= 0 && cursor <= 2);
                for (int i = cursor; i < events.size(); i++) subscription.emit(events.get(i));
                awaitClientClose(subscription);
            }
        }
    }

    private JsonNode answer(SessionMode mode, String session, ObjectNode input) throws java.io.IOException {
        var response = JSON.createObjectNode();
        String system = systems.get(session), message = input.get("message").asText(), run = id();
        messages.add(message);
        String output = system.equals(evaluation.seedPrompt()) && "expand".equals(JSON.readTree(message).path("stage").asText())
                ? """
                {"items":[{"input":"另一个不存在的订单","expected_text":"预期 404","rubrics":[]}]}
                """ : system.equals(evaluation.seedPrompt())
                ? """
                {"items":[{"input":"查询缺失订单","expected_text":"预期 404","rubrics":[]}]}
                """ : system.equals(evaluation.judgePrompt())
                ? """
                {"meaningful":true,"needs_review":false,"score":0.8,"explanation":"符合接口定义"}
                """ : system.equals("历史回答口径") ? "历史版本未找到订单" : "返回 404";
        var raw = JSON.createArrayNode();
        raw.addObject().put("id",id()).put("type","user.message").putObject("payload").put("text", message).put("turn_id",run);
        raw.addObject().put("type","session.run_started").putObject("payload").put("run_id",run).put("turn_id",run);
        if (system.equals("只负责回答问题")) {
            String action = id();
            raw.addObject().put("type","tool.call").put("source","member_orders")
                    .putObject("payload").put("toolName","load_skill_through_path").put("toolCallId", action)
                    .putObject("arguments").put("input","excluded-tool-content");
            raw.addObject().put("type","tool.result").put("source","member_orders")
                    .putObject("payload").put("toolName","load_skill_through_path").put("toolCallId", action)
                    .put("isError", false).put("output","excluded-tool-content");
        }
        raw.addObject().put("type","agent.message").putObject("payload").put("text",output);
        raw.addObject().put("type","session.status_idle").putObject("payload");
        raw.forEach(event -> ((ObjectNode) event.path("payload")).put("run_id",run));
        appendTurn(session, raw);
        response.put("sessionId",session).put("runtimeSessionId",session).put("chatId",session)
                .put("runtime","agentscope").put("engine",ENGINE).put("isolation",mode.isolation)
                .put("inputEventId", raw.get(0).get("id").asText())
                .put("inputEventSeq",raw.get(0).get("seq").asText()).put("runId", run).put("accepted",true);
        return response;
    }
}
