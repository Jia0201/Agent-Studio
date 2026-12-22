package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Synthetic loopback HTTP contract. Never starts the actual runtime or a session container. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BuilderIsolatedRuntimeTest {
    private static final String RUNTIME = "agentscope";
    private static final String ENGINE = "agentscope-service-java-2.0.5";
    private static final String PREFIX = "/internal/isolated";
    private static final String EVENTS_TOKEN = UUID.randomUUID().toString();
    private static final String ANSWER = "{\"reply\":\"订单助手\",\"changes\":{\"name\":\"订单\"}}";
    private BuilderRuntimeTest.Fixture fixture;

    @BeforeAll
    void setup() throws Exception {
        fixture = BuilderRuntimeTest.fixture();
    }

    @Test
    void isolatedProgressAndCleanupPersistBeforeReplay() throws Exception {
        try (var stub = new Stub(null)) {
            var apps = new AgentApplicationsApi(new ConfigurationStore(fixture.source()), fixture.resources(), stub.links);
            var api = new AgentBuilderApi(apps, fixture.deployment());
            BuilderRuntimeTest.verifyProgress(stub.server, stub.base, api, fixture, true);
            assertEquals(1, stub.previews.get());
            assertEquals(1, stub.turns.get());
            assertEquals(1, stub.deletes.get());
        }
    }

    enum Fault {
        CATALOG_UNAVAILABLE("BUILDER_RUNTIME_UNAVAILABLE"),
        CHAT_GATEWAY("BUILDER_RUNTIME_UNAVAILABLE"),
        HISTORY_GATEWAY("BUILDER_RUNTIME_UNAVAILABLE"),
        HISTORY_MISSING("BUILDER_RUNTIME_UNAVAILABLE"),
        CHAT_ADMISSION("BUILDER_SESSION_SANDBOX_UNAVAILABLE"),
        RUNNER("BUILDER_SESSION_SANDBOX_UNAVAILABLE"),
        STALE("OFFICIAL_SCOPE_MISMATCH"),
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

    @ParameterizedTest
    @EnumSource(Fault.class)
    void failClosedWithoutRedispatch(Fault fault) throws Exception {
        try (var stub = new Stub(fault)) {
            var records = new ArrayList<String>();
            var runtime = stub.links.builderRuntime(fixture.resources());
            var progress = new BuilderRunRecords(event -> records.add(event.path("step").textValue()));
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> runtime.generate(
                    fixture.actor(), fixture.deployment(), "system", "task", "key-" + fault, null, progress));
            assertEquals(fault.code, failure.getMessage());
            boolean admission = "BUILDER_SESSION_SANDBOX_UNAVAILABLE".equals(fault.code)
                    || "BUILDER_RUNTIME_UNAVAILABLE".equals(fault.code);
            assertEquals(admission || fault == Fault.STALE ? 0 : 1, stub.turns.get());
            if (fault == Fault.STALE) {
                assertEquals(0, stub.deletes.get());
                assertEquals(0, stub.interrupts.get());
            }
            assertFalse(records.contains("validated"));
            if (admission) {
                assertEquals(503, failure.status);
                assertEquals(0, stub.deletes.get());
                assertFalse(records.contains("runtime"));
            }
            if (fault == Fault.READ_FAILED) {
                assertEquals(1, stub.interrupts.get());
                assertEquals(2, stub.deletes.get());
                assertFalse(records.contains("reply"));
            }
            if (fault == Fault.CLOSE_BODY || fault == Fault.CLOSE_HTTP) {
                assertFalse(records.contains("sandbox_closed"));
                assertEquals(1, stub.deletes.get());
            }
            if (fault == Fault.EXECUTION || fault == Fault.TOOL) assertEquals(1, stub.deletes.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"CATALOG_UNAVAILABLE", "CHAT_GATEWAY", "CHAT_ADMISSION",
            "HISTORY_GATEWAY", "HISTORY_MISSING", "RUNNER", "READ_FAILED"})
    void executionModeDoesNotDiagnoseMissingSessionNodes(Fault fault) throws Exception {
        try (var stub = new Stub(fault, SessionMode.EXECUTION)) {
            var runtime = stub.links.builderRuntime(fixture.resources());
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> runtime.generate(
                    fixture.actor(), fixture.deployment(), "system", "task", "exec-" + fault, null,
                    new BuilderRunRecords(null)));
            boolean submitted = fault == Fault.READ_FAILED;
            assertEquals(submitted ? "BUILDER_DELIVERY_RESULT_UNKNOWN" : "BUILDER_RUNTIME_UNAVAILABLE",
                    failure.getMessage());
            assertEquals(submitted ? 409 : 503, failure.status);
            assertEquals(submitted ? 1 : 0, stub.turns.get());
            if (!submitted) assertEquals(0, stub.deletes.get());
        }
    }

    @Test
    void executionModeDispatchesAndClosesExactlyOnce() throws Exception {
        try (var stub = new Stub(null, SessionMode.EXECUTION)) {
            var runtime = stub.links.builderRuntime(fixture.resources());
            var result = runtime.generate(fixture.actor(), fixture.deployment(), "system", "task",
                    "exec-success", null, new BuilderRunRecords(null));
            assertEquals(ANSWER, result.text());
            assertEquals(stub.session, result.sessionId());
            assertEquals(1, stub.turns.get());
            assertEquals(1, stub.deletes.get());
        }
    }

    private final class Stub implements AutoCloseable {
        private final SessionMode mode;
        private final String session;
        private final String chat = "chat_" + UUID.randomUUID().toString().replace("-", "");
        private final String run = UUID.randomUUID().toString();
        private final String eventsPath;
        private final Fault fault;
        private final String owner;
        private final String namespace;
        private final HttpServer server;
        private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(4);
        private final AtomicReference<Throwable> violation = new AtomicReference<>();
        private final CountDownLatch dispatched = new CountDownLatch(1);
        private final AtomicInteger previews = new AtomicInteger();
        private final AtomicInteger turns = new AtomicInteger();
        private final AtomicInteger interrupts = new AtomicInteger();
        private final AtomicInteger deletes = new AtomicInteger();
        private final AtomicInteger polls = new AtomicInteger();
        private final URI base;
        private final ExecutionLinks links;
        private volatile String message;
        private volatile String agentId;

        Stub(Fault fault) throws Exception {
            this(fault, SessionMode.REQUIRED);
        }

        Stub(Fault fault, SessionMode mode) throws Exception {
            this.fault = fault;
            this.mode = mode;
            session = (mode == SessionMode.EXECUTION ? "exec_" : "sbx_") + UUID.randomUUID().toString().replace("-", "");
            eventsPath = "/api/sessions/" + session + "/events";
            var principal = fixture.actor().principal();
            owner = String.join("/", principal.tenantId(), principal.workspaceId(), principal.userId());
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode.setting));
            var official = new OfficialServiceClient(base, "control", JSON.createArrayNode(), 8, origins)
                    .dynamicScopes("default").runtime(base, EVENTS_TOKEN);
            namespace = official.scope(principal).path("officialNamespace").asText();
            links = new ExecutionLinks(fixture.source(), new ConfigurationStore(fixture.source()),
                    new DefinitionCompiler(JSON.createObjectNode(), fixture.resources()), official);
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

        private void handle(HttpExchange x) throws Exception {
            var path = x.getRequestURI().getPath();
            var headers = x.getRequestHeaders();
            if (path.equals(PREFIX + "/api/v1/runtimes") || path.equals("/api/v1/runtimes")) {
                var directory = JSON.createObjectNode().put("sessionIsolation", mode.setting);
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
            assertEquals("Bearer control", headers.getFirst("Authorization"));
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
            if (route.equals("POST /api/workspaces")) {
                out.put("id", "ws_builder");
            } else if (route.equals("PUT /api/workspaces/ws_builder/file")) {
                var file = JSON.readTree(x.getRequestBody()).path("path").textValue();
                assertTrue(List.of("AGENTS.md", BuilderRuntime.NO_MEMORY_FILE).contains(file));
            } else if (route.equals("POST /api/workspaces/ws_builder/publish")) {
                out.put("version", 1).put("digest", "a".repeat(64));
            } else if (route.startsWith("GET /api/v1/agents/")) {
                send(x, 404, out);
                return;
            } else if (route.equals("POST /api/v1/agents")) {
                var data = (ObjectNode) JSON.readTree(x.getRequestBody());
                agentId = data.path("id").textValue();
                assertTrue(data.path("agentKey").asText().matches("studio-builder-[a-f0-9]{64}"));
                var def = (ObjectNode) data.remove("definition");
                assertEquals("ws_builder", def.path("workspaceId").textValue());
                assertTrue(def.path("model").asText().matches("studio:[a-f0-9]{64}"));
                assertTrue(def.path("skills").isEmpty() && def.path("mcpServers").isEmpty());
                assertFalse(def.at("/tools/0/defaultConfig/enabled").asBoolean(true));
                out.set("agent", data.put("runtime", RUNTIME).put("engine", ENGINE).put("status", "active"));
                out.set("definition", def.put("version", 1));
            } else if (route.equals("POST /api/v1/chats")) {
                var data = (ObjectNode) JSON.readTree(x.getRequestBody());
                assertEquals(agentId, data.path("agentId").textValue());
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
            } else if (route.equals("POST /api/v1/chats/" + chat + "/turns")) {
                assertEquals(1, turns.incrementAndGet());
                message = JSON.readTree(x.getRequestBody()).path("message").textValue();
                dispatched.countDown();
                out.put("accepted", true).put("chatId", chat).put("runtime", RUNTIME).put("engine", ENGINE)
                        .put("isolation", mode.isolation).put("sessionId", session).put("runtimeSessionId", session)
                        .put("runId", fault == Fault.RUN ? UUID.randomUUID().toString() : run);
                send(x, 202, out);
                return;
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
            if (path.equals(eventsPath + "/stream")) {
                assertEquals("after=0&event_deltas=agent.message", x.getRequestURI().getRawQuery());
                assertEquals("text/event-stream", x.getRequestHeaders().getFirst("Accept"));
                previews.incrementAndGet();
                x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                x.sendResponseHeaders(200, 0);
                var output = x.getResponseBody();
                output.write(": connected\n\n".getBytes(StandardCharsets.UTF_8));
                output.flush();
                assertTrue(dispatched.await(10, TimeUnit.SECONDS));
                var frame = JSON.createObjectNode().put("sessionId", session).put("seq", -1);
                var payload = frame.putObject("payload").put("type", "agent.message").put("event_id", "reply");
                for (String part : List.of("", "{\"reply\":\"订单", "助手\",\"changes\":{\"name\":\"订单\"}}")) {
                    frame.put("type", part.isEmpty() ? "event_start" : "event_delta");
                    if (!part.isEmpty()) payload.put("delta", part);
                    output.write(("data: " + frame + "\n\n").getBytes(StandardCharsets.UTF_8));
                    output.flush();
                }
                return;
            }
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
            if (message != null && fault == Fault.READ_FAILED) {
                send(x, 504, JSON.createObjectNode().put("error", "EVENT_READ_TIMEOUT"));
                return;
            }
            var events = JSON.createArrayNode();
            if (fault == Fault.STALE) event(events, "user.message").put("text", "old turn");
            if (message != null) {
                var input = event(events, "user.message").put("text", message).put("turn_id", run);
                if (fault == Fault.USER_RUN) input.put("run_id", UUID.randomUUID().toString());
                if (fault == Fault.EXTRA_INPUT) event(events, "user.message").put("text", "other input");
                event(events, "session.run_started").put("turn_id", run);
                event(events, "span.model_request_start").put("request_id", "not-for-client");
                if (fault != null || polls.incrementAndGet() > 2) {
                    event(events, "span.model_request_end").put("request_id", "not-for-client");
                    if (fault == Fault.TOOL) event(events, "tool.call").put("toolName", "not-for-client");
                    if (fault == Fault.EXECUTION) {
                        event(events, "session.error").putObject("error").put("code", "SANDBOX_EXECUTION_FAILED");
                        event(events, "session.run_failed").put("status", "failed").put("code", "SANDBOX_EXECUTION_FAILED");
                    } else {
                        event(events, "agent.message").put("reply_id", "reply").put("text", ANSWER);
                        event(events, "session.status_idle");
                        event(events, "session.run_finished").put("status", "succeeded").put("output", ANSWER);
                    }
                }
            }
            send(x, 200, events);
        }

        // Runtime event arrays omit the session ID. The scoped request path supplies it.
        private ObjectNode event(ArrayNode events, String type) {
            int seq = events.size() + 1;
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
}
