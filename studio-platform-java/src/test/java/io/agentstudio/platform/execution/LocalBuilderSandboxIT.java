package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Opt-in only. Uses an existing development Docker node, a private gateway, H2 and a loopback model. */
@EnabledIfSystemProperty(named = "studio.test.builderNode", matches = ".+")
class LocalBuilderSandboxIT {
    private static final String LOCAL = "http://127.0.0.1:";
    private static final List<String> INPUTS = List.of("创建订单客服", "改名为售后客服");
    private static final List<String> NAMES = List.of("订单客服", "售后客服");
    private static final List<String> REPLIES = List.of("已创建订单客服", "已改名为售后客服");

    private final String modelKey = id();
    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch[] previews = {new CountDownLatch(1), new CountDownLatch(1)};
    private final AtomicReference<String> failure = new AtomicReference<>();

    @Test
    void privateSandboxPerCommandWithLivePreviewAndReplay(@TempDir Path temp) throws Exception {
        run(temp, false);
    }

    @Test
    void fullUrlResponsesWithLivePreviewAndReplay(@TempDir Path temp) throws Exception {
        run(temp, true);
    }

    private void run(Path temp, boolean responses) throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + id() + ";MODE=MySQL");
        var db = new Jdbc(source);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var workers = Executors.newFixedThreadPool(4);
        server.setExecutor(workers);
        server.createContext("/v1/", exchange -> model(exchange, responses));
        server.start();
        try (var keepAlive = db.connection()) {
            ProjectionFixture.install(keepAlive);
            var identity = new Accounts(db, true).bootstrap("19900000001", "Controlled-password-2026", "Test");
            var actor = db.read(c -> Accounts.actor(Jdbc.one(c, Accounts.CONTEXT + " AND u.id=? AND s.id=?",
                    identity.get("userId"), identity.get("workspaceId")), ""));
            String providerUrl = LOCAL + server.getAddress().getPort() + "/v1";
            String endpoint = responses ? providerUrl + "/responses" : providerUrl;
            var resources = new Resources(db, new byte[32],
                    responses ? Set.of(providerUrl, endpoint) : Set.of(providerUrl));
            String deployment = deployment(resources, actor, providerUrl, endpoint);
            var store = new ConfigurationStore(source);
            String platform = id(), control = id(), events = id();
            try (var internal = new PlatformServer(0, store, Map.of())) {
                internal.modelCredentials(new InternalModelAccess(resources, platform));
                internal.start();
                var gateway = launch(temp, endpoint, internal.port(), platform, control, events);
                try {
                    String line = gateway.inputReader().readLine();
                    assertNotNull(line, "Gateway did not start");
                    var match = java.util.regex.Pattern.compile("listening on 127[.]0[.]0[.]1:([0-9]+)").matcher(line);
                    assertTrue(match.find(), "Gateway did not publish a loopback port");
                    var base = URI.create(LOCAL + match.group(1));
                    var config = new PlatformConfiguration(Map.of("STUDIO_ENV", "test",
                            "STUDIO_SESSION_SANDBOX_MODE", "required", "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true"));
                    var official = new OfficialServiceClient(base, control, JSON.createArrayNode(), 8, config.origins())
                            .dynamicScopes("default").runtime(base, events);
                    assertTrue(official.isolated());
                    var compiler = new DefinitionCompiler(JSON.createObjectNode(), resources);
                    var links = new ExecutionLinks(source, store, compiler, official);
                    var apps = new AgentApplicationsApi(store, resources, links);
                    exercise(server, new AgentBuilderApi(apps, deployment, true), actor, db, deployment, official);
                } finally {
                    gateway.destroy();
                    if (!gateway.waitFor(30, TimeUnit.SECONDS)) gateway.destroyForcibly().waitFor();
                }
            }
        } finally {
            server.stop(0);
            workers.shutdownNow();
        }
    }

    private String deployment(Resources resources, Accounts.Actor actor, String providerUrl, String endpoint)
            throws Exception {
        var provider = JSON.<JsonNode>valueToTree(resources.customConnection(actor, JSON.createObjectNode()
                .put("name", "Loopback").put("protocol", "openai").put("baseUrl", providerUrl)
                .put("credentialAlias", "Fixture").put("apiKey", modelKey)));
        var spec = (ObjectNode) JSON.readTree("""
                {"name":"Deployment","model":"chat-model",
                 "capabilities":{"operations":["chat"],"parameters":[]},"parameters":{}}
                """);
        spec.put("providerId", provider.path("providerId").asText());
        spec.put("credentialId", provider.path("credentialId").asText());
        if (!providerUrl.equals(endpoint))
            spec.putObject("endpointConfig").putObject("chat").put("adapter", "openai-responses")
                    .put("addressMode", "full-url").put("requestUrl", endpoint);
        return resources.deployment(actor, null, spec).path("id").asText();
    }

    private static Process launch(Path temp, String endpoint, int internalPort, String platform,
                                  String control, String events) throws IOException {
        var settings = new HashMap<String, String>();
        var file = Path.of(System.getProperty("studio.test.builderNode"));
        for (String line : Files.readAllLines(file)) {
            String[] pair = line.split("=", 2);
            if (Set.of("STUDIO_ENV", "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER",
                    "STUDIO_SESSION_SANDBOX_TOKEN").contains(pair[0]))
                assertTrue(pair.length == 2 && settings.putIfAbsent(pair[0], pair[1]) == null);
        }
        assertTrue(Set.of("test", "development").contains(settings.getOrDefault("STUDIO_ENV", "")));
        assertEquals("true", settings.get("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER"));
        String node = settings.getOrDefault("STUDIO_SESSION_SANDBOX_TOKEN", "");
        assertTrue(node.length() >= 32, "Missing development node credential");
        int port = Integer.parseInt(System.getProperty("studio.test.builderNodePort", "8092"));
        assertTrue(port > 0 && port <= 65535);
        var home = Path.of(System.getProperty("studio.test.sessionGateway")).toAbsolutePath();
        var jar = home.resolve("studio-agent-java-0.1.0.jar");
        assertTrue(Files.isRegularFile(jar) && Files.isDirectory(home.resolve("runtime-libs")));
        var javaBin = Path.of(System.getProperty("java.home"), "bin", "java");
        var launch = new ProcessBuilder(javaBin.toString(), "-XX:TieredStopAtLevel=1",
                "-Duser.home=" + temp, "-Djava.io.tmpdir=" + temp, "-cp",
                jar + System.getProperty("path.separator") + home.resolve("runtime-libs/*"),
                "io.agentstudio.agent.runtime.gateway.AgentRuntimeMain", "--host=127.0.0.1", "--port=0")
                .directory(temp.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = launch.environment();
        env.clear();
        env.put("STUDIO_ENV", "test");
        env.put("STUDIO_SESSION_SANDBOX_MODE", "required");
        env.put("STUDIO_SESSION_SANDBOX_URL", LOCAL + port);
        env.put("STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true");
        env.put("STUDIO_SESSION_SANDBOX_TOKEN", node);
        env.put("STUDIO_PLATFORM_RESOURCE_URL", LOCAL + internalPort);
        env.put("STUDIO_PLATFORM_RESOURCE_TOKEN", platform);
        env.put("STUDIO_AGENT_RUNTIME_TOKEN", control);
        env.put("STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", events);
        // Only the platform can issue the pinned model credential. No gateway fixture credential.
        env.put("STUDIO_MODEL_ALLOWED_ENDPOINTS", endpoint);
        return launch.start();
    }

    private void model(HttpExchange exchange, boolean responses) throws IOException {
        try (exchange) {
            int round = calls.getAndIncrement();
            if (round >= INPUTS.size()
                    || !("Bearer " + modelKey).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                failure.compareAndSet(null, "Unexpected model call or invalid platform-issued credential");
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            String path = responses ? "/v1/responses" : "/v1/chat/completions";
            if (!"POST".equals(exchange.getRequestMethod()) || !path.equals(exchange.getRequestURI().toString())) {
                failure.compareAndSet(null, "Expected model POST to " + path);
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            JsonNode body = JSON.readTree(exchange.getRequestBody());
            if (!body.path("stream").isBoolean() || !body.path("stream").asBoolean()
                    || responses && (!body.path("store").isBoolean() || body.path("store").asBoolean()
                            || body.has("messages") || body.has("previous_response_id"))) {
                failure.compareAndSet(null, "Expected a streaming request without provider-side state");
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            var messages = body.path(responses ? "input" : "messages");
            var users = new ArrayList<String>();
            for (var message : messages) {
                String role = message.path("role").asText();
                if ("user".equals(role)) users.add(message.path("content").asText());
                else if (!"system".equals(role)) failure.compareAndSet(null, "Unexpected previous runtime message");
            }
            if (!"chat-model".equals(body.path("model").asText())
                    || !body.path("tools").isEmpty() || users.size() != 1 || !users.get(0).contains(INPUTS.get(round))
                    || (round == 1 && !users.get(0).contains(REPLIES.get(0)))) {
                failure.compareAndSet(null, "Expected one fresh user context with builder history and no tools");
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            // The SSE client must receive the reply before the model can finish its proposal.
            String first = "{\"reply\":\"" + REPLIES.get(round) + "\",";
            String rest = "\"changes\":{\"name\":\"" + NAMES.get(round) + "\"}}";
            if (responses) responseChunk(exchange, round, first, null);
            else chunk(exchange, first, false);
            try {
                if (!previews[round].await(12, TimeUnit.SECONDS))
                    failure.compareAndSet(null, "No live delta before model completion");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            if (responses) responseChunk(exchange, round, rest, first + rest);
            else chunk(exchange, rest, true);
        }
    }

    private static void responseChunk(HttpExchange exchange, int round, String delta, String complete)
            throws IOException {
        String messageId = "msg_" + round;
        var response = JSON.createObjectNode().put("object", "response").put("id", "resp_" + round)
                .put("status", complete == null ? "in_progress" : "completed");
        var output = response.putArray("output");
        var part = JSON.createObjectNode().put("item_id", messageId).put("output_index", 0).put("content_index", 0);
        if (complete == null)
            event(exchange, 0, "response.created", JSON.createObjectNode().set("response", response));
        event(exchange, complete == null ? 1 : 2, "response.output_text.delta", part.deepCopy().put("delta", delta));
        if (complete != null) {
            event(exchange, 3, "response.output_text.done", part.put("text", complete));
            output.addObject().put("type", "message").put("id", messageId).put("status", "completed")
                    .put("role", "assistant").putArray("content").addObject()
                    .put("type", "output_text").put("text", complete).putArray("annotations");
            event(exchange, 4, "response.completed", JSON.createObjectNode().set("response", response));
        }
        exchange.getResponseBody().flush();
    }

    private static void event(HttpExchange exchange, int seq, String type, ObjectNode body) throws IOException {
        body.put("type", type).put("sequence_number", seq);
        String frame = "event: " + type + "\ndata: " + body + "\n\n";
        exchange.getResponseBody().write(frame.getBytes(StandardCharsets.UTF_8));
    }

    private static void chunk(HttpExchange exchange, String text, boolean last) throws IOException {
        var response = JSON.createObjectNode();
        var choice = response.putArray("choices").addObject().put("index", 0);
        choice.putObject("delta").put("content", text);
        if (last) choice.put("finish_reason", "stop");
        String data = "data: " + response + "\n\n" + (last ? "data: [DONE]\n\n" : "");
        exchange.getResponseBody().write(data.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }

    private void exercise(HttpServer server, AgentBuilderApi api, Accounts.Actor actor, Jdbc db,
                          String deployment, OfficialServiceClient official) throws Exception {
        String session = id(), path = "/api/agent-builder/sessions/" + session;
        server.createContext(path, exchange -> {
            try (exchange) {
                var stream = (HttpApi.EventStream) api.handle(exchange, actor).body();
                stream.write(exchange, actor::principal);
            } catch (Exception unexpected) {
                failure.compareAndSet(null, "Builder handler failed: " + unexpected.getClass().getSimpleName());
            }
        });
        var store = new BuilderStore(db);
        var sandboxes = new HashSet<String>();
        var client = HttpClient.newHttpClient();
        for (int round = 0; round < INPUTS.size(); round++) {
            var body = JSON.createObjectNode().put("revision", round).put("input", INPUTS.get(round));
            if (round == 0) body.put("action", "start").put("mode", "smart").put("builderDeploymentId", deployment);
            else body.put("action", "message");
            var request = HttpRequest.newBuilder(URI.create(LOCAL + server.getAddress().getPort() + path))
                    .header("Accept", "text/event-stream").header("Idempotency-Key", id())
                    .header("Content-Type", "application/json").timeout(Duration.ofSeconds(115))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
            var frames = send(client, request, round);
            var done = frames.get(frames.size() - 1);
            var snapshot = done.path("session");
            assertEquals(round + 1, snapshot.path("revision").asInt());
            assertEquals(round + 1, snapshot.path("turns").size());
            assertEquals(NAMES.get(round), snapshot.at("/draft/name").asText());
            var turn = snapshot.path("turns").get(round);
            assertEquals(REPLIES.get(round), turn.path("reply").asText());
            assertEquals("sandbox", turn.path("environment").asText());
            assertEquals("harness", turn.path("runner").asText());
            assertEquals(JSON.createArrayNode(), turn.get("tools"));
            assertEquals(JSON.createArrayNode(), turn.get("scripts"));
            var records = JSON.createArrayNode();
            var steps = new ArrayList<String>();
            for (var frame : frames) {
                if (!"progress".equals(frame.path("type").asText())) continue;
                records.add(frame.get("record"));
                steps.add(frame.at("/record/step").asText());
            }
            assertEquals(List.of("accepted", "catalog", "runtime", "submitted", "model", "reply",
                    "sandbox_closed", "validated"), steps);
            assertEquals(records, turn.get("records"));
            var reopened = store.get(actor.principal(), session);
            assertEquals(snapshot.path("turns"), reopened.path("turns"));
            String sandbox = turn.path("runtimeSessionId").asText();
            assertTrue(sandbox.matches("sbx_[a-f0-9]{32}") && sandboxes.add(sandbox));
            assertEquals("OFFICIAL_RUNTIME_HTTP_404", assertThrows(ConfigurationStore.Failure.class,
                    () -> official.runtimeRequest(actor.principal(), "GET",
                            "/api/sessions/" + sandbox + "/events?after=0", null)).getMessage());
            if (round == 1) {
                assertEquals(List.of(done), send(client, request, -1));
                assertEquals(reopened, store.get(actor.principal(), session));
            }
            assertEquals(round + 1, calls.get());
        }
        try (var c = db.connection()) {
            for (var table : List.of("studio_agent_app_view", "studio_agent_session_view"))
                assertEquals(0, Jdbc.number(Jdbc.one(c, "SELECT COUNT(*) AS n FROM " + table), "n"));
        }
    }

    private List<JsonNode> send(HttpClient client, HttpRequest request, int round) throws Exception {
        var response = client.send(request, HttpResponse.BodyHandlers.ofLines());
        var frames = new ArrayList<JsonNode>();
        var reply = new StringBuilder();
        try (var lines = response.body()) {
            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"));
            for (var it = lines.iterator(); it.hasNext(); ) {
                var line = it.next();
                if (line.isEmpty()) continue;
                assertTrue(line.startsWith("data: ") && !line.contains(modelKey));
                var frame = JSON.readTree(line.substring(6));
                frames.add(frame);
                switch (frame.path("type").asText()) {
                    case "progress", "done" -> {}
                    case "delta" -> {
                        assertTrue(round >= 0, "A replay cannot produce deltas");
                        reply.append(frame.path("text").asText());
                        if (REPLIES.get(round).contentEquals(reply)) previews[round].countDown();
                    }
                    case "error" -> fail(frame.path("error").asText() + " / " + failure.get());
                    default -> fail("Unexpected SSE frame");
                }
            }
        }
        assertNull(failure.get());
        assertFalse(frames.isEmpty());
        assertEquals("done", frames.get(frames.size() - 1).path("type").asText());
        assertEquals(1, frames.stream().filter(f -> "done".equals(f.path("type").asText())).count());
        if (round >= 0) assertEquals(REPLIES.get(round), reply.toString());
        return frames;
    }
}
