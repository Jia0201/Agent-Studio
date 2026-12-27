package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.node;
import static io.agentstudio.platform.persistence.Jdbc.update;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled runtime and in-memory database behind the actual published HTTP route. */
class ExternalAgentStreamTest {
    private final PublishedChannelsApiTest channel = new PublishedChannelsApiTest();

    @BeforeEach
    void start(@TempDir Path pins) throws Exception {
        channel.pins = pins;
        channel.setup();
    }

    @AfterEach
    void stop() {
        channel.close();
    }

    private HttpResponse<String> post(String key, String body) throws Exception {
        return channel.post(channel.url(), "Bearer " + channel.key, key,
                ConfigurationStore.JSON.readTree(body));
    }

    @Test
    void publicStreamConsumesTheSubmissionSocketWithoutEventQueries() throws Exception {
        var f = channel.f;
        try (var gateway = new ExperienceGatewayFixture()) {
            gateway.start();
            var links = new ExecutionLinks(f.db.source, f.store,
                    f.compiler, gateway.client());
            var published = new PublishedExecution(f.store, f.resources, links, f.publications);
            var accounts = new Accounts(f.db, true);
            var api = new WorkbenchFixture(accounts, f.resources, Set.of("http://127.0.0.1:5180"), false);
            api.externalAgents = new ExternalAgentApi(f.resources, published, 5000);
            channel.platform.close();
            channel.platform = new PlatformServer(0, f.store, Map.of(), links, api.build());
            channel.platform.start();
            channel.base = "http://127.0.0.1:" + channel.platform.port();
            var request = HttpRequest.newBuilder(URI.create(channel.url()))
                    .header("Authorization", "Bearer " + channel.key)
                    .header("Idempotency-Key", "push-once")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"input\":\"hello\"}")).build();
            var response = channel.client.send(request, HttpResponse.BodyHandlers.ofLines());
            try (var lines = response.body()) {
                assertEquals(200, response.statusCode(), () -> lines.findFirst().orElse("") + " requests=" + gateway.requests.get());
                var kinds = new java.util.ArrayList<String>();
                for (var it = lines.iterator(); it.hasNext();) {
                    String line = it.next();
                    assertFalse(line.contains("PRIVATE_RECEIPT"));
                    if (!line.startsWith("event:")) continue;
                    String kind = line.substring(6).strip();
                    kinds.add(kind);
                    if ("run.started".equals(kind)) {
                        String runtime = gateway.events.keySet().iterator().next();
                        String run = gateway.events.get(runtime).get(1).at("/payload/run_id").asText();
                        gateway.push(runtime, "agent.output.delta",
                                Map.of("delta", "he", "run_id", run, "reply_id", "reply"));
                        gateway.push(runtime, "agent.message", Map.of("text", "hello", "run_id", run));
                        gateway.push(runtime, "session.status_idle", Map.of("run_id", run));
                    }
                }
                assertEquals(List.of("run.accepted", "run.started", "message.delta", "message.completed",
                        "run.completed"), kinds.stream().filter(k -> !"run.progress".equals(k)).toList());
            }
            assertEquals(1, gateway.turns.get());
            assertEquals(0, gateway.httpTurns.get());
            assertEquals(0, gateway.subscriptions.get());
            assertTrue(gateway.eventQueries.isEmpty());
        }
    }

    private ArrayNode events(String session) throws Exception {
        var f = channel.f;
        String official = f.execution.session(f.actor.principal(), session)
                .path("officialSessionId").asText();
        return f.events.get(official);
    }

    private static void append(ArrayNode events, String type, Map<String, ?> payload) {
        events.add(node(Map.of("type", type, "seq", events.size() + 1, "payload", payload)));
    }

    @Test
    void approvalRequiresTheSameApiKeyAndBoundSessionAndExposesOnlyTicketMetadata() throws Exception {
        String session = UUID.randomUUID().toString(), runId = UUID.randomUUID().toString();
        var payload = JSON.createObjectNode().put("approvalId",UUID.randomUUID().toString()).put("decision","approve");
        String path = channel.url() + "/approval/" + session + "/" + runId;
        assertEquals(404, channel.post(path, "Bearer " + channel.key, "approve1", payload).statusCode());
        assertTrue(Set.of(401,403).contains(channel.post(path,"Bearer invalid","approve2",payload).statusCode()));
        var run = JSON.createObjectNode().put("status","waiting_tool_confirmation");
        run.putArray("toolConfirmations").addObject().put("canDecide",true).put("toolName","studio_java")
                .put("id",payload.get("approvalId").asText()).put("expiresAt",Instant.now().plusSeconds(30).toString())
                .put("inputSha256","a".repeat(64)).put("code","private-source");
        var safe = JSON.createObjectNode();
        ScriptDecisions.project(run,safe);
        assertEquals("java", safe.at("/scriptApproval/language").asText());
        assertFalse(safe.toString().contains("private-source"));
    }

    @Test
    void streamAndCursorsAreStrictBeforeDispatch() throws Exception {
        for (String value : List.of("null", "0", "1", "\"false\"", "[]", "{}")) {
            var response = post("bad", "{\"input\":\"hello\",\"stream\":" + value + "}");
            assertEquals(400, response.statusCode());
            assertTrue(response.body().contains("INVALID_STREAM"));
        }
        for (String value : List.of("null", "-1", "0.5", "false", "\"+3\"", "\"1234567890123456789\"")) {
            var response = post("bad", "{\"input\":\"hello\",\"stream\":false,\"after\":" + value + "}");
            assertEquals(400, response.statusCode());
            assertTrue(response.body().contains("INVALID_EVENT_CURSOR"));
        }
        assertEquals(400, post("bad", "{\"input\":\"hello\",\"stream\":false,\"extra\":1}").statusCode());
        assertTrue(channel.external.connections.isEmpty());
        assertEquals(0, channel.f.turns.get());
    }

    @Test
    void pendingJsonCanResumeOverEitherTransportWithoutAnotherTurn() throws Exception {
        String request = "{\"input\":\"hello\",\"stream\":false}";
        var pending = post("once", request);
        assertEquals(202, pending.statusCode(), pending.body());
        assertTrue(pending.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        assertEquals("no-store", pending.headers().firstValue("Cache-Control").orElseThrow());
        JsonNode accepted = ConfigurationStore.JSON.readTree(pending.body());
        assertEquals("pending", accepted.path("status").asText());
        assertEquals("RUN_PENDING", accepted.path("code").asText());
        assertFalse(accepted.has("text"));
        String session = accepted.path("sessionId").asText();
        var events = events(session);
        append(events, "agent.tool_use", Map.of("name", "private_tool", "input", "hidden"));
        append(events, "agent.message", Map.of("text", "Controlled reply", "trace", "hidden"));
        append(events, "session.status_idle", Map.of());
        var success = post("once", "{\"input\":\"hello\",\"stream\":false,\"after\":1}");
        assertEquals(200, success.statusCode(), success.body());
        var result = ConfigurationStore.JSON.readTree(success.body());
        assertEquals("succeeded", result.path("status").asText());
        assertEquals(session, result.path("sessionId").asText());
        assertEquals(events.get(1).at("/payload/run_id"), result.get("runId"));
        assertEquals(Integer.toString(events.size()), result.path("nextCursor").asText());
        assertEquals("Controlled reply", result.path("text").asText());
        for (String field : List.of("hidden", "private_tool", "officialEvent", "receipt", "input"))
            assertFalse(success.body().contains(field));

        var sse = post("once", "{\"input\":\"hello\",\"stream\":true}");
        assertEquals(200, sse.statusCode(), sse.body());
        assertTrue(sse.body().contains("event: run.completed"));
        assertTrue(sse.body().contains("event: message.completed"));
        var resume = HttpRequest.newBuilder(URI.create(channel.url()))
                .header("Authorization", "Bearer " + channel.key)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "once")
                .header("Last-Event-ID", Integer.toString(events.size()))
                .POST(HttpRequest.BodyPublishers.ofString("{\"input\":\"hello\",\"after\":\"0\"}"))
                .build();
        var resumed = channel.client.send(resume, HttpResponse.BodyHandlers.ofString());
        assertTrue(resumed.body().contains("event: run.completed"));
        assertFalse(resumed.body().contains("event: message.completed"));
        assertEquals(409, post("once", "{\"input\":\"different\",\"stream\":false}").statusCode());
        assertEquals(1, channel.f.turns.get());
        assertEquals(0, channel.f.cancelled.get());
        assertTrue(channel.external.connections.isEmpty());
    }

    @Test
    void unsuccessfulTerminalResultsHideErrorsAndPartialOutput() throws Exception {
        var f = channel.f;
        var access = channel.external.authenticate("Bearer " + channel.key, f.actor.spaceId(), f.app);
        for (var entry : Map.of("failed", "session.error", "cancelled", "session.interrupted",
                "unknown", "session.status_terminated").entrySet()) {
            String status = entry.getKey();
            var sent = channel.external.send(access, f.app, status, node(Map.of("input", "hello")));
            var raw = events(sent.path("sessionId").asText());
            append(raw, "agent.message", Map.of("text", "partial"));
            append(raw, entry.getValue(), Map.of("status", "interrupted",
                    "error", Map.of("message", "hidden")));
            var response = post(status, "{\"input\":\"hello\",\"stream\":false}");
            assertEquals(200, response.statusCode(), response.body());
            var result = ConfigurationStore.JSON.readTree(response.body());
            assertEquals(status, result.path("status").asText());
            assertEquals("RUN_" + status.toUpperCase(java.util.Locale.ROOT), result.path("code").asText());
            assertFalse(result.has("text"));
            assertFalse(response.body().contains("hidden"));
            assertFalse(response.body().contains("partial"));
        }
        assertEquals(3, f.turns.get());
    }

    @Test
    void timeoutIsNotSuccessfulAndFilesOnlyExposeAllowlistedMetadata() {
        var file = Map.of("id", "f1", "name", "report.txt", "size", 0, "sha256", "abc");
        ObjectNode rawFile = node(file).deepCopy();
        rawFile.put("storageKey", "private");
        var raw = node(Map.of("result", Map.of("text", "partial"), "status", "timed_out",
                "attachments", List.of(rawFile), "generatedFiles", List.of(rawFile)));
        var result = ExternalAgentApi.terminal("session", "run", raw);
        assertEquals("RUN_TIMED_OUT", result.path("code").asText());
        assertFalse(result.has("text"));
        assertEquals(node(file), result.at("/attachments/0"));
        assertEquals(node(file), result.at("/generatedFiles/0"));
    }

    @Test
    void unknownDispatchDoesNotRetryWhenSwitchingTransport() throws Exception {
        var first = post("lost", "{\"input\":\"unknown\",\"stream\":false}");
        assertEquals(409, first.statusCode());
        assertTrue(first.body().contains("DELIVERY_RESULT_UNKNOWN"));
        int turns = channel.f.turns.get();
        assertEquals(409, post("lost", "{\"input\":\"unknown\"}").statusCode());
        assertEquals(turns, channel.f.turns.get());
        assertTrue(channel.external.connections.isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
        "agentscope,harness,agentscope-service-java-2.0.5",
        "pi,pi,pi-coding-agent-1.10.0",
        "google-adk,google-adk,google-adk-java-1.16.0"
    })
    void publishedCsvExampleReachesExecutionAndReplaysWithoutAnotherUploadOrTurn(
            String id, String runner, String engine) throws Exception {
        var examples = JSON.readTree(Files.readString(Path.of("../studio-contracts/fixtures/external-agent-v1.json")));
        var request = (ObjectNode) examples.at("/request/valid").findParents("attachments").stream()
                .filter(item -> item.at("/attachments/0/name").asText().equals("orders.csv"))
                .findFirst().orElseThrow();
        assertTrue(request.path("stream").isBoolean() && !request.path("stream").booleanValue());
        var blobs = new ConcurrentHashMap<String, byte[]>();
        var writes = new AtomicInteger();
        var files = new SessionFiles(channel.f.resources, new SkillPackagesApi.Blobs() {
            public void put(String key, byte[] bytes) {
                writes.incrementAndGet();
                blobs.put(key, bytes);
            }
            public byte[] get(String key) {
                return blobs.get(key);
            }
        }, false);
        installCsvChannel(files, "csv-example", id, runner, engine);
        var response = post("csv-example", request.toString());
        assertEquals(200, response.statusCode(), response.body());
        var result = JSON.readTree(response.body());
        assertEquals("succeeded", result.path("status").asText());
        assertEquals("合计 0", result.path("text").asText());
        String csv = "orderId,amount\nA001,0\n";
        assertEquals("orders.csv", result.at("/attachments/0/name").asText());
        assertEquals(hash(csv), result.at("/attachments/0/sha256").asText());
        assertFalse(response.body().contains("contentBase64"));
        assertFalse(response.body().contains(request.at("/attachments/0/contentBase64").asText()));
        assertFalse(new String(blobs.values().iterator().next(), UTF_8)
                .contains(request.at("/attachments/0/contentBase64").asText()));
        var download = HttpRequest.newBuilder(URI.create(channel.url() + "/agent-session-files/"
                + result.path("sessionId").asText() + "/" + result.path("runId").asText() + "/"
                + result.at("/attachments/0/id").asText())).header("Authorization", "Bearer " + channel.key).GET();
        var downloaded = channel.client.send(download.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, downloaded.statusCode());
        assertEquals(csv, downloaded.body());

        var resume = request.deepCopy().put("stream", true).put("after", result.path("nextCursor").asText());
        var sse = post("csv-example", resume.toString());
        assertEquals(200, sse.statusCode());
        assertTrue(sse.body().contains("event: run.completed"));
        assertTrue(sse.body().contains(result.path("runId").asText()));
        assertFalse(sse.body().contains("event: message.completed"));
        assertFalse(sse.body().contains("contentBase64"));
        ((ObjectNode) resume.at("/attachments/0")).put("contentBase64", "YQoxCg==");
        assertEquals(409, post("csv-example", resume.toString()).statusCode());
        assertEquals(1, channel.f.turns.get());
        assertEquals(1, writes.get());
    }

    /** Seed only an empty scoped session. Upload, encrypted object storage and dispatch are real. */
    private void installCsvChannel(SessionFiles files, String key, String id, String runner, String engine)
            throws Exception {
        var f = channel.f;
        var owner = f.actor.principal();
        f.store.save(owner, f.app, 1L, "save-" + id, ((ObjectNode) f.definition(id)).put("runtime", id));
        f.publications = new AgentPublications(f.store, f.resources,
                (p, s) -> ((ObjectNode) AgentPublicationsTest.receipt(s)).put("engine", engine));
        f.publish(2, 1);
        var access = channel.external.authenticate("Bearer " + channel.key, f.actor.spaceId(), f.app);
        String request = hash("external:" + access.keyId() + ":" + f.app + ":" + key);
        String sessionKey = hash("published:" + f.app + ":" + request);
        String session = UUID.nameUUIDFromBytes(String.join("/", owner.tenantId(), owner.workspaceId(),
                owner.userId(), sessionKey).getBytes(UTF_8)).toString();
        String runtime = "exec_" + UUID.randomUUID().toString().replace("-", "");
        f.db.tx(c -> update(c, """
                INSERT INTO studio_agent_session_view (tenant_id, workspace_id, user_id, session_id,
                    agent_id, configuration_revision, engine, created_at, official_session_id,
                    official_agent_id, official_chat_id, official_runtime_session_id)
                VALUES (?,?,?,?,?,2,?,?,?,'controlled','csv-chat',?)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), session, f.app, engine,
                Instant.now().toString(), runtime, runtime));

        String prefix = "/internal/isolated/api/";
        var events = JSON.createArrayNode();
        f.server.createContext(prefix + "v1/runtimes", x -> reply(x, 200, node(Map.of(
                "sessionIsolation", "execution", "runtimes", List.of(Map.of("id", id,
                "runner", runner, "engineId", engine, "available", true, "enabled", true,
                "capabilities", List.of("execution-isolation")))))));
        f.server.createContext(prefix + "v1/sessions/" + runtime + "/cursor", x -> reply(x, 200,
                node(Map.of("sessionId", runtime, "lastSequence", Integer.toString(events.size())))));
        f.server.createContext(prefix + "sessions/" + runtime + "/events", x -> reply(x, 200, events));
        f.server.createContext(prefix + "v1/chats/csv-chat/turns", x -> {
            f.turns.incrementAndGet();
            JsonNode turn = JSON.readTree(x.getRequestBody());
            String run = turn.at("/fileContext/runId").asText();
            ArrayNode inputs;
            try {
                inputs = files.inputs(owner, runtime, run);
            } catch (Exception error) {
                reply(x, 500, JSON.createObjectNode());
                return;
            }
            String csv = new String(Base64.getDecoder().decode(inputs.at("/0/contentBase64").asText()), UTF_8);
            int amount = csv.lines().skip(1).mapToInt(row -> Integer.parseInt(row.split(",")[1])).sum();
            var metadata = turn.at("/fileContext/attachments");
            if (metadata.findValue("contentBase64") != null
                    || !metadata.at("/0/id").equals(inputs.at("/0/id"))) {
                reply(x, 400, JSON.createObjectNode());
                return;
            }
            int inputEventSeq = events.size() + 1;
            append(events, "user.message", Map.of("text", turn.path("message"), "run_id", run,
                    "isolation", "execution", "attachments", metadata));
            append(events, "session.run_started", Map.of("run_id", run));
            append(events, "agent.message", Map.of("text", "合计 " + amount));
            append(events, "session.status_idle", Map.of());
            reply(x, 202, node(Map.of("accepted", true, "chatId", "csv-chat", "runId", run,
                    "engine", engine, "runtime", id, "isolation", "execution", "inputEventSeq", inputEventSeq,
                    "sessionId", runtime, "runtimeSessionId", runtime)));
        });

        var base = URI.create("http://127.0.0.1:" + f.server.getAddress().getPort());
        var scope = node(List.of(Map.of("tenantId", owner.tenantId(), "workspaceId", owner.workspaceId(),
                "userId", owner.userId(), "officialTenant", "default", "officialNamespace", "csv-test")));
        var service = new OfficialServiceClient(base, "test", scope, 1, new ServiceOrigins(Map.of()))
                .runtime(base, UUID.randomUUID().toString());
        var links = new ExecutionLinks(f.db.source, f.store, new DefinitionCompiler(JSON.createObjectNode(),
                f.resources), service);
        links.sessionFiles(files);
        var published = new PublishedExecution(f.store, f.resources, links, f.publications);
        var accounts = new Accounts(f.db, true);
        var api = new WorkbenchFixture(accounts, f.resources, Set.of("http://127.0.0.1:5180"), false);
        api.externalAgents = new ExternalAgentApi(f.resources, published, 1000);
        channel.platform.close();
        channel.platform = new PlatformServer(0, f.store, Map.of(), links, api.build());
        channel.platform.start();
        channel.base = "http://127.0.0.1:" + channel.platform.port();
    }

    private static void reply(HttpExchange exchange, int status, JsonNode body) throws IOException {
        try (exchange) {
            byte[] bytes = JSON.writeValueAsBytes(body);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
