package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Loopback execution gateway for builder registration, chat, turn and cleanup tests. */
final class BuilderGatewayStub implements AutoCloseable {
    private static final String RUNTIME = "agentscope";
    private static final String ENGINE = "agentscope-service-java-2.0.5";
    private static final String PREFIX = "/internal/isolated";
    private static final String EVENTS_TOKEN = UUID.randomUUID().toString();
    static final String ANSWER = "{\"reply\":\"订单助手\",\"changes\":{\"name\":\"订单\"}}";
    private static final String CARD_ANSWER = """
                {"version":"1.0","createSurface":{"surfaceId":"s","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}}
                {"version":"1.0","updateComponents":{"surfaceId":"s","components":[{"id":"root","component":"Text","text":{"@path":"/title"}}]}}
                {"version":"1.0","updateDataModel":{"surfaceId":"s","path":"/","value":{"title":"示例"}}}
                """;

    enum Fault {
        CATALOG_UNAVAILABLE("BUILDER_RUNTIME_UNAVAILABLE"),
        CHAT_GATEWAY("BUILDER_RUNTIME_UNAVAILABLE"),
        HISTORY_GATEWAY("BUILDER_RUNTIME_UNAVAILABLE"),
        HISTORY_MISSING("BUILDER_RUNTIME_UNAVAILABLE"),
        CHAT_ADMISSION("BUILDER_SESSION_SANDBOX_UNAVAILABLE"),
        RUNNER("BUILDER_SESSION_SANDBOX_UNAVAILABLE"),
        STALE("OFFICIAL_SCOPE_MISMATCH"),
        LOST_RECEIPT("BUILDER_DELIVERY_RESULT_UNKNOWN"),
        RUN("BUILDER_DELIVERY_RESULT_UNKNOWN"),
        USER_RUN("BUILDER_DELIVERY_RESULT_UNKNOWN"),
        EXTRA_INPUT("BUILDER_DELIVERY_RESULT_UNKNOWN"),
        TOOL("BUILDER_UNEXPECTED_TOOL_ACTIVITY"),
        EXECUTION("BUILDER_SANDBOX_EXECUTION_FAILED"),
        READ_FAILED("BUILDER_DELIVERY_RESULT_UNKNOWN"),
        CLOSE_BODY("BUILDER_SANDBOX_CLEANUP_UNCONFIRMED"),
        CLOSE_HTTP("BUILDER_SANDBOX_CLEANUP_UNCONFIRMED");

        final String code;

        Fault(String code) {
            this.code = code;
        }
    }

    private final SessionMode mode;
    private final BuiltinAgent builder;
    final String session;
    private final String chat = "chat_" + UUID.randomUUID().toString().replace("-", "");
    String run = UUID.randomUUID().toString();
    private int cursor;
    private final String eventsPath;
    private final Fault fault;
    private final String owner;
    private final String namespace;
    final HttpServer server;
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(4);
    final AtomicReference<Throwable> violation = new AtomicReference<>();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger chats = new AtomicInteger();
    final AtomicInteger homeIterations = new AtomicInteger();
    final List<BuiltinAgent> registrations = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile String epoch;
    final ObjectNode files = JSON.createObjectNode();
    volatile ObjectNode definition;
    volatile boolean waitForPreview;
    final CountDownLatch released = new CountDownLatch(1);
    final OfficialServiceClient client;
    final AtomicInteger previews = new AtomicInteger();
    final AtomicInteger turns = new AtomicInteger();
    final AtomicInteger interrupts = new AtomicInteger();
    final AtomicInteger deletes = new AtomicInteger();
    final AtomicInteger polls = new AtomicInteger();
    final URI base;
    final ExecutionLinks links;
    volatile JsonNode submitted;
    volatile String message;
    volatile String agentId;

    BuilderGatewayStub(BuilderRuntimeTest.Fixture fixture, Fault fault) throws Exception {
        this(fixture, fault, SessionMode.REQUIRED);
    }

    BuilderGatewayStub(BuilderRuntimeTest.Fixture fixture, Fault fault, SessionMode mode) throws Exception {
        this(fixture, fault, mode, BuiltinAgent.AGENT);
    }

