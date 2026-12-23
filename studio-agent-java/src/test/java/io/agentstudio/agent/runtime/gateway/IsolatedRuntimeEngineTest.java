package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.model.PinBrokerFixture;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Loopback fixtures for the platform, model and isolation node. No container or real API key. */
class IsolatedRuntimeEngineTest {
    private static final String HOST = "127.0.0.1";
    private static final String OWNER = "tenant/space/alice";
    private static final String SCOPE = "?tenant=tenant&namespace=space";
    private static final String PREFIX = "/internal/isolated";
    private static final RuntimeKind KIND = RuntimeKind.PI;

    @RegisterExtension final PinBrokerFixture broker = new PinBrokerFixture();
    private final String control = UUID.randomUUID().toString();
    private final String data = UUID.randomUUID().toString();
    private final String nodeToken = UUID.randomUUID().toString();
    private final String modelKey = UUID.randomUUID().toString();
    private final Map<String, String> env = new HashMap<>();
    private final InMemoryEventStore events = new InMemoryEventStore();
    private final CountDownLatch arrived = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger steps = new AtomicInteger();
    private final AtomicInteger deletes = new AtomicInteger();
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicBoolean unexpected = new AtomicBoolean();
    private final AtomicBoolean leaked = new AtomicBoolean();
    private volatile String scenario = "normal";
    private volatile String slot;
    private HttpServer stub;
    private RuntimeAgentSpec spec;
    private IsolatedRuntimeEngine engine;

    @BeforeEach
    void setup() throws Exception {
        stub = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        stub.createContext("/", this::respond);
        stub.start();
        String base = "http://" + HOST + ":" + stub.getAddress().getPort();
        env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
        env.put("STUDIO_SESSION_SANDBOX_TOKEN", nodeToken);
        env.put("STUDIO_SESSION_SANDBOX_URL", base);
        env.put("STUDIO_AGENT_RUNTIME_TOKEN", control);
        env.put("STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", data);
        env.put("STUDIO_ENV", "test");
        String endpoint = base + "/v1";
        env.put("STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT", endpoint);
        env.put("STUDIO_MODEL_UPSTREAM_FIXTURE", modelKey);
        var pin = JSON.createObjectNode().put("modelName", "controlled")
                .put("baseUrl", endpoint).put("credentialRef", "FIXTURE");
        String id = broker.register(JSON.writeValueAsBytes(pin));
        spec = new RuntimeAgentSpec("agent", "tenant", "space", "key", "Test", id,
                "Stay scoped", 4, "", List.of(new RuntimeAgentSpec.SkillSpec("s", "guide", "1")),
                List.of(), Map.of("skills/guide/SKILL.md", "approved instructions"), null);
        var node = new SessionNode(env, HOST);
        var approved = Set.of(endpoint);
        var pins = new PinnedModelResolver(approved, broker.environment(env::get));
        var permissions = new SessionPermissions(pins, new StudioMcpToolClient(base), approved, node);
        engine = new IsolatedRuntimeEngine(KIND, node, permissions);
    }

    @AfterEach
    void cleanup() {
        release.countDown();
        if (engine != null) engine.close();
        if (stub != null) stub.stop(0);
        assertFalse(unexpected.get(), "Unexpected endpoint, identity or slot");
        assertFalse(leaked.get(), "Unexpected credential or owner in guest traffic");
    }

