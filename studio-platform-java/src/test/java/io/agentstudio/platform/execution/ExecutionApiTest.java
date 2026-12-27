package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled transport test. It does not substitute for running official Service. */
class ExecutionApiTest {
    @TempDir Path directory;

    @Test
    void channelsOnlyAcceptSupportedAgentScopeSessionEngines() {
        org.junit.jupiter.api.Assertions.assertFalse(ExecutionLinks.isAgentScopeEngine("agentscope-service-java-2.0.4"));
        assertTrue(ExecutionLinks.isAgentScopeEngine("agentscope-service-java-2.0.5"));
        assertFalse(ExecutionLinks.isAgentScopeEngine("agentscope-service-java-2.1.0-beta2"));
        assertFalse(ExecutionLinks.isAgentScopeEngine("pi-agent-java-0.1.0"));
    }

    @Test
    void fixedConfigurationScopedEventsAndNoRedispatchAfterLostAcknowledgement() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = db.getConnection()) {
            ProjectionFixture.install(connection);
        }
        var principal = new WorkspacePrincipal("tenant-a", "space-a", "user-a");
        var principals =
                Map.of(
                        "test-a",
                        principal,
                        "test-b",
                        new WorkspacePrincipal("tenant-a", "space-b", "user-a"),
                        "test-c",
                        new WorkspacePrincipal("tenant-a", "space-a", "user-c"));
        var resources =
                ConfigurationStore.JSON.readTree(
                        """
{"environmentId":"env-test","vaultIds":[],"models":[{"id":"controlled","revision":"1","tenantId":"tenant-a","workspaceId":"space-a","configuration":{"baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled-model","credentialRef":"CONTROLLED_MODEL_KEY"}}],"mcpBindings":[]}
""");
        var scopes =
                ConfigurationStore.JSON.readTree(
                        """
[{"tenantId":"tenant-a","workspaceId":"space-a","officialTenant":"default","officialNamespace":"studio-tenant-a-space-a"}]
""");
        var calls = new AtomicInteger();
        var decisions = new AtomicInteger();
        var prompts = ConfigurationStore.JSON.createArrayNode();
        var runId = UUID.randomUUID().toString();
        var approval = UUID.randomUUID().toString();
        var turns = new AtomicInteger();
        var assembled = new ArrayList<JsonNode>();
        var registeredAgents = new java.util.concurrent.ConcurrentHashMap<String, JsonNode>();
        var streamQuery = new java.util.concurrent.atomic.AtomicReference<String>();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                "/",
                exchange -> {
                    calls.incrementAndGet();
                    var path = exchange.getRequestURI().getPath();
                    if (path.endsWith("/events/stream")) {
                        streamQuery.set(exchange.getRequestURI().getQuery());
                        byte[] bytes =
                                "id: 8\ndata: {\"sequence\":8}\n\n"
                                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                        exchange.close();
                        return;
                    }
                    JsonNode response;
                    int status = 200;
                    if (path.equals("/api/v1/agents")) {
                        var request = ConfigurationStore.JSON.readTree(exchange.getRequestBody());
                        assembled.add(request.path("definition"));
                        response =
                                ConfigurationStore.JSON.readTree(
                                        "{\"agent\":{\"id\":\"official-agent\",\"tenant\":\"default\",\"namespace\":\"studio-tenant-a-space-a\"}}");
                        var registered =
                                (com.fasterxml.jackson.databind.node.ObjectNode)
                                        request.path("definition").deepCopy();
                        registered.put("version", 1);
                        ((com.fasterxml.jackson.databind.node.ObjectNode) response.path("agent"))
                                .put("id", request.path("id").asText())
                                .put("agentKey", request.path("agentKey").asText())
                                .put("status", "active");
                        ((com.fasterxml.jackson.databind.node.ObjectNode) response)
                                .set("definition", registered);
                        registeredAgents.put(request.path("id").asText(), response);
                    } else if (path.startsWith("/api/v1/agents/")) {
                        response =
                                registeredAgents.get(
                                        path.substring("/api/v1/agents/".length())
                                                .replace("/definition", ""));
                        if (response == null) {
                            status = 404;
                            response = ConfigurationStore.JSON.createObjectNode();
                        }
                    } else if (path.equals("/api/v1/chats"))
                        response =
                                ConfigurationStore.JSON.readTree(
                                        "{\"chat\":{\"id\":\"official-chat\",\"sessionId\":\"official-session\",\"runtimeSessionId\":\"sess_runtime\"}}");
                    else if (path.endsWith("/turns")) {
                        turns.incrementAndGet();
                        var message =
                                ConfigurationStore.JSON
                                        .readTree(exchange.getRequestBody())
                                        .path("message")
                                        .asText();
                        if (message.equals("lose acknowledgement")) {
                            exchange.close();
                            return;
                        }
                        response =
                                ConfigurationStore.JSON.readTree(
                                        "{\"sessionId\":\"official-session\",\"status\":\"running\"}");
                        status = 202;
                    } else if (path.startsWith("/api/sessions/") && path.endsWith("/events")) {
                        if (exchange.getRequestMethod().equals("POST")) {
                            decisions.incrementAndGet();
                            exchange.close(); // decision may have been received
                            return;
                        }
                        response = prompts;
                    }
                    else if (path.endsWith("/events"))
                        response =
                                ConfigurationStore.JSON.readTree(
                                        "{\"events\":[{\"seq\":1,\"eventType\":\"session.run_started\",\"frameworkMeta\":{\"run_id\":\"actual-run\"}}]}");
                    else {
                        status = 404;
                        response = ConfigurationStore.JSON.createObjectNode();
                    }
                    var encoded = ConfigurationStore.JSON.writeValueAsBytes(response);
                    exchange.sendResponseHeaders(status, encoded.length);
                    exchange.getResponseBody().write(encoded);
                    exchange.close();
                });
        upstream.start();
        var store = new ConfigurationStore(db);
        var links =
                new ExecutionLinks(
                        db,
                        store,
                        CompilerFixture.create(resources, directory),
                        new OfficialServiceClient(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.getAddress().getPort()),
                                        "controlled-token",
                                        scopes)
                                .runtime(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.getAddress().getPort()),
                                        "controlled-internal-token-at-least-32-characters"));
        try (var server = new PlatformServer(0, store, principals, links)) {
            server.start();
            var definition = ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
            ((com.fasterxml.jackson.databind.node.ObjectNode) definition.path("members").get(0))
                    .set(
                            "model",
                            ConfigurationStore.JSON.valueToTree(
                                    Map.of("id", "controlled", "revision", "1")));
            ((com.fasterxml.jackson.databind.node.ObjectNode) definition.path("members").get(0))
                    .put("systemPrompt", "Original instructions");
            var agent = store.save(principal, null, null, "agent", definition);
            var prepared = links.prepareConfiguration(principal, agent);
            assertEquals("agentscope-service-java-2.0.5", prepared.path("engine").asText());
            assertEquals("registered", prepared.path("loadStatus").asText());
            assertEquals("1", prepared.path("officialDefinitionVersion").asText());
            assertEquals(0, turns.get());
            try (var c = db.getConnection();
                    var st = c.createStatement();
                    var rows = st.executeQuery("SELECT COUNT(*) FROM studio_agent_session_view")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
            String body =
                    ConfigurationStore.JSON.writeValueAsString(
                            Map.of(
                                    "agentId",
                                    agent.path("id").asText(),
                                    "configurationRevision",
                                    "1"));
            var created =
                    ConfigurationApiTest.send(
                            server, "POST", "/v2/sessions", "test-a", body, "session");
            assertEquals(201, created.statusCode(), created.body());
            assertEquals(
                    1,
                    assembled.size(),
                    "Fixed official definition must be reused after preparation");
            var session = ConfigurationStore.JSON.readTree(created.body());
            assertEquals(prepared.path("engine"), session.path("engine"));
            String path = "/v2/sessions/" + session.path("id").asText();
            int before = calls.get();
            assertEquals(
                    created.body(),
                    ConfigurationApiTest.send(
                                    server, "POST", "/v2/sessions", "test-a", body, "session")
                            .body());
            assertEquals(before, calls.get());
            assertEquals(
                    404,
                    ConfigurationApiTest.send(server, "GET", path + "/events", "test-b", null, null)
                            .statusCode());
            assertEquals(
                    404,
                    ConfigurationApiTest.send(server, "GET", path + "/events", "test-c", null, null)
                            .statusCode());
            assertEquals(before, calls.get());
            assertEquals(
                    202,
                    ConfigurationApiTest.send(
                                    server,
                                    "POST",
                                    path + "/messages",
                                    "test-a",
                                    "{\"text\":\"hello\"}",
                                    "turn")
                            .statusCode());
            assertEquals(
                    202,
                    ConfigurationApiTest.send(
                                    server,
                                    "POST",
                                    path + "/messages",
                                    "test-a",
                                    "{\"text\":\"hello\"}",
                                    "turn")
                            .statusCode());
            assertEquals(1, turns.get());
            assertEquals(
                    409,
                    ConfigurationApiTest.send(
                                    server,
                                    "POST",
                                    path + "/messages",
                                    "test-a",
                                    "{\"text\":\"different\"}",
                                    "turn")
                            .statusCode());
            assertEquals(
                    409,
                    ConfigurationApiTest.send(
                                    server,
                                    "POST",
                                    path + "/messages",
                                    "test-a",
                                    "{\"text\":\"lose acknowledgement\"}",
                                    "unknown")
                            .statusCode());
            int dispatched = turns.get();
            assertEquals(
                    409,
                    ConfigurationApiTest.send(
                                    server,
                                    "POST",
                                    path + "/messages",
                                    "test-a",
                                    "{\"text\":\"lose acknowledgement\"}",
                                    "unknown")
                            .statusCode());
            assertEquals(dispatched, turns.get());
            var events =
                    ConfigurationApiTest.send(
                            server, "GET", path + "/events?after=0", "test-a", null, null);
            assertEquals(200, events.statusCode());
            assertTrue(
                    ConfigurationStore.JSON.readTree(events.body()).get(0).path("seq").isTextual());
            var client = java.net.http.HttpClient.newHttpClient();
            var streamRequest =
                    java.net.http.HttpRequest.newBuilder(
                                    URI.create(
                                            "http://127.0.0.1:"
                                                    + server.port()
                                                    + path
                                                    + "/events/stream?after=3"))
                            .header("Authorization", "Bearer test-a")
                            .header("Last-Event-ID", "7")
                            .GET()
                            .build();
            var streamed =
                    client.send(streamRequest, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, streamed.statusCode());
            assertTrue(streamQuery.get().startsWith("after=7&"));
            assertTrue(streamed.body().contains("id: 8"));
            var invalidCursor =
                    java.net.http.HttpRequest.newBuilder(streamRequest.uri())
                            .header("Authorization", "Bearer test-a")
                            .header("Last-Event-ID", "invalid")
                            .GET()
                            .build();
            assertEquals(
                    400,
                    client.send(invalidCursor, java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals("Original instructions", assembled.get(0).path("system").asText());
            assertEquals(
                    DefinitionCompiler.PLATFORM_TOOLS.size(),
                    assembled.get(0).at("/tools/0/configs").size());
            var modelPin =
                    directory.resolve(
                            assembled.get(0).path("model").asText().substring(7) + ".json");
            assertEquals(
                    0,
                    ConfigurationStore.JSON
                            .readTree(modelPin.toFile())
                            .at("/parameters/temperature")
                            .asInt(-1));
            prompts.addObject().put("type","session.run_started").put("seq",1)
                    .putObject("payload").put("run_id",runId);
            prompts.addObject().put("type","session.requires_action").put("seq",2)
                    .putObject("payload").put("sessionId","sess_runtime").put("kind","tool_confirmation")
                    .put("schemaVersion",1).put("approvalId",approval).put("toolName","agent_spawn")
                    .put("toolUseId","call_a").put("expiresAt",System.currentTimeMillis()+30000);
            String studioSession = session.path("id").asText();
            var choice = ConfigurationStore.JSON.createObjectNode().put("decision","approve");
            for (var other : List.of(principals.get("test-b"), principals.get("test-c"),
                    new WorkspacePrincipal("tenant-b","space-a","user-a"))) {
                assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                        () -> links.decide(other,studioSession,runId,approval,choice)).status);
            }
            assertEquals(0,decisions.get());
            for (int i=0; i<2; i++) {
                assertEquals("TOOL_DECISION_RESULT_UNKNOWN",
                        assertThrows(ConfigurationStore.Failure.class,
                                () -> links.decide(principal,studioSession,runId,approval,choice)).getMessage());
            }
            assertEquals(1, decisions.get(), "A lost ACK must not cause a second POST");
        } finally {
            upstream.stop(0);
        }
    }
}
