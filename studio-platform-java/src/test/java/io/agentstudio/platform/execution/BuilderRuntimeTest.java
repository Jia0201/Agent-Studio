package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.A2uiCardsApi;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.applications.SkillBuilderModel;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class BuilderRuntimeTest {

    private static final String EVENTS =
            """
            [
              {"seq":1,"type":"user.message","payload":{"text":"task","turn_id":"turn"}},
              {"seq":2,"type":"session.run_started","payload":{"run_id":"r1","turn_id":"turn"}},
              {"seq":3,"type":"agent.message","payload":{"text":"answer"}},
              {"seq":4,"type":"agent.child_message","payload":{"text":"child"}},
              {"seq":5,"type":"session.status_idle","payload":{}}
            ]
            """;

    @Test
    void onlyAUniqueSuccessfulTurnCanProduceDraftOperations() throws Exception {
        var saved = JSON.createObjectNode();
        var events = JSON.readTree(EVENTS);
        assertEquals(
                new BuilderRuntime.Result("answer", "session", "r1"),
                BuilderRuntime.project("session", saved, events, "task"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> BuilderRuntime.project("session", saved, events, "foreign"));
        var incomplete = (ArrayNode) events.deepCopy();
        incomplete.remove(4);
        assertNull(BuilderRuntime.project("session", saved, incomplete, "task"));
        incomplete.addObject().put("seq", 5).put("type", "session.error");
        assertEquals(
                "BUILDER_MODEL_FAILED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> BuilderRuntime.project("session", saved, incomplete, "task"))
                        .getMessage());
        incomplete.add(events.get(1));
        assertEquals(
                "BUILDER_DELIVERY_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> BuilderRuntime.project("session", saved, incomplete, "task"))
                        .getMessage());
    }

    @Test
    void builtInDefinitionsHaveDistinctPinnedIdentities() {
        var saved = JSON.createObjectNode().put("id", "studio-internal-skill-builder-v1");
        var definition = saved.putObject("definition").put("name", "Skill 创建助手");
        var member = definition.putArray("members").addObject().put("name", "Skill 创建助手");
        assertTrue(BuilderRuntime.knownDefinition(saved));
        saved.put("id", "studio-internal-builder-v2");
        assertFalse(BuilderRuntime.knownDefinition(saved));
        definition.put("name", "Agent 创建助手");
        assertFalse(BuilderRuntime.knownDefinition(saved));
        member.put("name", "Agent 创建助手");
        assertTrue(BuilderRuntime.knownDefinition(saved));
        saved.put("id", "studio-internal-a2ui-builder-v1");
        assertFalse(BuilderRuntime.knownDefinition(saved));
        member.put("name", "卡片设计助手");
        definition.put("name", "卡片设计助手");
        assertTrue(BuilderRuntime.knownDefinition(saved));
        saved.put("id", "studio-internal-unknown-v1");
        assertFalse(BuilderRuntime.knownDefinition(saved));
    }

    @Test
    void ownerDeploymentIsPinnedAndOnlyAnOfficialPrivateChatIsCreated() throws Exception {
        exerciseBuilder(false, null);
    }

    @Test
    void progressIsDurableAndDoesNotReplayOnRepeatedAdmission() throws Exception {
        exerciseBuilder(true, null);
    }

    @Test
    void cardDesignUsesDedicatedToolFreeAssistantAndOnlyDispatchesOnce() throws Exception {
        exerciseBuilder(false, """
                {"version":"1.0","createSurface":{"surfaceId":"s","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}}
                {"version":"1.0","updateComponents":{"surfaceId":"s","components":[{"id":"root","component":"Text","text":{"@path":"/title"}}]}}
                {"version":"1.0","updateDataModel":{"surfaceId":"s","path":"/","value":{"title":"示例"}}}
                """);
    }

    record Fixture(JdbcDataSource source, Jdbc db, Accounts.Actor actor, Resources resources, String deployment) {}

    static Fixture fixture() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(source);
        try (var connection = db.connection()) {
            ProjectionFixture.install(connection);
        }
        var accounts = new Accounts(db, true);
        var actor = owner(db, accounts, "19900000001");
        var resources = new Resources(db, new byte[32], Set.of());
        var connection =
                JSON.<JsonNode>valueToTree(
                        resources.customConnection(
                                actor,
                                JSON.readTree(
                                        """
                                        {"name":"Provider","protocol":"openai","baseUrl":"https://example.org/v1",
                                         "credentialAlias":"Fixture","apiKey":"fixture-key-only"}
                                        """)));
        var spec =
                (ObjectNode)
                        JSON.readTree(
                                """
                                {"name":"Deployment","model":"chat-model",
                                 "capabilities":{"operations":["chat"],"parameters":[]},"parameters":{}}
                                """);
        spec.put("providerId", connection.path("providerId").asText());
        spec.put("credentialId", connection.path("credentialId").asText());
        String deployment = resources.deployment(actor, null, spec).path("id").asText();
        return new Fixture(source, db, actor, resources, deployment);
    }

    private void exerciseBuilder(boolean viaApi, String cardAnswer) throws Exception {
        var fixture = fixture();
        var source = fixture.source();
        var db = fixture.db();
        var actor = fixture.actor();
        var other = owner(db, new Accounts(db, true), "19900000002");
        var resources = fixture.resources();
        String deployment = fixture.deployment();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var workers = Executors.newFixedThreadPool(3);
        server.setExecutor(workers);
        var registration = new AtomicReference<JsonNode>();
        var selectedAgentRuntime = new AtomicReference<String>();
        var selectedChatRuntime = new AtomicReference<String>();
        var chatTitle = new AtomicReference<String>();
        var files = JSON.createObjectNode();
        var delivered = new AtomicInteger();
        var submitted = new AtomicReference<String>();
        var scope = new AtomicReference<String>();
        var previews = new AtomicInteger();
        var chats = new AtomicInteger();
        var subscribedAt = new AtomicInteger();
        var admitted = new CountDownLatch(1);
        var snapshots = new AtomicInteger();
        var released = new AtomicReference<>(false);
        var proposal = "{\"reply\":\"订单助手\",\"changes\":{\"name\":\"订单\"}}";
        server.createContext(
                "/",
                exchange -> {
                    var path = exchange.getRequestURI().getPath();
                    int status = 200;
                    JsonNode body = JSON.createObjectNode();
                    if (path.startsWith("/api/v1/namespaces/")) {
                        scope.set(path.substring(path.lastIndexOf('/') + 1));
                    } else if (path.equals("/api/workspaces")) {
                        body = JSON.createObjectNode().put("id","builder-fixture");
                    } else if (path.equals("/api/workspaces/builder-fixture/file")) {
                        var file = JSON.readTree(exchange.getRequestBody());
                        files.set(file.get("path").asText(),file.get("content"));
                    } else if (path.equals("/api/workspaces/builder-fixture/publish")) {
                        body = JSON.createObjectNode().put("version",1).put("digest","fixture-digest");
                    } else if (path.startsWith("/api/v1/agents/")) {
                        if (registration.get() == null) status = 404;
                        else body = registration.get();
                    } else if (path.equals("/api/v1/agents")) {
                        selectedAgentRuntime.set(exchange.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"));
                        var request = (ObjectNode) JSON.readTree(exchange.getRequestBody());
                        var definition = (ObjectNode) request.remove("definition");
                        var result = JSON.createObjectNode();
                        result.set("agent", request.put("status", "active"));
                        result.set("definition", definition.put("version", 1));
                        registration.set(result);
                        body = result;
                    } else if (path.equals("/api/v1/chats")) {
                        chats.incrementAndGet();
                        selectedChatRuntime.set(exchange.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"));
                        var chat = (ObjectNode) JSON.readTree(exchange.getRequestBody());
                        chatTitle.set(chat.path("title").asText());
                        chat.put("id", "c").put("sessionId", "s").put("runtimeSessionId", "dp");
                        body = JSON.createObjectNode().set("chat", chat);
                    } else if (path.equals("/api/v1/chats/c/turns")) {
                        submitted.set(JSON.readTree(exchange.getRequestBody()).path("message").asText());
                        if (delivered.incrementAndGet() > 4) {
                            exchange.close();
                            return;
                        }
                        if (viaApi || delivered.get() == 2) admitted.countDown();
                        body =
                                JSON.createObjectNode()
                                        .put("chatId", "c")
                                        .put("sessionId", "s")
                                        .put("runtimeSessionId", "dp");
                    } else if (path.equals("/api/sessions/dp/events/stream")
                            && "after=0&event_deltas=agent.message".equals(exchange.getRequestURI().getRawQuery())
                            && "text/event-stream".equals(exchange.getRequestHeaders().getFirst("Accept"))
                            && ("namespace:default:" + scope.get()).equals(
                                    exchange.getRequestHeaders().getFirst("X-Builder-Internal-User"))) {
                        if (previews.incrementAndGet() == 2) {
                            exchange.sendResponseHeaders(404, -1);
                            exchange.close();
                            return;
                        }
                        subscribedAt.set(delivered.get());
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream;charset=UTF-8");
                        exchange.sendResponseHeaders(200, 0);
                        try (var stream = exchange.getResponseBody()) {
                            stream.write(": connected\n\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            stream.flush();
                            try {
                                if (!admitted.await(5, TimeUnit.SECONDS)) return;
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                            stream.write(BuilderReplyFeedTest.start());
                            stream.write(BuilderReplyFeedTest.delta("{\"reply\":\"订单"));
                            stream.flush();
                            stream.write(BuilderReplyFeedTest.delta("助手\",\"changes\":{\"name\":\"订单\"}}"));
                        }
                        return;
                    } else if (path.equals("/api/sessions/dp/events")) {
                        if (!("namespace:default:" + scope.get())
                                .equals(
                                        exchange.getRequestHeaders()
                                                .getFirst("X-Builder-Internal-User"))) status = 403;
                        body = JSON.readTree(EVENTS);
                        if (chats.get() == 4 && delivered.get() == 3) status = 404;
                        else if (chats.get() > delivered.get() && chats.get() < 4)
                            body = JSON.createArrayNode();
                        else if (cardAnswer != null) {
                            ((ObjectNode) body.at("/0/payload")).put("text", submitted.get());
                            ((ObjectNode) body.at("/2/payload")).put("text", cardAnswer);
                        } else if (viaApi) {
                            ((ObjectNode) body.at("/0/payload")).put("text", submitted.get());
                            ((ObjectNode) body.at("/2/payload")).put("text", proposal);
                            for (int i = 2; i < body.size(); i++) ((ObjectNode) body.get(i)).put("seq", i + 2);
                            var event = JSON.createObjectNode().put("seq", 3).put("type", "span.model_request_start");
                            event.putObject("payload").put("private", "not-for-client");
                            ((ArrayNode) body).insert(2, event);
                            if (snapshots.incrementAndGet() == 1)
                                body = JSON.createArrayNode().add(body.get(0)).add(body.get(1)).add(event);
                        } else if (delivered.get() == 2) {
                            ((ObjectNode) body.at("/2/payload")).put("text", proposal);
                            // A final-only implementation cannot satisfy this handshake.
                            if (!released.get() && snapshots.incrementAndGet() < 6)
                                body = JSON.createArrayNode().add(body.get(0)).add(body.get(1));
                        }
                    } else status = 404;
                    var bytes = JSON.writeValueAsBytes(body);
                    exchange.sendResponseHeaders(status, bytes.length);
                    exchange.getResponseBody().write(bytes);
                    exchange.close();
                });
        server.start();
        try {
            var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var official =
                    new OfficialServiceClient(base, "fixture")
                            .dynamicScopes("default")
                            .runtime(base, "fixture-internal-service-token-32-bytes");
            var compiler = new DefinitionCompiler(JSON.createObjectNode(), resources);
            var links =
                    new ExecutionLinks(source, new ConfigurationStore(source), compiler, official);
            if (cardAnswer != null) {
                var model = SkillBuilderModel.agent(resources, links, false);
                var api = new A2uiCardsApi(resources, model);
                var request = JSON.createObjectNode()
                        .put("deploymentId", deployment).put("scenario", "设计发货进度卡");
                assertEquals("BUILDER_MODEL_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                        () -> model.createCard(other, deployment, "test", "test", "other")).getMessage());
                assertNull(registration.get());
                var result = api.generateCard(actor, "card-turn", request);
                assertEquals(result, api.generateCard(actor, "card-turn", request));
                assertEquals(1, delivered.get());
                assertTrue(chatTitle.get().startsWith("卡片设计助手 "));
                assertEquals("agentscope", selectedChatRuntime.get());
                var definition = registration.get().path("definition");
                assertTrue(definition.path("system").asText().contains(A2uiCardsApi.systemPrompt()));
                assertTrue(definition.path("skills").isEmpty());
                assertTrue(definition.path("mcpServers").isEmpty());
                assertEquals("1", files.path(BuilderRuntime.NO_MEMORY_FILE).textValue());
                assertTrue(submitted.get().contains("设计发货进度卡"));
                assertFalse(submitted.get().contains(deployment));
                assertTrue(result.path("a2uiJsonl").asText().contains("示例"));
                return;
            }
            if (viaApi) {
                var apps = new AgentApplicationsApi(new ConfigurationStore(source), resources, links);
                verifyProgress(server, base, new AgentBuilderApi(apps, deployment), fixture, false);
                assertEquals(1, delivered.get());
                return;
            }
            var runtime = links.builderRuntime(resources);
            assertThrows(
                    ConfigurationStore.Failure.class,
                    () -> runtime.generate(other, deployment, "system", "task", "forbidden"));
            assertNull(registration.get());
            assertEquals(
                    new BuilderRuntime.Result("answer", "dp", "r1"),
                    runtime.generate(actor, deployment, "system\n", "task", "first"));
            var definition = registration.get().path("definition");
            assertEquals("system", definition.path("system").asText());
            assertEquals("1", files.path(BuilderRuntime.NO_MEMORY_FILE).textValue());
            assertEquals("builder-fixture", definition.path("workspaceId").asText());
            assertTrue(definition.path("skills").isEmpty());
            assertTrue(definition.path("mcpServers").isEmpty());
            assertFalse(definition.at("/tools/0/defaultConfig/enabled").asBoolean(true));
            String id = definition.path("model").asText().substring("studio:".length());
            var pin = JSON.readTree(new CompiledSnapshots(db).model(id));
            assertEquals(deployment, pin.at("/source/deploymentId").asText());
            assertEquals(actor.userId(), pin.at("/source/userId").asText());
            assertFalse(pin.toString().contains("fixture-key-only"));
            assertEquals(0, previews.get());
            assertEquals("agentscope", selectedAgentRuntime.get());
            assertEquals("agentscope", selectedChatRuntime.get());
            var chunks = new ArrayList<String>();
            var records = new BuilderRunRecords(null);
            var tails = new ArrayList<String>();
            records.skillPreview(tails::add);
            assertEquals(
                    new BuilderRuntime.Result(proposal, "dp", "r1"),
                    runtime.generate(actor, deployment, "system", "task", "stream", text -> {
                        chunks.add(text);
                        if (chunks.size() == 2) released.set(true);
                    }, records));
            assertTrue(tails.isEmpty(), "The homepage builder never sends proposal fragments");
            assertTrue(snapshots.get() > 0 && snapshots.get() < 6);
            assertEquals(List.of("订单", "助手"), chunks);
            assertEquals(1, previews.get());
            assertEquals(1, subscribedAt.get());
            // A runtime with no preview endpoint still returns the durable result exactly once.
            assertEquals(
                    new BuilderRuntime.Result("answer", "dp", "r1"),
                    runtime.generate(actor, deployment, "system", "task", "no-stream", chunks::add));
            assertEquals(List.of("订单", "助手"), chunks);
            assertEquals(2, previews.get());
            // A replicated read that lags creation must not prevent the original dispatch.
            assertEquals(
                    new BuilderRuntime.Result("answer", "dp", "r1"),
                    runtime.generate(actor, deployment, "system", "task", "delayed", chunks::add));
            assertEquals(2, previews.get());
            assertEquals(
                    "BUILDER_DELIVERY_RESULT_UNKNOWN",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () ->
                                            runtime.generate(
                                                    actor, deployment, "system", "task", "lost"))
                            .getMessage());
            assertEquals(5, delivered.get());
            // No dispatch and no subscription to a returned session with stale events.
            assertEquals(
                    "OFFICIAL_SCOPE_MISMATCH",
                    assertThrows(ConfigurationStore.Failure.class, () -> runtime.generate(
                            actor, deployment, "system", "task", "stale", chunks::add)).getMessage());
            assertEquals(5, delivered.get());
            assertEquals(2, previews.get());
            try (var c = db.connection()) {
                for (var table : List.of("studio_agent_app_view", "studio_agent_session_view"))
                    assertEquals(
                            0, Jdbc.number(Jdbc.one(c, "SELECT COUNT(*) AS n FROM " + table), "n"));
            }
        } finally {
            server.stop(0);
            workers.shutdownNow();
        }
    }

    static void verifyProgress(HttpServer server, URI base, AgentBuilderApi api,
                               Fixture fixture, boolean isolated) throws Exception {
        var actor = fixture.actor();
        var db = fixture.db();
        String deployment = fixture.deployment();
        String session = UUID.randomUUID().toString();
        String path = "/api/agent-builder/sessions/" + session;
        var failure = new AtomicReference<Exception>();
        server.createContext(path, exchange -> {
            try (exchange) {
                var stream = (HttpApi.EventStream) api.handle(exchange, actor).body();
                stream.write(exchange, actor::principal);
            } catch (Exception unexpected) {
                failure.set(unexpected);
            }
        });
        var command = JSON.createObjectNode().put("action", "start").put("input", "订单助手")
                .put("builderDeploymentId", deployment).put("mode", "smart").put("revision", 0);
        var request = HttpRequest.newBuilder(base.resolve(path)).header("Accept", "text/event-stream")
                .header("Content-Type", "application/json").header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(command.toString())).timeout(Duration.ofSeconds(15)).build();
        var client = HttpClient.newHttpClient();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertNull(failure.get());
        assertEquals(200, response.statusCode());
        assertFalse(response.body().contains("not-for-client"));
        var records = JSON.createArrayNode();
        var steps = new ArrayList<String>();
        var deltas = new StringBuilder();
        JsonNode done = null;
        for (var frame : response.body().split("\n\n")) {
            var event = JSON.readTree(frame.substring(6));
            assertNull(done);
            switch (event.path("type").asText()) {
                case "progress" -> {
                    records.add(event.get("record"));
                    steps.add(event.at("/record/step").asText());
                    Instant.parse(event.at("/record/at").asText());
                }
                case "delta" -> {
                    assertFalse(steps.isEmpty());
                    deltas.append(event.path("text").textValue());
                }
                case "done" -> done = event;
                default -> fail(event.toString());
            }
        }
        var expected = new ArrayList<>(List.of("accepted", "catalog", "runtime", "submitted", "model", "reply"));
        if (isolated) expected.add("sandbox_closed");
        expected.add("validated");
        assertEquals(expected, steps);
        assertEquals(1, records.at("/1/models").asInt());
        assertNotNull(done);
        var turn = done.at("/session/turns/0");
        assertEquals(records, turn.get("records"));
        assertEquals(isolated ? "sandbox" : "agentscope", turn.path("environment").asText());
        if (isolated) {
            assertEquals("harness", turn.path("runner").asText());
            assertEquals("sandbox", records.at("/2/environment").asText());
            assertEquals("harness", records.at("/2/runner").asText());
            assertEquals("订单助手", deltas.toString());
        }
        assertEquals(JSON.createArrayNode(), turn.get("tools"));
        assertEquals(JSON.createArrayNode(), turn.get("scripts"));
        var reopened = new BuilderStore(db).get(actor.principal(), session);
        assertEquals(records, reopened.at("/turns/0/records"));
        assertEquals(turn.path("environment"), reopened.at("/turns/0/environment"));
        assertEquals(turn.path("runner"), reopened.at("/turns/0/runner"));
        var replay = client.send(request, HttpResponse.BodyHandlers.ofString());
        var frames = replay.body().split("\n\n");
        assertEquals(1, frames.length);
        assertEquals(done, JSON.readTree(frames[0].substring(6)));
    }

    private static Accounts.Actor owner(Jdbc db, Accounts accounts, String phone) throws Exception {
        var identity = accounts.bootstrap(phone, "Controlled-password-2026", "Test");
        return db.read(
                c ->
                        Accounts.actor(
                                Jdbc.one(
                                        c,
                                        Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                                        identity.get("userId"),
                                        identity.get("workspaceId")),
                                ""));
    }
}
