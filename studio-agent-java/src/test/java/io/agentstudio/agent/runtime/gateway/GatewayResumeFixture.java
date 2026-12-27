package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.agent.model.PinBrokerFixture;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Real gateway + engines, loopback model fixture and a pinned read-only Skill.
 * Default storage is isolated H2. Explicit MySQL + Redis opt-in requires pre-created
 * studio_runtime_test tables and leaves the synthetic sessions for inspection.
 */
abstract class GatewayResumeFixture {
    static final String HOST = "127.0.0.1";
    static final String OWNER = "tenant/space/alice";
    static final String TOOL = "load_skill_through_path";
    static final String GUIDE = "controlled guide revision 7";
    static final Set<String> TERMINALS =
            Set.of("session.run_finished", "session.run_failed", "session.run_cancelled");

    @RegisterExtension final PinBrokerFixture broker = new PinBrokerFixture();
    private final JdbcDataSource db = new JdbcDataSource();
    final byte[] key = new byte[32];
    final String mysqlFile = System.getenv("STUDIO_TEST_GATEWAY_MYSQL_FILE");
    final String redisFile = System.getenv("STUDIO_TEST_GATEWAY_REDIS_FILE");
    final String modelKey = UUID.randomUUID().toString();
    final List<JsonNode> requests = new CopyOnWriteArrayList<>();

    String pin(String origin, String model) throws Exception {
        var config = JSON.createObjectNode().put("modelName", model).put("baseUrl", origin + "/v1")
                .put("credentialRef", "FIXTURE");
        return broker.register(JSON.writeValueAsBytes(config));
    }

    static void requireNativeWorker(RuntimeKind kind) {
        org.junit.jupiter.api.Assumptions.assumeTrue(kind != RuntimeKind.PI || System.getenv("STUDIO_TEST_PI_SDK_DIR") != null,
                "Pi team tests require the pinned native SDK");
    }

    RuntimeAgentSpec team(String origin) throws Exception {
        return team(origin, false);
    }

    RuntimeAgentSpec team(String origin, boolean planning) throws Exception {
        var roles = JSON.createObjectNode().put("version", 1).put("mode", "react")
                .put("collaboration", "supervisor").put("decisionType", "llm")
                .put("decisionModel", pin(origin, "decision")).put("orchestrationModel", pin(origin, "orchestration"))
                .put("entryMemberKey", "lead").put("timeoutMs", 90000).put("steps", 4);
        if (planning) {
            roles.put("mode", "plan");
            roles.remove(List.of("decisionModel", "orchestrationModel", "decisionType"));
        }
        var lead = JSON.createObjectNode().put("name", "Lead").put("model", pin(origin, "lead-model"))
                .put("system", "Lead instructions").put("maxIters", 4);
        lead.putArray("skills");
        lead.putArray("mcpServers");
        lead.putArray("tools");
        lead.putObject("definitionFiles");
        var worker = lead.deepCopy().put("name", "Worker").put("role", "verify documents").put("system", "Worker instructions")
                .put("model", pin(origin, "worker-model"));
        worker.withArray("skills").addObject().put("type", "workspace").put("id", "g").put("name", "guide")
                .put("version", "7");
        worker.putObject("definitionFiles").put("skills/guide/SKILL.md", GUIDE);
        var group = worker.withArray("tools").addObject().put("type", "agent_toolset");
        group.putObject("defaultConfig").put("enabled", false).putObject("permissionPolicy").put("type", "deny");
        group.putArray("configs").addObject().put("name", TOOL).put("enabled", true)
                .putObject("permissionPolicy").put("type", "always_allow");
        var team = JSON.createObjectNode().put("schemaVersion", "studio-fixed-team/1")
                .put("entryMemberKey", "lead").put("timeoutMs", 90000);
        var members = team.putArray("members");
        var first = members.addObject().put("key", "lead");
        first.putArray("allowTargets").add("worker");
        first.set("definition", lead.deepCopy());
        var second = members.addObject().put("key", "worker");
        second.putArray("allowTargets");
        second.set("definition", worker);
        lead.putObject("definitionFiles").put("studio/fixed-team.json", team.toString())
                .put(TeamBinding.FILE, roles.toString());
        return MultiRuntimeHttpServer.pinnedSpec("tenant", "space", "agent", "notes", "Notes",
                lead, new java.util.LinkedHashMap<>());
    }