    BuilderGatewayStub(BuilderRuntimeTest.Fixture fixture, Fault fault, SessionMode mode, BuiltinAgent builder)
            throws Exception {
        this.builder = builder;
        this.fault = fault;
        this.mode = mode;
        session = (mode == SessionMode.EXECUTION ? "exec_" : "sbx_") + UUID.randomUUID().toString().replace("-", "");
        eventsPath = "/api/sessions/" + session + "/events";
        var principal = fixture.actor().principal();
        owner = String.join("/", principal.tenantId(), principal.workspaceId(), principal.userId());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode.setting));
        client = new OfficialServiceClient(base, "fixture", JSON.createArrayNode(), 8, origins)
                .dynamicScopes("default").runtime(base, EVENTS_TOKEN);
        namespace = client.scope(principal).path("officialNamespace").asText();
        links = new ExecutionLinks(fixture.source(), new ConfigurationStore(fixture.source()),
                new DefinitionCompiler(JSON.createObjectNode(), fixture.resources()), client);
        server.createContext("/", exchange -> {
            try (exchange) {
                handle(exchange);
            } catch (Throwable unexpected) {
                violation.compareAndSet(null, unexpected);
            }
        });
        server.setExecutor(workers);
        server.start();
    }

    void prepareFailure(SkillTurnSocketFixture socket) {
        if (fault == Fault.STALE || fault.code.endsWith("_UNAVAILABLE")) client.eventPort(socket.port());
        else builderTurn(socket, false);
    }

    void builderTurn(SkillTurnSocketFixture socket, boolean deltas) {
        client.eventPort(socket.port());
        workers.submit(() -> {
            try (var connection = socket.accept(owner, EVENTS_TOKEN, true)) {
                var command = connection.command();
                assertEquals("submit", command.path("op").textValue());
                assertEquals(chat, command.path("chatId").textValue());
                turns.incrementAndGet();
                submitted = command.get("turn");
                message = command.at("/turn/message").textValue();
                if (fault == Fault.LOST_RECEIPT) return;
                connection.emit(JSON.createObjectNode().put("accepted", true).put("chatId", chat)
                        .put("runtime", RUNTIME).put("engine", ENGINE).put("isolation", mode.isolation)
                        .put("sessionId", session).put("runtimeSessionId", session)
                        .put("runId", fault == Fault.RUN ? UUID.randomUUID().toString() : run)
                        .put("inputEventSeq", Integer.toString(cursor + 1)));
                if (fault == Fault.READ_FAILED) {
                    // The gateway acknowledged this submission, then stopped accepting subscriptions.
                    socket.close();
                    return;
                }
                var frames = JSON.createArrayNode();
                var input = event(frames, "user.message").put("text", message).put("turn_id", run);
                if (fault == Fault.USER_RUN) input.put("run_id", UUID.randomUUID().toString());
                if (fault == Fault.EXTRA_INPUT) event(frames, "user.message").put("text", "other input");
                event(frames, "session.run_started").put("turn_id", run);
                event(frames, "span.model_request_start").put("request_id", "not-for-client");
                if (deltas) {
                    for (String part : List.of("{\"reply\":\"订单", "助手\",\"changes\":{\"name\":\"订单\"}}")) {
                        event(frames, "agent.output.delta").put("reply_id", "reply").put("delta", part);
                        ((ObjectNode) frames.get(frames.size() - 1)).put("reply_id", "reply");
                    }
                }
                event(frames, "span.model_request_end").put("request_id", "not-for-client");
                if (builder == BuiltinAgent.CARD) {
                    for (String type : List.of("tool.call", "tool.result"))
                        event(frames, type).put("toolName", "load_skill_through_path").put("toolCallId", "read1");
                }
                if (fault == Fault.TOOL) event(frames, "tool.call").put("toolName", "not-for-client");
                if (fault == Fault.EXECUTION) {
                    event(frames, "session.error").putObject("error").put("code", "SANDBOX_EXECUTION_FAILED");
                    event(frames, "session.run_failed").put("status", "failed").put("code", "SANDBOX_EXECUTION_FAILED");
                } else {
                    String reply = builder == BuiltinAgent.CARD ? CARD_ANSWER : ANSWER;
                    event(frames, "agent.message").put("reply_id", "reply").put("text", reply);
                    event(frames, "session.status_idle");
                    event(frames, "session.run_finished").put("status", "succeeded").put("output", reply);
                }
                for (var frame : frames) {
                    if (waitForPreview && "span.model_request_end".equals(frame.path("type").textValue()))
                        assertTrue(released.await(5, TimeUnit.SECONDS));
                    connection.emit(((ObjectNode) frame).put("createdAt", java.time.Instant.now().toString()));
                    // A mismatched first event terminates the stream immediately. Do not write
                    // an unrelated success response into a socket the reader has just closed.
                    if (fault == Fault.USER_RUN || fault == Fault.RUN) break;
                }
            } catch (Throwable unexpected) {
                violation.compareAndSet(null, unexpected);
            }
        });
    }

    private void handle(HttpExchange x) throws Exception {
        requests.incrementAndGet();
        var path = x.getRequestURI().getPath();
        var headers = x.getRequestHeaders();
        if (path.equals(PREFIX + "/api/v1/runtimes") || path.equals("/api/v1/runtimes")) {
            var directory = JSON.createObjectNode().put("sessionIsolation", mode.setting);
            if (epoch != null) directory.put("registrationEpoch", epoch);
            directory.putArray("runtimes").addObject().put("id", RUNTIME).put("engineId", ENGINE)
                    .put("runner", "harness").put("enabled", true)
                    .put("available", fault != Fault.CATALOG_UNAVAILABLE)
                    .putArray("capabilities").add(mode.isolation + "-isolation");
            send(x, 200, directory);
            return;
        }
        assertTrue(path.startsWith(PREFIX + "/api/"), "Ordinary execution path is forbidden");
        path = path.substring(PREFIX.length());
        if (!path.startsWith("/api/v1/namespaces/"))
            assertEquals(List.of(owner), headers.get("X-Studio-Owner"));
        if (path.startsWith("/api/sessions/")) {
            assertNull(headers.getFirst("Authorization"));
            assertEquals(EVENTS_TOKEN, headers.getFirst("X-Builder-Internal-Token"));
            assertEquals("namespace:default:" + namespace, headers.getFirst("X-Builder-Internal-User"));
            events(x, path);
            return;
        }
        assertEquals("Bearer fixture", headers.getFirst("Authorization"));
        assertNull(headers.getFirst("X-Builder-Internal-Token"));
        if (path.equals("/api/v1/namespaces/" + namespace)) {
            send(x, 200, JSON.createObjectNode());
            return;
        }
        assertEquals("tenant=default&namespace=" + namespace, x.getRequestURI().getRawQuery());
        if (path.startsWith("/api/workspaces") || path.equals("/api/v1/agents") || path.equals("/api/v1/chats"))
            assertEquals(RUNTIME, headers.getFirst("X-Studio-Agent-Runtime"));
        var out = JSON.createObjectNode();
        String route = x.getRequestMethod() + " " + path;
        assertFalse(path.startsWith("/api/workspaces"), "Builder files must travel in its registration");
        if (route.startsWith("GET /api/v1/agents/")) {
            send(x, 404, out);
            return;
        } else if (route.equals("POST /api/v1/agents")) {
            var data = (ObjectNode) JSON.readTree(x.getRequestBody());
            agentId = data.path("id").textValue();
            assertTrue(data.path("agentKey").asText().matches("studio-builder-[a-f0-9]{64}"));
            var def = (ObjectNode) data.remove("definition");
            definition = def;
            assertFalse(def.has("workspaceId") || def.has("workspaceBinding"));
            files.setAll((ObjectNode) def.path("definitionFiles"));
            assertEquals(def.path("system"), files.path("AGENTS.md"));
            assertTrue(def.path("model").asText().matches("studio:[a-f0-9]{64}"));
            var actual = epoch == null ? builder : java.util.Arrays.stream(BuiltinAgent.values())
                    .filter(id -> id.displayName().equals(def.path("name").asText())).findFirst().orElseThrow();
            assertEquals(actual.pins(), def.path("skills"));
            assertEquals(actual.files().put("AGENTS.md", def.path("system").asText()), def.path("definitionFiles"));
            registrations.add(actual);
            if (actual == BuiltinAgent.AGENT) homeIterations.set(def.path("maxIters").asInt());
            assertTrue(def.path("mcpServers").isEmpty());
            assertFalse(def.at("/tools/0/defaultConfig/enabled").asBoolean(true));
            out.set("agent", data.put("runtime", RUNTIME).put("engine", ENGINE).put("status", "active"));
            out.set("definition", def.put("version", 1));
        } else if (route.equals("POST /api/v1/chats")) {
            chats.incrementAndGet();
            var data = (ObjectNode) JSON.readTree(x.getRequestBody());
            assertEquals(agentId, data.path("agentId").textValue());
            assertTrue(data.path("title").asText().startsWith(builder.displayName() + " "));
            if (fault == Fault.CHAT_GATEWAY) {
                send(x, 502, out.put("error", "RUNTIME_UNAVAILABLE"));
                return;
            }
            if (fault == Fault.CHAT_ADMISSION) {
                send(x, 503, out.put("error", "SANDBOX_UNAVAILABLE"));
                return;
            }
            out.set("chat", data.put("id", chat).put("runtime", RUNTIME).put("engine", ENGINE)
                    .put("runner", fault == Fault.RUNNER ? "pi" : "harness").put("isolation", mode.isolation)
                    .put("sessionId", session).put("runtimeSessionId", session));
        } else if (route.equals("DELETE /api/v1/sessions/" + session)) {
            deletes.incrementAndGet();
            if (fault == Fault.READ_FAILED && deletes.get() == 1) {
                assertEquals(1, interrupts.get());
                send(x, 503, out.put("error", "SANDBOX_SESSION_BUSY"));
                return;
            }
            if (fault == Fault.CLOSE_HTTP) {
                send(x, 503, out.put("error", "SANDBOX_CLEANUP_UNCONFIRMED"));
                return;
            }
            out.put("status", fault == Fault.CLOSE_BODY ? "unknown" : "closed");
        } else fail(route);
        send(x, 200, out);
    }

    private void events(HttpExchange x, String path) throws Exception {
        if (path.equals(eventsPath + "/stream")) previews.incrementAndGet();
        assertEquals(eventsPath, path);
        if ("POST".equals(x.getRequestMethod())) {
            var request = JSON.readTree(x.getRequestBody());
            assertEquals("user.interrupt", request.at("/events/0/type").textValue());
            var requested = request.at("/events/0/payload/run_id").textValue();
            boolean active = fault == Fault.READ_FAILED;
            if (active) assertEquals(run, requested);
            interrupts.incrementAndGet();
            send(x, 200, JSON.createObjectNode().put("accepted", active).put("active", active).put("runId", requested));
            return;
        }
        assertEquals("after=0", x.getRequestURI().getRawQuery());
        if (message == null && (fault == Fault.HISTORY_GATEWAY || fault == Fault.HISTORY_MISSING)) {
            send(x, fault == Fault.HISTORY_GATEWAY ? 502 : 404, JSON.createObjectNode());
            return;
        }
        if (message != null) polls.incrementAndGet();
        assertNull(message, "Only the empty-session check may read history");
        var events = JSON.createArrayNode();
        if (fault == Fault.STALE) event(events, "user.message").put("text", "old turn");
        send(x, 200, events);
    }

    // Runtime event arrays omit the session ID. The scoped request path supplies it.
    private ObjectNode event(ArrayNode events, String type) {
        int seq = ++cursor;
        return events.addObject().put("id", UUID.randomUUID().toString()).put("seq", seq)
                .put("runId", run).put("run_id", run).put("type", type).putObject("payload")
                .put("run_id", run).put("runtime", RUNTIME).put("engine", ENGINE).put("isolation", mode.isolation);
    }

    private void send(HttpExchange x, int status, JsonNode body) throws IOException {
        var bytes = JSON.writeValueAsBytes(body);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
        if (violation.get() != null) throw new AssertionError("Unexpected gateway request", violation.get());
    }
}
