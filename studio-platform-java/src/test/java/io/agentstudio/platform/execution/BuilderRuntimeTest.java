package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.A2uiCardsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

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
        assertTrue(BuiltinAgent.resolve(saved.path("id").asText()).matches(saved));
        saved.put("id", "studio-internal-builder-v2");
        assertFalse(BuiltinAgent.resolve(saved.path("id").asText()).matches(saved));
        definition.put("name", "Agent 创建助手");
        assertFalse(BuiltinAgent.resolve(saved.path("id").asText()).matches(saved));
        member.put("name", "Agent 创建助手");
        assertTrue(BuiltinAgent.resolve(saved.path("id").asText()).matches(saved));
        saved.put("id", "studio-internal-a2ui-builder-v1");
        assertFalse(BuiltinAgent.resolve(saved.path("id").asText()).matches(saved));
        member.put("name", "卡片设计助手");
        definition.put("name", "卡片设计助手");
        assertTrue(BuiltinAgent.resolve(saved.path("id").asText()).matches(saved));
        assertThrows(ConfigurationStore.Failure.class, () -> BuiltinAgent.resolve("studio-internal-unknown-v1"));
        member.putArray("skills").addObject().put("id", "user-skill");
        assertThrows(ConfigurationStore.Failure.class, () -> BuiltinAgent.CARD.validate(saved));
        member.putArray("skills");
        definition.withArray("members").addObject().put("name", "extra");
        assertFalse(BuiltinAgent.CARD.matches(saved));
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

    static void verifyCardDefinition(JsonNode definition, ObjectNode files) {
        assertTrue(definition.path("system").asText().contains(A2uiCardsApi.systemPrompt()));
        var pins = definition.path("skills");
        assertEquals(5, pins.size());
        assertTrue(BuiltinAgent.CARD.pins().equals(pins));
        assertFalse(BuiltinAgent.SKILL.pins().equals(pins));
        var changed = pins.deepCopy();
        ((ObjectNode) changed.get(0)).put("version", "changed");
        assertFalse(BuiltinAgent.CARD.pins().equals(changed));
        files.remove("AGENTS.md");
        assertTrue(BuiltinAgent.CARD.files().equals(files));
        for (var pin : pins) {
            String prefix = "skills/" + pin.path("name").asText() + "/";
            assertTrue(files.path(prefix + "SKILL.md").asText().startsWith("---\nname: "
                    + pin.path("name").asText() + "\n"));
            assertFalse(files.path(prefix + "LICENSE.txt").asText().isBlank());
        }
        assertTrue(files.path("skills/card-h5-adapt/references/mobile.md").asText().contains("320"));
        assertFalse(BuiltinAgent.CARD.files().equals(files.deepCopy()
                .put("skills/card-h5-adapt/references/mobile.md", "changed")));
        assertTrue(definition.path("maxIters").asInt() > 1);
        assertFalse(definition.at("/tools/0/defaultConfig/enabled").asBoolean(true));
        var enabled = new java.util.ArrayList<String>();
        for (var tool : definition.at("/tools/0/configs"))
            if (tool.path("enabled").asBoolean()) enabled.add(tool.path("name").asText());
        assertEquals(java.util.List.of("load_skill_through_path"), enabled);
        assertTrue(definition.path("mcpServers").isEmpty());
        assertEquals("1", files.path(BuiltinAgent.NO_MEMORY_FILE).textValue());
    }

    static void verifyProgress(HttpServer server, URI base, AgentBuilderApi api,
                               Fixture fixture, String environment) throws Exception {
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
        var agentSteps = JSON.createArrayNode();
        var steps = new ArrayList<String>();
        var deltas = new StringBuilder();
        JsonNode done = null;
        for (var frame : response.body().split("\n\n")) {
            var event = JSON.readTree(frame.substring(6));
            assertNull(done);
            switch (event.path("type").asText()) {
                case "progress" -> {
                    Instant.parse(event.at("/record/at").asText());
                    if ("agent".equals(event.at("/record/step").asText())) {
                        assertTrue(steps.contains("submitted"));
                        agentSteps.add(event.get("record"));
                    } else {
                        records.add(event.get("record"));
                        steps.add(event.at("/record/step").asText());
                    }
                }
                case "delta" -> {
                    assertFalse(steps.isEmpty());
                    deltas.append(event.path("text").textValue());
                }
                case "done" -> done = event;
                default -> fail(event.toString());
            }
        }
        assertEquals(List.of("accepted", "runtime", "submitted", "model", "reply",
                "session_retained", "validated"), steps);
        assertNotNull(done);
        assertFalse(done.path("session").has("runtimeBinding"));
        var turn = done.at("/session/turns/0");
        assertEquals(List.of("model_start", "model_end"), agentSteps.findValuesAsText("kind"));
        assertEquals(agentSteps, turn.get("agentSteps"));
        assertEquals(records, turn.get("records"));
        assertEquals(environment, turn.path("environment").asText());
        assertEquals("harness", turn.path("runner").asText());
        assertEquals(environment, records.at("/1/environment").asText());
        assertEquals("harness", records.at("/1/runner").asText());
        assertEquals("订单助手", deltas.toString());
        assertEquals(JSON.createArrayNode(), turn.get("tools"));
        assertEquals(JSON.createArrayNode(), turn.get("scripts"));
        var reopened = new BuilderStore(db).get(actor.principal(), session);
        assertTrue(reopened.has("runtimeBinding"));
        assertEquals(reopened.at("/runtimeBinding/runtimeSessionId"), turn.get("runtimeSessionId"));
        var store = new BuilderStore(db);
        var history = store.history(actor.principal(), 1, 12);
        assertTrue(history.path("total").asInt() >= 1);
        assertEquals(session, history.at("/items/0/id").asText());
        assertTrue(store.history(actor.principal(), 2, 12).path("items").isEmpty());
        var debug = BuilderObservation.debug(actor.principal(), session, store.readTurns(actor.principal(), session));
        assertEquals(turn.get("reply"), debug.at("/turns/0/reply"));
        assertEquals(32, debug.at("/turns/0/traceId").asText().length());
        assertFalse(debug.has("draft"));
        assertEquals(records, reopened.at("/turns/0/records"));
        assertEquals(agentSteps, reopened.at("/turns/0/agentSteps"));
        assertEquals(turn.path("environment"), reopened.at("/turns/0/environment"));
        assertEquals(turn.path("runner"), reopened.at("/turns/0/runner"));
        var replay = client.send(request, HttpResponse.BodyHandlers.ofString());
        var frames = replay.body().split("\n\n");
        assertEquals(1, frames.length);
        assertEquals(done, JSON.readTree(frames[0].substring(6)));
    }

    static Accounts.Actor owner(Jdbc db, Accounts accounts, String phone) throws Exception {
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