    void teamModel(HttpExchange exchange) throws IOException {
        teamModel(exchange, null);
    }

    void teamModel(HttpExchange exchange, String attachment) throws IOException {
        try (exchange) {
            var input = JSON.readTree(exchange.getRequestBody());
            requests.add(input);
            int i = requests.size();
            var body = JSON.createObjectNode();
            var choice = body.putArray("choices").addObject();
            var reply = choice.putObject("message").put("role", "assistant");
            if (i == 1 || i == 2) {
                String tools = input.path("tools").toString();
                String name = i == 2 ? TOOL : tools.contains("agent_spawn") ? "agent_spawn"
                        : tools.contains("subagent") ? "subagent" : "member_0";
                var args = JSON.createObjectNode();
                if (i == 2) {
                    args.put("skill_name", "guide");
                    if (attachment != null) args.put("path", attachment);
                }
                else if (name.equals("member_0")) args.put("request", "lookup");
                else args.put("agent_id", "worker").put("task", "lookup");
                choice.put("finish_reason", "tool_calls");
                reply.putArray("tool_calls").addObject().put("id", i == 1 ? "delegate" : "approved")
                        .put("type", "function").putObject("function").put("name", name)
                        .put("arguments", args.toString());
            } else {
                choice.put("finish_reason", "stop");
                reply.put("content", switch (i) {
                    case 3 -> "worker-result";
                    case 4 -> "public-final";
                    case 5 -> "second-final";
                    default -> "unexpected";
                });
            }
            var bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    static JsonNode submitVersion(HttpClient client, HttpRequest.Builder post, JsonNode turn, int status)
            throws Exception {
        var request = post.copy().POST(HttpRequest.BodyPublishers.ofString(turn.toString())).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode());
        assertFalse(response.body().contains("application_version_id"));
        return JSON.readTree(response.body());
    }

    static JsonNode hook(HttpClient client, URI uri, String control, String owner,
            String payload, int status) throws Exception {
        var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5));
        if (control != null) req.header("Authorization", "Bearer " + control);
        if (owner != null) req.header("X-Studio-Owner", owner);
        if (payload != null) req.header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(payload));
        var response = client.send(req.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(status, response.statusCode());
        return JSON.readTree(response.body());
    }

    static void assertHttpHistory(RuntimeRegistry registry, RuntimeChatSession chat) throws Exception {
        String token = UUID.randomUUID().toString();
        String internalToken = UUID.randomUUID().toString();
        var access = RuntimeAccess.load(HOST, Map.of("STUDIO_AGENT_RUNTIME_TOKEN", token,
                "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", internalToken));
        try (var server = new MultiRuntimeHttpServer(HOST, 0, registry, access)) {
            server.start();
            String base = "http://" + HOST + ":" + server.port() + "/internal/isolated/api/v1/sessions/"
                    + chat.sessionId() + "/";
            String query = "?tenant=tenant&namespace=space&limit=2";
            var client = java.net.http.HttpClient.newHttpClient();
            var request = java.net.http.HttpRequest.newBuilder().header("Authorization", "Bearer " + token)
                    .header("X-Studio-Owner", OWNER).timeout(java.time.Duration.ofSeconds(10));
            var handler = java.net.http.HttpResponse.BodyHandlers.ofString();
            var cursor = java.net.URI.create(base + "cursor?tenant=tenant&namespace=space");
            var latest = client.send(request.uri(cursor).build(), handler);
            assertEquals(200, latest.statusCode());
            var head = JSON.readTree(latest.body());
            assertEquals(chat.sessionId(), head.path("sessionId").asText());
            assertEquals(registry.eventStore().list(chat.sessionId(), 0, 100).size(),
                    head.get("lastSequence").asLong());
            assertEquals(404, client.send(request.copy().setHeader("X-Studio-Owner",
                    "tenant/space/bob").build(), handler).statusCode());
            String messages = base + "messages" + query;
            var page = client.send(request.uri(java.net.URI.create(messages)).build(), handler);
            assertEquals(200, page.statusCode());
            assertEquals("no-store", page.headers().firstValue("Cache-Control").orElseThrow());
            var body = JSON.readTree(page.body());
            assertEquals(2, body.path("messages").size());
            assertEquals("answer-3", body.at("/messages/0/payload/text").asText());
            assertEquals("third", body.at("/messages/1/payload/text").asText());
            long before = body.get("nextBefore").longValue();
            assertEquals(body.at("/messages/1/seq").longValue(), before);
            page = client.send(request.uri(java.net.URI.create(messages + "&before=" + before)).build(), handler);
            assertEquals("second", JSON.readTree(page.body()).at("/messages/1/payload/text").asText());
            var events = client.send(request.uri(java.net.URI.create(base + "events" + query)).build(), handler);
            assertEquals(2, JSON.readTree(events.body()).path("events").size());
            assertEquals("2", events.headers().firstValue("X-Studio-Next-After").orElseThrow());
            String history = base.replace("/api/v1/", "/api/") + "events?after=0";
            var internal = java.net.http.HttpRequest.newBuilder().timeout(java.time.Duration.ofSeconds(10))
                    .header("X-Builder-Internal-Token", internalToken)
                    .header("X-Builder-Internal-User", "namespace:tenant:space")
                    .header("X-Studio-Owner", OWNER);
            var transcript = client.send(internal.uri(java.net.URI.create(history)).build(), handler);
            var previews = client.send(internal.uri(java.net.URI.create(history + "&reply_preview=true")).build(), handler);
            assertEquals(200, transcript.statusCode());
            assertEquals(200, previews.statusCode());
            var ordinary = JSON.readTree(transcript.body());
            var complete = JSON.readTree(previews.body());
            assertTrue(ordinary.isArray() && complete.isArray());
            assertEquals(head.get("lastSequence").asLong(), complete.size());
            assertTrue(complete.size() > ordinary.size());
            int index = 0;
            for (var event : complete) {
                if (!"agent.output.delta".equals(event.path("type").asText()))
                    assertEquals(ordinary.get(index++), event);
            }
            assertEquals(ordinary.size(), index);
            assertEquals(404, client.send(internal.copy().setHeader("X-Studio-Owner", "tenant/space/bob")
                    .build(), handler).statusCode());
            request.uri(java.net.URI.create(messages));
            for (String owner : List.of("tenant/space/bob", "tenant/other/alice", "other/space/alice"))
                assertEquals(404, client.send(request.setHeader("X-Studio-Owner", owner).build(), handler).statusCode());
        }
    }

    Connection openLocalDatabase() throws Exception {
        new SecureRandom().nextBytes(key);
        db.setURL("jdbc:h2:mem:resume_" + UUID.randomUUID() + ";MODE=MySQL");
        var connection = db.getConnection();
        try (var statement = connection.createStatement();
                var schema = getClass().getResourceAsStream("/db/runtime/schema.sql")) {
            var ddl = new String(schema.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin", "");
            for (String sql : ddl.split(";")) if (!sql.isBlank()) statement.execute(sql);
            return connection;
        } catch (Exception failure) {
            connection.close();
            throw failure;
        }
    }

    GatewayPersistence storage() {
        if (mysqlFile == null) return new GatewayPersistence(new RuntimeJournal(db, key, 1), null, null);
        var config = GatewayPersistence.config(mysqlFile,
                Set.of("jdbcUrl", "username", "password", "keyBase64", "workerId"));
        if (!config.path("jdbcUrl").asText().matches(
                "jdbc:mysql://[A-Za-z0-9.-]+:[0-9]{1,5}/studio_runtime_test[?]sslMode=(VERIFY_IDENTITY|REQUIRED)")) {
            throw new IllegalArgumentException("Gateway tests require studio_runtime_test");
        }
        return GatewayPersistence.open(Map.of(
                "STUDIO_ENV", System.getenv().getOrDefault("STUDIO_ENV", ""),
                "STUDIO_RUNTIME_STORAGE_FILE", mysqlFile, "STUDIO_RUNTIME_REDIS_FILE", redisFile));
    }

    RuntimeRegistry registry(RuntimeKind kind, String origin, RuntimeKind... additional) throws Exception {
        var env = Map.of("STUDIO_ENV", "test", "STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT", origin + "/v1",
                "STUDIO_MODEL_UPSTREAM_FIXTURE", modelKey);
        var node = new SessionNode(env, HOST);
        var approved = Set.of(origin + "/v1");
        var pins = new PinnedModelResolver(approved, broker.environment(env::get));
        var grants = new SessionPermissions(pins, new StudioMcpToolClient(origin), approved, node);
        String sdk = System.getenv("STUDIO_TEST_PI_SDK_DIR");
        var enabled = java.util.EnumSet.of(kind, additional);
        var engines = new java.util.ArrayList<io.agentstudio.agent.runtime.spi.AgentRuntimeEngine>();
        for (var runtime : enabled) {
            var pi = runtime == RuntimeKind.PI && sdk != null
                    ? PiNativeWorker.configured(Map.of("STUDIO_PI_NODE", System.getenv("STUDIO_TEST_PI_NODE"),
                            "STUDIO_PI_SDK_DIR", sdk)) : null;
            var local = new IsolatedRuntimeEngine(runtime, node, grants, pi, pi != null);
            if (pi != null) assertEquals(RuntimeKind.NATIVE_PI, local.engineId());
            engines.add(local);
        }
        return new RuntimeRegistry(kind, enabled, engines, storage());
    }

    static RuntimeChatSession resolve(RuntimeRegistry registry, RuntimeChatSession chat,
            RuntimeAgentSpec spec) throws Exception {
        rejectOtherOwners(registry, chat);
        var resumed = registry.resolve(chat.chatId(), OWNER, true);
        assertEquals(chat, resumed);
        assertEquals(spec, registry.sessionSpec(resumed));
        assertEquals(chat, registry.resolveRuntime(chat.runtimeSessionId(), OWNER));
        rejectOtherOwners(registry, chat);
        return resumed;
    }

    private static void rejectOtherOwners(RuntimeRegistry registry, RuntimeChatSession chat) throws Exception {
        for (String owner : List.of("tenant/space/bob", "tenant/other/alice", "other/space/alice")) {
            assertNull(registry.resolve(chat.chatId(), owner, true));
            assertNull(registry.resolveRuntime(chat.runtimeSessionId(), owner));
        }
    }

    static void turn(RuntimeRegistry registry, RuntimeChatSession chat,
            String input, String answer) throws Exception {
        var events = registry.eventStore();
        var receipt = registry.engine(chat.runtimeKind()).submitTurn(chat, registry.sessionSpec(chat), input, events);
        awaitTurn(registry, chat, receipt, answer);
    }

    static void awaitTurn(RuntimeRegistry registry, RuntimeChatSession chat,
            JsonNode receipt, String answer) throws Exception {
        var events = registry.eventStore();
        var run = receipt.path("runId").asText();
        var done = new CompletableFuture<RuntimeEvent>();
        try (var subscription = events.subscribe(chat.sessionId(), receipt.path("inputEventSeq").asLong(), event -> {
            if (run.equals(event.runId()) && TERMINALS.contains(event.type())) done.complete(event);
        })) {
            var terminal = done.get(90, TimeUnit.SECONDS);
            assertEquals("session.run_finished", terminal.type());
            assertEquals(answer, terminal.payload().path("output").asText());
        }
    }

    static void assertHistory(JsonNode messages, List<String> inputs) throws Exception {
        var history = new java.util.ArrayList<JsonNode>();
        messages.forEach(message -> {
            if (!"system".equals(message.path("role").asText())) history.add(message);
        });
        assertEquals(inputs.size() * 2 + 1, history.size());
        assertEquals("first", history.get(0).path("content").asText());
        JsonNode call = history.get(1).at("/tool_calls/0");
        assertEquals(TOOL, call.at("/function/name").asText());
        assertEquals("guide", JSON.readTree(call.at("/function/arguments").asText()).path("skill_name").asText());
        assertEquals("read-1", call.path("id").asText());
        assertEquals("read-1", history.get(2).path("tool_call_id").asText());
        assertTrue(history.get(2).path("content").asText().contains(GUIDE));
        for (int i = 1; i < inputs.size(); i++) {
            assertEquals("answer-" + i, history.get(2 * i + 1).path("content").asText());
            assertEquals(inputs.get(i), history.get(2 * i + 2).path("content").asText());
        }
    }

    void model(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())
                    || !("Bearer " + modelKey).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            var input = JSON.readTree(exchange.getRequestBody());
            requests.add(input.path("messages"));
            var body = JSON.createObjectNode();
            var choice = body.putArray("choices").addObject();
            var reply = choice.putObject("message").put("role", "assistant");
            if (requests.size() == 1) {
                choice.put("finish_reason", "tool_calls");
                reply.putArray("tool_calls").addObject().put("id", "read-1").put("type", "function")
                        .putObject("function").put("name", TOOL).put("arguments", "{\"skill_name\":\"guide\"}");
            } else {
                choice.put("finish_reason", "stop");
                reply.put("content", "answer-" + (requests.size() - 1));
            }
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