    @Test
    void invalidModesMissingOrReusedCredentialsAndLocalProductionRuntimeFailClosed() {
        var config = RuntimeConfig.load(new String[]{"--port=0"}, env);
        env.put("STUDIO_SESSION_SANDBOX_MODE", "optional");
        assertThrows(IllegalArgumentException.class, () -> AgentRuntimeMain.createServer(config, env));
        env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
        env.remove("STUDIO_SESSION_SANDBOX_TOKEN");
        assertThrows(IllegalArgumentException.class, () -> AgentRuntimeMain.createServer(config, env));
        env.put("STUDIO_SESSION_SANDBOX_TOKEN", control);
        assertThrows(IllegalArgumentException.class, () -> new SessionNode(env, HOST));
        env.put("STUDIO_SESSION_SANDBOX_TOKEN", nodeToken);
        env.put("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true");
        assertThrows(IllegalArgumentException.class, () -> new SessionNode(env, "0.0.0.0"));
        env.put("STUDIO_ENV", "production");
        assertThrows(IllegalArgumentException.class, () -> new SessionNode(env, HOST));
        env.put("STUDIO_SESSION_SANDBOX_URL", "http://example.invalid");
        env.remove("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER");
        assertThrows(IllegalArgumentException.class, () -> new SessionNode(env, HOST));
        assertEquals(0, steps.get());
    }

    @ParameterizedTest
    @CsvSource({"pi,execution", "google-adk,execution", "pi,required", "google-adk,required", "agentscope,required"})
    void scopedAlternativesActuallyUseThePinnedResponsesWireProtocol(String runtime, String mode)
            throws Exception {
        var preview = new CountDownLatch(1);
        env.put("STUDIO_SESSION_SANDBOX_MODE", mode);
        var node = new SessionNode(env, HOST);
        var kind = RuntimeKind.parse(runtime);
        String base = "http://" + HOST + ":" + stub.getAddress().getPort();
        String endpoint = base + "/exact/provider/responses";
        var pin = JSON.createObjectNode().put("modelName", "controlled-responses")
                .put("protocol", "openai-responses").put("baseUrl", endpoint)
                .put("credentialRef", "platform-version");
        pin.putObject("parameters").put("temperature", 0).put("max_tokens", 96);
        String fingerprint = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(pin)));
        String brokerPath = "/internal/agent-models/" + fingerprint;
        var credentialCalls = new AtomicInteger();
        String brokerToken = UUID.randomUUID().toString();
        stub.createContext(brokerPath, exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath();
                if (!("Bearer " + brokerToken).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"GET".equals(exchange.getRequestMethod())) {
                    unexpected.set(true);
                    exchange.sendResponseHeaders(403, -1);
                } else if ((brokerPath + "/pin").equals(path)) {
                    send(exchange, 200, pin);
                } else if (brokerPath.equals(path)) {
                    credentialCalls.incrementAndGet();
                    send(exchange, 200, JSON.createObjectNode().put("fingerprint", fingerprint).put("apiKey", modelKey));
                } else {
                    unexpected.set(true);
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        stub.createContext("/exact/provider/responses", exchange -> {
            try (exchange) {
                modelCalls.incrementAndGet();
                var body = JSON.readTree(exchange.getRequestBody());
                if (!("Bearer " + modelKey).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"POST".equals(exchange.getRequestMethod())
                        || !"/exact/provider/responses".equals(exchange.getRequestURI().toString())
                        || !"controlled-responses".equals(body.path("model").asText())
                        || !body.path("stream").asBoolean()
                        || !"text/event-stream".equals(exchange.getRequestHeaders().getFirst("Accept"))
                        || body.has("messages") || !body.path("input").isArray()
                        || !body.path("input").toString().contains("test")
                        || body.path("store").asBoolean(true) || body.has("max_tokens")
                        || body.path("max_output_tokens").asInt() != 96
                        || body.path("temperature").asDouble(-1) != 0) unexpected.set(true);
                var reply = JSON.createObjectNode().put("id", "resp_probe").put("status", "completed");
                reply.putArray("output").addObject().put("type", "message")
                        .putArray("content").addObject().put("type", "output_text").put("text", "verified answer");
                if ("execution".equals(mode)) {
                    // A provider may send one JSON result despite receiving a streaming request.
                    send(exchange, 200, reply);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, 0);
                var out = exchange.getResponseBody();
                out.write("data: {\"type\":\"response.output_text.delta\",\"delta\":\"verified \"}\n\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
                // The first preview must reach the live session before the model completes.
                try {
                    if (!preview.await(5, TimeUnit.SECONDS)) unexpected.set(true);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
                out.write(("data: {\"type\":\"response.completed\",\"response\":" + reply + "}\n\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        var approved = Set.of(endpoint);
        var settings = Map.of("STUDIO_PLATFORM_RESOURCE_URL", base, "STUDIO_PLATFORM_RESOURCE_TOKEN", brokerToken);
        var pins = new PinnedModelResolver(approved, settings::get);
        String model = "studio:" + fingerprint;
        assertThrows(IllegalArgumentException.class, () -> pins.resolve(model));
        assertEquals(0, credentialCalls.get(), "Direct clients must not receive Responses credentials");
        spec = new RuntimeAgentSpec("agent", "tenant", "space", "key", "Test", model,
                "Stay scoped", 4, "", List.of(), List.of(), Map.of(), null);
        var permissions = new SessionPermissions(pins, new StudioMcpToolClient(base), approved, node);
        try (var scoped = new IsolatedRuntimeEngine(kind, node, permissions)) {
            var chat = scoped.open("tenant", "space", spec, "title", runtime, OWNER);
            var deltas = new java.util.concurrent.CopyOnWriteArrayList<String>();
            try (var subscription = events.subscribe(chat.sessionId(), 0, event -> {
                if (!"agent.output.delta".equals(event.type())) return;
                deltas.add(event.payload().path("delta").asText());
                preview.countDown();
            })) {
                var submission = scoped.submitTurn(chat, spec, "test", events);
                assertEquals(kind.engineId(), submission.path("engine").asText());
                var terminal = await(chat, submission.path("runId").asText());
                assertEquals("session.run_finished", terminal.type());
                assertEquals("verified answer", terminal.payload().path("output").asText());
                assertEquals(kind.engineId(), terminal.payload().path("engine").asText());
                assertEquals("execution".equals(mode) ? List.of("verified answer") : List.of("verified ", "answer"), deltas);
            }
        }
        assertEquals(1, credentialCalls.get());
        assertEquals(1, modelCalls.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pi", "google-adk"})
    void scopedAlternativesRefuseForeignProtocolsAndNonPlatformResponsesCredentials(String runtime) throws Exception {
        String base = "http://" + HOST + ":" + stub.getAddress().getPort();
        var pins = new PinnedModelResolver(Set.of(base, base + "/v1"), broker.environment(env::get));
        for (String protocol : List.of("openai-chat-full", "anthropic", "openai-responses", "unknown")) {
            var pin = JSON.createObjectNode().put("modelName", "controlled").put("baseUrl", base + "/v1")
                    .put("protocol", protocol)
                    .put("credentialRef", Set.of("openai-responses", "openai-chat-full").contains(protocol) ? "FIXTURE" : "platform-version");
            String id = broker.register(JSON.writeValueAsBytes(pin));
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> pins.resolveForSession(id, RuntimeKind.parse(runtime)));
            assertEquals("unknown".equals(protocol) ? "Unsupported model protocol"
                    : "MODEL_PROTOCOL_REQUIRES_AGENTSCOPE", failure.getMessage());
        }
        var noPath = JSON.createObjectNode().put("baseUrl", base).put("protocol", "openai-responses")
                .put("credentialRef", "platform-version");
        String id = broker.register(JSON.writeValueAsBytes(noPath));
        assertEquals("MODEL_PROTOCOL_REQUIRES_AGENTSCOPE", assertThrows(IllegalArgumentException.class,
                () -> pins.resolveForSession(id, RuntimeKind.parse(runtime))).getMessage());
        assertEquals(0, modelCalls.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"agentscope", "pi", "google-adk"})
    void defaultRunsTwoTurnsWithNoSessionNodeOrScriptsAndReleasesIdleState(String runtime) throws Exception {
        env.keySet().removeIf(key -> key.startsWith("STUDIO_SESSION_SANDBOX_"));
        var node = new SessionNode(env, HOST);
        var kind = RuntimeKind.parse(runtime);
        String base = "http://" + HOST + ":" + stub.getAddress().getPort();
        var approved = Set.of(base + "/v1");
        var pins = new PinnedModelResolver(approved, broker.environment(env::get));
        var permissions = new SessionPermissions(pins, new StudioMcpToolClient(base), approved, node);
        var local = new IsolatedRuntimeEngine(kind, node, permissions);
        try (var registry = new RuntimeRegistry(kind, Set.of(kind), List.of(local))) {
            var catalog = registry.publicCatalog();
            assertEquals("execution", catalog.path("sessionIsolation").asText());
            assertFalse(catalog.path("pythonAnalysis").asBoolean());
            assertFalse(catalog.toString().contains("session-isolation"));
            assertTrue(catalog.toString().contains("execution-isolation"));
            registry.registerAgent("tenant", "space", spec, runtime, OWNER);
            var chat = registry.createChat("tenant", "space", spec.id(), "test", runtime, OWNER);
            assertTrue(chat.sessionId().matches("exec_[a-f0-9]{32}"));
            assertFalse(local.owns(chat, "tenant/space/bob"));
            assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> local.submitTurn(
                    chat, spec, "files", events, JSON.createObjectNode()));
            scenario = "history";
            for (String text : List.of("first-turn", "second-turn")) {
                var result = local.submitTurn(chat, spec, text, events);
                assertEquals("execution", result.path("isolation").asText());
                var terminal = await(chat, result.get("runId").asText());
                assertEquals("session.run_finished", terminal.type());
                assertEquals("approved answer", terminal.payload().get("output").asText());
                assertEquals("execution", terminal.payload().get("isolation").asText());
            }
            registry.expireIdle(System.nanoTime());
            assertTrue(local.owns(chat, OWNER));
            registry.expireIdle(System.nanoTime() + TimeUnit.MINUTES.toNanos(31));
            assertFalse(local.owns(chat, OWNER));
            assertNull(registry.sessionByChatId(chat.chatId()));
            assertNull(registry.sessionBySessionId(chat.sessionId()));
            assertThrows(IllegalArgumentException.class, () -> local.submitTurn(chat, spec, "again", events));
        }
        assertEquals(2, modelCalls.get());
        assertEquals(0, steps.get());
        assertEquals(0, deletes.get());
    }

    @Test
    void requiresExactToolGrantsAndRejectsUnsupportedFeaturesBeforeOpening() throws Exception {
        var def = JSON.createObjectNode();
        var group = def.putArray("tools").addObject().put("type", "mcp_toolset")
                .put("mcpServerName", "orders");
        group.putObject("defaultConfig").put("enabled", false).putObject("permissionPolicy").put("type", "deny");
        var entry = group.putArray("configs").addObject().put("name", "lookup").put("enabled", true);
        entry.putObject("permissionPolicy").put("type", "always_allow");
        var mcp = new RuntimeAgentSpec.McpServerSpec("orders", "", List.of("lookup"), Map.of(), "");
        var frozen = new RuntimeAgentSpec("agent", "tenant", "space", "key", "test", spec.modelId(),
                "system", 8, "", List.of(), List.of(mcp), Map.of(), def);
        assertEquals(1, engine.registerAgent("tenant", "space", frozen).at("/definition/version").asInt());
        entry.put("enabled", false);
        assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> engine.registerAgent("tenant", "space", frozen));
        entry.put("enabled", true);
        entry.putObject("permissionPolicy").put("type", "require_confirmation");
        assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> engine.registerAgent("tenant", "space", frozen));
        for (String file : List.of("studio/fixed-team.json", "studio/fixed-memory.json", "studio/skill-scripts.json")) {
            var blocked = new RuntimeAgentSpec("agent", "tenant", "space", "key", "test", spec.modelId(),
                    "system", 8, "", List.of(), List.of(), Map.of(file, "{}"), null);
            assertThrows(IsolatedRuntimeEngine.Unavailable.class,
                    () -> engine.open("tenant", "space", blocked, "title", "pi", OWNER));
        }
        assertEquals(0, steps.get());
    }

    @Test
    void requiresRuntimeOwnerAndReadinessBeforeAcceptingSession() {
        assertThrows(IsolatedRuntimeEngine.Unavailable.class,
                () -> engine.createChat("tenant", "space", spec, "title"));
        assertThrows(IsolatedRuntimeEngine.Unavailable.class,
                () -> engine.open("tenant", "space", spec, "title", "google-adk", OWNER));
        assertThrows(IsolatedRuntimeEngine.Unavailable.class,
                () -> engine.open("tenant", "other", spec, "title", "pi", OWNER));
        scenario = "runtime";
        assertThrows(IsolatedRuntimeEngine.Unavailable.class, this::open);
        assertEquals(0, steps.get());
    }

    @Test
    void httpChecksIsolationPrefixServiceIdentityNamespaceAndOwnerBeforeDispatch() throws Exception {
        var registry = new RuntimeRegistry(KIND, Set.of(KIND), List.of(engine));
        registry.registerAgent("tenant", "space", spec, KIND.id(), OWNER);
        String stranger = "other/owner/name";
        assertThrows(IllegalArgumentException.class,
                () -> registry.registerAgent("tenant", "space", spec, KIND.id(), stranger));
        assertThrows(IllegalArgumentException.class,
                () -> registry.createChat("tenant", "space", spec.id(), "title", KIND.id(), stranger));
        assertNull(registry.registeredRuntime("tenant", "space", spec.id(), stranger));
        var workspace = registry.createWorkspace("tenant", "space", OWNER);
        assertThrows(IllegalArgumentException.class,
                () -> registry.checkWorkspace("tenant", "space", workspace, stranger));
        var chat = registry.createChat("tenant", "space", spec.id(), "title", KIND.id(), OWNER);
        assertTrue(chat.sessionId().matches("sbx_[a-f0-9]{32}"));
        var http = HttpClient.newHttpClient();
        try (var gateway = new MultiRuntimeHttpServer(HOST, 0, registry, RuntimeAccess.load(HOST, env))) {
            gateway.start();
            URI base = URI.create("http://" + HOST + ":" + gateway.port());
            String path = "/api/v1/sessions/" + chat.sessionId() + "/events";
            String other = "tenant/space/bob";
            assertNotEquals(registry.registrationEpoch(),
                    new RuntimeRegistry(KIND, Set.of(KIND), List.of(engine)).registrationEpoch());
            assertEquals(409, status(http, base, PREFIX + "/api/v1/chats" + SCOPE, OWNER, false,
                    "{\"agentId\":\"" + spec.id() + "\",\"registrationEpoch\":\"previous-gateway\"}"));
            assertEquals(403, status(http, base, path + SCOPE, OWNER, false, null));
            assertEquals(403, status(http, base, PREFIX + path + SCOPE, null, false, null));
            assertEquals(403, status(http, base, PREFIX + path + SCOPE, "bad", false, null));
            assertEquals(404, status(http, base, PREFIX + path + SCOPE, other, false, null));
            assertEquals(404, status(http, base, PREFIX + path + "?tenant=tenant&namespace=other",
                    OWNER, false, null));
            assertEquals(200, status(http, base, PREFIX + path + SCOPE, OWNER, false, null));
            assertEquals(404, status(http, base, PREFIX + "/api/v1/chats/" + chat.chatId()
                    + "/turns" + SCOPE, other, false, "{\"message\":\"test\"}"));
            String internal = PREFIX + "/api/sessions/" + chat.sessionId() + "/events";
            assertEquals(401, status(http, base, internal, OWNER, false, null));
            assertEquals(404, status(http, base, internal, other, true, null));
            assertEquals(404, status(http, base, internal, other, true, "{\"events\":[]}"));
            assertEquals(200, status(http, base, internal, OWNER, true, null));
            assertEquals(0, steps.get());
        }
    }

    @Test
    void scopedReplyPreviewPaginatesTheOriginalSequenceOnlyForTheSessionOwner() throws Exception {
        var registry = new RuntimeRegistry(KIND, Set.of(KIND), List.of(engine));
        registry.registerAgent("tenant", "space", spec, KIND.id(), OWNER);
        String id = registry.createChat("tenant", "space", spec.id(), "title", KIND.id(), OWNER).sessionId();
        var store = registry.eventStore();
        store.emit(id, "session.run_started", "run", null, null, null);
        for (int i = 0; i < 1000; i++) {
            store.emit(id, "agent.output.delta", "run", "reply", null,
                    JSON.createObjectNode().put("run_id", "run").put("reply_id", "reply").put("delta", "text"));
        }
        store.emit(id, "session.run_finished", "run", null, null, null);
        try (var gateway = new MultiRuntimeHttpServer(HOST, 0, registry, RuntimeAccess.load(HOST, env))) {
            gateway.start();
            var client = HttpClient.newHttpClient();
            var base = URI.create("http://" + HOST + ":" + gateway.port());
            String path = PREFIX + "/api/sessions/" + id + "/events";
            String preview = path + "?reply_preview=true";
            assertEquals(401, status(client, base, preview, OWNER, false, null));
            assertEquals(404, status(client, base, preview, "tenant/space/bob", true, null));
            var request = HttpRequest.newBuilder().timeout(Duration.ofSeconds(10))
                    .header("X-Studio-Owner", OWNER).header("X-Builder-Internal-Token", data)
                    .header("X-Builder-Internal-User", "namespace:tenant:space");
            var handler = HttpResponse.BodyHandlers.ofString();
            var transcript = JSON.readTree(client.send(request.uri(base.resolve(path)).build(), handler).body());
            assertTrue(transcript.isArray());
            assertEquals(2, transcript.size());
            assertEquals(1002, transcript.at("/1/seq").asLong());
            var first = client.send(request.uri(base.resolve(preview + "&after=0")).build(), handler);
            assertEquals("1000", first.headers().firstValue("X-Studio-Next-After").orElseThrow());
            assertEquals("no-store", first.headers().firstValue("Cache-Control").orElseThrow());
            var events = JSON.readTree(first.body());
            assertEquals(1000, events.size());
            assertEquals(transcript.get(0), events.get(0));
            assertEquals("agent.output.delta", events.at("/1/type").asText());
            assertEquals("text", events.at("/1/payload/delta").asText());
            var second = client.send(request.uri(base.resolve(preview + "&after=1000")).build(), handler);
            assertTrue(second.headers().firstValue("X-Studio-Next-After").isEmpty());
            var tail = JSON.readTree(second.body());
            assertEquals(2, tail.size());
            assertEquals(1001, tail.at("/0/seq").asLong());
            assertEquals(transcript.get(1), tail.get(1));
        }
    }

    private int status(HttpClient client, URI base, String path, String owner, boolean internal, String body)
            throws Exception {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5));
        if (owner != null) request.header("X-Studio-Owner", owner);
        if (internal) request.header("X-Builder-Internal-Token", data)
                .header("X-Builder-Internal-User", "namespace:tenant:space");
        else request.header("Authorization", "Bearer " + control);
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofString(body));
        return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @ParameterizedTest
    @ValueSource(strings = {"unsolicited-tool", "unapproved-model-tool", "wrong-header",
            "wrong-id", "invented-answer", "cleanup-failed", "changed-arguments", "model-echo"})
    void deniesInvalidRepliesWithoutToolExecutionOrReplay(String action) throws Exception {
        var chat = open();
        scenario = action;
        var terminal = await(chat, submit(chat));
        assertEquals("session.run_failed", terminal.type());
        assertEquals("cleanup-failed".equals(action) ? "SANDBOX_CLEANUP_UNCONFIRMED"
                : "SANDBOX_EXECUTION_FAILED", terminal.payload().path("code").asText());
        assertEquals(Set.of("unapproved-model-tool", "changed-arguments", "model-echo").contains(action)
                ? 1 : 0, modelCalls.get());
        int requests = "changed-arguments".equals(action) ? 2 : 1;
        assertEquals(requests, steps.get());
        assertEquals(1, deletes.get());
        assertTrue(events.list(chat.sessionId(), 0, 20).stream()
                .noneMatch(event -> event.type().startsWith("tool.") || event.type().equals("agent.message")));
        assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> submit(chat));
        assertEquals(requests, steps.get());
        assertFalse(events.list(chat.sessionId(), 0, 20).toString().contains(modelKey));
    }

    @Test
    void expiredSecondTurnNeverInitializesANewSessionOrSwitchesBackends() throws Exception {
        var chat = open();
        assertTrue(engine.owns(chat, OWNER));
        assertFalse(engine.owns(chat, "tenant/space/bob"));
        var first = await(chat, submit(chat));
        assertEquals("session.run_finished", first.type());
        assertEquals("approved answer", first.payload().path("output").textValue());
        var transcript = engine.listRuntimeEvents(chat, 0, events);
        assertEquals("user.message", transcript.get(0).path("type").textValue());
        assertEquals(first.runId(), transcript.at("/0/payload/run_id").textValue());
        assertFalse(transcript.get(0).has("source"));
        assertTrue(transcript.toString().contains("session.status_idle"));
        assertFalse(transcript.toString().contains("agent.output.delta"));
        assertEquals(2, steps.get());
        scenario = "expired";
        assertEquals("session.run_failed", await(chat, submit(chat)).type());
        assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> submit(chat));
        assertEquals(3, steps.get());
        assertEquals(1, modelCalls.get());
        assertEquals(1, deletes.get());
    }

    @Test
    void onlyCancelsTheCurrentRunAndNeverDeliversLateResults() throws Exception {
        var chat = open();
        scenario = "block";
        String run = submit(chat);
        try {
            assertTrue(arrived.await(5, TimeUnit.SECONDS));
            assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> submit(chat));
            assertFalse(engine.interrupt(chat, "other", events).path("accepted").asBoolean());
            assertTrue(engine.interrupt(chat, run, events).path("accepted").asBoolean());
        } finally {
            release.countDown();
        }
        assertEquals("session.run_cancelled", await(chat, run).type());
        assertFalse(engine.interrupt(chat, run, events).path("accepted").asBoolean());
        assertEquals(0, modelCalls.get());
        assertEquals(1, steps.get());
        assertEquals(1, deletes.get());
    }

    private RuntimeChatSession open() throws Exception {
        return engine.open("tenant", "space", spec, "title", "pi", OWNER);
    }

    private String submit(RuntimeChatSession chat) {
        return engine.submitTurn(chat, spec, "test", events).get("runId").asText();
    }

    private RuntimeEvent await(RuntimeChatSession chat, String run) throws Exception {
        var result = new CompletableFuture<RuntimeEvent>();
        try (var subscription = events.subscribe(chat.sessionId(), 0, event -> {
            if (run.equals(event.runId()) && Set.of("session.run_finished", "session.run_failed",
                    "session.run_cancelled").contains(event.type())) result.complete(event);
        })) {
            return result.get(15, TimeUnit.SECONDS);
        }
    }

    private void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if ("/v1/chat/completions".equals(path) && "POST".equals(method)) {
                if (!("Bearer " + modelKey).equals(auth)) unexpected.set(true);
                int n = modelCalls.incrementAndGet();
                var input = JSON.readTree(exchange.getRequestBody());
                if ("history".equals(scenario) && (!input.path("messages").toString().contains("first-turn")
                        || n == 2 && !input.path("messages").toString().contains("second-turn")
                        || input.path("tools").toString().contains("studio_python"))) unexpected.set(true);
                var body = JSON.createObjectNode();
                var msg = body.putArray("choices").addObject().putObject("message");
                if ("model-echo".equals(scenario)) {
                    msg.put("content", modelKey);
                } else if ("changed-arguments".equals(scenario)) {
                    msg.putArray("tool_calls").addObject().put("id", "call_2").put("type", "function")
                            .putObject("function").put("name", "load_skill_through_path")
                            .put("arguments", "{\"skill_name\":\"guide\"}");
                } else if ("unapproved-model-tool".equals(scenario)) {
                    msg.putArray("tool_calls").addObject().put("id", "call_1").put("type", "function")
                            .putObject("function").put("name", "unlisted").put("arguments", "{}");
                } else msg.put("content", "approved answer");
                send(exchange, 200, body);
                return;
            }
            if (!("Bearer " + nodeToken).equals(auth)
                    || !"runsc".equals(exchange.getRequestHeaders().getFirst("X-Required-Runtime"))) {
                unexpected.set(true);
                send(exchange, 403, JSON.createObjectNode());
                return;
            }
            if (path.equals("/internal/sandbox/ready") && "GET".equals(method)) {
                send(exchange, 200, JSON.createObjectNode().put("status", "ready")
                        .put("runtime", "runtime".equals(scenario) ? "runc" : "runsc"));
                return;
            }
            if ("DELETE".equals(method) && path.equals("/internal/sandbox/sessions/" + slot)) {
                deletes.incrementAndGet();
                send(exchange, "cleanup-failed".equals(scenario) ? 503 : 200,
                        JSON.createObjectNode().put("status", "closed"));
                return;
            }
            if (!"POST".equals(method) || !path.matches("/internal/sandbox/sessions/[0-9a-f]{64}/step")) {
                unexpected.set(true);
                send(exchange, 404, JSON.createObjectNode());
                return;
            }
            String current = path.split("/")[4];
            if (slot != null && !slot.equals(current)) unexpected.set(true);
            slot = current;
            var frame = JSON.readTree(exchange.getRequestBody());
            String raw = frame.toString();
            if (List.of(modelKey, nodeToken, control, data, OWNER, spec.modelId()).stream().anyMatch(raw::contains))
                leaked.set(true);
            if ((steps.incrementAndGet() == 1) != frame.has("init")) unexpected.set(true);
            if ("block".equals(scenario)) {
                arrived.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) unexpected.set(true);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.getResponseHeaders().set("X-Sandbox-Runtime",
                    "wrong-header".equals(scenario) ? "runc" : "runsc");
            ObjectNode response = JSON.createObjectNode().put("id", frame.get("id").asText());
            switch (scenario) {
                case "expired" -> { send(exchange, 410, response); return; }
                case "wrong-id" -> response.put("id", "0".repeat(32));
                case "unsolicited-tool" -> response.put("op", "tool").put("name", "unlisted").putObject("arguments");
                case "invented-answer", "cleanup-failed" -> response.put("op", "done").put("output", "untrusted");
                default -> {
                    if ("changed-arguments".equals(scenario) && frame.has("value")) {
                        response.put("op", "tool").put("name", "load_skill_through_path")
                                .putObject("arguments").put("skill_name", "changed");
                    } else if ("result".equals(frame.get("op").textValue())) {
                        response.put("op", "done").put("output", frame.at("/value/text").asText());
                    } else {
                        response.put("op", "model").putArray("messages").addObject()
                                .put("role", "user").put("content", "test").putArray("toolCalls");
                    }
                }
            }
            send(exchange, 200, response);
        }
    }

    private static void send(HttpExchange exchange, int status, JsonNode result) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(result);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
