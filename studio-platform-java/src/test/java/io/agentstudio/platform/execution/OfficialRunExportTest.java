package io.agentstudio.platform.execution;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.observability.TurnAccess;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

class OfficialRunExportTest {
    private static final WorkspacePrincipal OWNER =
            new WorkspacePrincipal("tenant", "space", "owner");
    private static final String TOKEN = "controlled-observation-transport-key";
    @TempDir Path dir;

    static PlatformConfiguration config(Path dir, int port, WorkspacePrincipal principal)
            throws Exception {
        return config(dir, port, principal, false);
    }

    private static PlatformConfiguration config(Path dir, int port, WorkspacePrincipal principal, boolean turns)
            throws Exception {
        var key =
                Map.of(
                        "tenantId",
                        principal.tenantId(),
                        "workspaceId",
                        principal.workspaceId(),
                        "token",
                        TOKEN);
        Path file = dir.resolve("test-bindings.json");
        ConfigurationStore.JSON.writeValue(file.toFile(), List.of(key));
        var env = new java.util.HashMap<String, String>();
        env.put("STUDIO_OBS_URL", "http://127.0.0.1:" + port);
        env.put("STUDIO_OBS_INGEST_FILE", file.toString());
        env.put("STUDIO_POOL_OBSERVABILITY_THREADS", "1");
        if (turns) env.put("STUDIO_OBS_TURN_SECRET", UUID.randomUUID().toString());
        return new PlatformConfiguration(env);
    }

    private static ArrayNode events(String run, String terminal) {
        var events = ConfigurationStore.JSON.createArrayNode();
        long end = System.currentTimeMillis();
        events.addObject()
                .put("type", "session.run_started")
                .put("seq", "1")
                .putObject("payload")
                .put("run_id", run)
                .put("occurred_at", end - 218);
        events.addObject()
                .put("type", "agent.message")
                .put("seq", "2")
                .putObject("payload")
                .put("text", "confidential");
        events.addObject()
                .put("type", terminal)
                .put("seq", "3")
                .putObject("payload")
                .put("occurred_at", end)
                .put("run_id", run)
                .put("error", "confidential")
                .put("status", "interrupted");
        return events;
    }

    private static ArrayNode gatewayEvents(String run, ApplicationRuntime runner) {
        var raw = ConfigurationStore.JSON.createArrayNode();
        long end = System.currentTimeMillis();
        for (String type : List.of("session.run_started", "agent.output.delta", "agent.message",
                "session.status_idle", "session.run_finished")) {
            int seq = raw.size() + 1;
            var payload = raw.addObject()
                    .put("seq", seq).put("type", type).put("runId", run).put("run_id", run)
                    // The idle event (4) is the terminal evidence. It must not predate exporter startup.
                    .put("occurredAt", Instant.ofEpochMilli(end - Math.max(0, 4 - seq) * 10L).toString())
                    .put("createdAt", end - 1000)
                    .putObject("payload")
                    .put("run_id", run).put("engine", runner.engine)
                    .put("runtime", runner.id).put("isolation", "execution");
            if (seq == 2) payload.put("delta", "private");
            if (seq == 3) payload.put("text", "private answer");
        }
        return raw;
    }

    @Test
    void aDebugTranscriptWithoutDeltasTriggersOneReadOfTheCompleteGatewayWindow() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<JsonNode>();
        server.createContext("/v1/spans", exchange -> {
            try (exchange) {
                requests.add(ConfigurationStore.JSON.readTree(exchange.getRequestBody()));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try {
            var cfg = config(dir, server.getAddress().getPort(), OWNER);
            try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
                var runner = ApplicationRuntime.PI_NATIVE;
                String gateway = "exec_" + UUID.randomUUID().toString().replace("-", "");
                String session = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
                var link = ConfigurationStore.JSON.createObjectNode().put("id", session)
                        .put("officialSessionId", gateway).put("officialRuntimeSessionId", gateway)
                        .put("engine", runner.engine).put("agentId", "controlled").put("configurationRevision", "6");
                var full = gatewayEvents(run, runner);
                ((ObjectNode) full.get(3)).put("occurredAt", Instant.now().toString());
                for (var event : full) ((ObjectNode) event).put("seq", event.path("seq").asInt() + 10);
                var filtered = full.deepCopy();
                filtered.remove(1);
                var cursors = new LinkedBlockingQueue<String>();
                OfficialRunExport.History history = after -> { cursors.add(after); return full; };
                exporter.observeGateway(OWNER, link, filtered, history);
                exporter.observeGateway(OWNER, link, filtered, history);
                var request = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(request);
                assertEquals(OfficialRunExport.traceId(OWNER, session, run), request.at("/spans/0/trace_id").asText());
                assertEquals(session, request.at("/spans/0/session_id").asText());
                assertFalse(request.toString().contains("private"));
                exporter.observeGateway(OWNER, link, filtered, history);
                assertEquals(List.of("10"), List.copyOf(cursors));
            }
            assertTrue(requests.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void gatewayEvidenceRequiresBoundScopeContiguousEventsAndMatchingRuntime() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<JsonNode>();
        server.createContext("/v1/spans", exchange -> {
            try (exchange) {
                requests.add(ConfigurationStore.JSON.readTree(exchange.getRequestBody()));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try {
            var cfg = config(dir, server.getAddress().getPort(), OWNER);
            try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
                for (var runner : List.of(ApplicationRuntime.AGENTSCOPE, ApplicationRuntime.PI_NATIVE,
                        ApplicationRuntime.GOOGLE_ADK)) {
                    String gateway = "exec_" + UUID.randomUUID().toString().replace("-", "");
                    var link = ConfigurationStore.JSON.createObjectNode()
                            .put("id", UUID.randomUUID().toString())
                            .put("officialSessionId", gateway).put("officialRuntimeSessionId", gateway)
                            .put("engine", runner.engine).put("agentId", "controlled")
                            .put("configurationRevision", "6");
                    var denied = gatewayEvents(UUID.randomUUID().toString(), runner);
                    exporter.observe(new WorkspacePrincipal("tenant", "other", "owner"), link, denied);
                    exporter.observe(OWNER, link.deepCopy().put("officialSessionId", "other"), denied);
                    var gap = denied.deepCopy();
                    gap.remove(1); // A filtered transcript cannot prove why the sequence is missing.
                    exporter.observe(OWNER, link, gap);
                    var missing = denied.deepCopy();
                    ((ObjectNode) missing.get(0)).remove("occurredAt");
                    exporter.observe(OWNER, link, missing);
                    for (String field : List.of("engine", "runtime", "isolation", "run_id")) {
                        var mismatch = denied.deepCopy();
                        ((ObjectNode) mismatch.at("/3/payload")).put(field, "other");
                        exporter.observe(OWNER, link, mismatch);
                    }
                    var conflict = denied.deepCopy();
                    ((ObjectNode) conflict.get(0)).put("runId", UUID.randomUUID().toString());
                    exporter.observe(OWNER, link, conflict);
                    String run = UUID.randomUUID().toString();
                    var raw = gatewayEvents(run, runner);
                    var debug = LegacyExecutionProjection.runs(link, link, raw).get(0);
                    assertEquals(30, debug.path("durationMs").asLong());
                    exporter.observe(OWNER, link, raw);
                    exporter.observe(OWNER, link, raw);
                    var body = requests.poll(5, TimeUnit.SECONDS);
                    assertNotNull(body);
                    assertFalse(body.toString().contains("private"));
                    var span = body.at("/spans/0");
                    assertEquals(debug.path("id"), span.path("run_id"));
                    assertEquals(link.path("id"), span.path("session_id"));
                    assertEquals(runner.engine, span.at("/attributes/studio.engine").asText());
                    assertEquals("gateway_run_window", span.at("/attributes/studio.observation_source").asText());
                    assertEquals(30, span.path("end_time_ms").asLong() - span.path("start_time_ms").asLong());
                }
            }
            assertTrue(requests.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static ObjectNode gatewayLink() {
        String gateway = "exec_" + UUID.randomUUID().toString().replace("-", "");
        return ConfigurationStore.JSON.createObjectNode()
                .put("id", UUID.randomUUID().toString())
                .put("officialSessionId", gateway).put("officialRuntimeSessionId", gateway)
                .put("engine", ApplicationRuntime.AGENTSCOPE.engine)
                .put("agentId", "controlled").put("configurationRevision", "6");
    }

    private static ArrayNode turn(String question, String answer, String outcome) {
        String run = UUID.randomUUID().toString();
        var raw = gatewayEvents(run, ApplicationRuntime.AGENTSCOPE);
        var questionEvent = (ObjectNode) raw.get(0).deepCopy();
        questionEvent.put("type", "user.message");
        ((ObjectNode) questionEvent.path("payload")).put("text", question).put("turn_id", run);
        ((ObjectNode) raw.at("/0/payload")).put("turn_id", run);
        ((ObjectNode) raw.at("/2/payload")).put("text", answer).put("reasoning", "private reasoning");
        ((ObjectNode) raw.get(3)).put("type", outcome);
        ((ObjectNode) raw.at("/3/payload")).put("status", "interrupted").put("error", "private error");
        raw.insert(0, questionEvent);
        for (int i = 0; i < raw.size(); i++) ((ObjectNode) raw.get(i)).put("seq", i + 1);
        return raw;
    }

    private record Received(byte[] bytes, List<String> signatures) {
        JsonNode span() throws Exception {
            var spans = ConfigurationStore.JSON.readTree(bytes).path("spans");
            assertEquals(1, spans.size());
            return spans.get(0);
        }
    }

    @Test
    void builderSharesTheValidatedReplyOnlyAndKeepsItsRealRun() {
        var events = turn("需求 13812345678", "private raw proposal", "session.status_idle");
        var window = BuilderObservation.projection(events, "需要接入哪些系统？");
        assertFalse(window.toString().contains("private"));
        var ordered = new java.util.ArrayList<JsonNode>();
        window.forEach(ordered::add);
        var result = ObservedTurn.preview(ConfigurationStore.JSON.createObjectNode(), ordered, ordered.get(1),
                ordered.get(4), true, true);
        assertEquals("需求 [REDACTED]", result.path("query").asText());
        assertEquals("需要接入哪些系统？", result.path("reply").asText());
        var metadata = BuilderObservation.projection(events, null);
        assertFalse(metadata.toString().contains("需求"));
        assertFalse(metadata.toString().contains("private"));
    }

    @Test
    void signsOnlyRedactedDebugTurnsFromTheSameGatewayWindow() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<Received>();
        server.createContext("/v1/spans", exchange -> {
            try (exchange) {
                var signatures = exchange.getRequestHeaders().get("X-Studio-Turn-Signature");
                requests.add(new Received(exchange.getRequestBody().readAllBytes(),
                        signatures == null ? List.of() : List.copyOf(signatures)));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            var cfg = config(dir, port, OWNER, true);
            var access = TurnAccess.from(cfg);
            var link = gatewayLink();
            try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
                var full = turn("第一轮 13812345678", "第一轮回复", "session.status_idle");
                full.addAll(turn("第二轮", "第二轮回复 test@example.com", "session.status_idle"));
                full.addAll(turn("第三轮", "private failure", "session.error"));
                full.addAll(turn("第四轮", "private cancellation", "session.interrupted"));
                var transcript = ConfigurationStore.JSON.createArrayNode();
                for (int i = 0; i < full.size(); i++) {
                    var event = (ObjectNode) full.get(i);
                    event.put("seq", i + 1);
                    if (!"agent.output.delta".equals(event.path("type").asText())) transcript.add(event);
                }
                var cursors = new LinkedBlockingQueue<String>();
                OfficialRunExport.History history = after -> {
                    cursors.add(after);
                    var result = ConfigurationStore.JSON.createArrayNode();
                    for (int i = Integer.parseInt(after); i < full.size(); i++) result.add(full.get(i));
                    return result;
                };
                exporter.observeGateway(OWNER, link, transcript, true, history);
                exporter.observeGateway(OWNER, link, transcript, true, history);
                var expected = List.of("第一轮 [REDACTED]", "第二轮", "第三轮", "第四轮");
                for (int i = 0; i < expected.size(); i++) {
                    var received = requests.poll(5, TimeUnit.SECONDS);
                    assertNotNull(received);
                    assertEquals(List.of(access.signIngest("tenant", "space", received.bytes())), received.signatures());
                    var span = received.span();
                    assertEquals(full.get(i * 6).path("runId"), span.path("run_id"));
                    assertEquals(link.path("id"), span.path("session_id"));
                    var preview = span.path("turn_preview");
                    assertEquals(expected.get(i), preview.path("query").textValue());
                    if (i < 2) assertEquals(i == 0 ? "第一轮回复" : "第二轮回复 [REDACTED]",
                            preview.path("reply").textValue());
                    else assertFalse(preview.has("reply"));
                    assertFalse(span.toString().contains("private"));
                }
                assertEquals(List.of("0", "6", "12", "18"), List.copyOf(cursors));
                // Exercise the actual signed envelope, including the metadata-only children.
                var conversation = turn("新提问", "新回复", "session.status_idle");
                for (String type : List.of("span.model_request_start", "span.model_request_end")) {
                    var call = (ObjectNode) conversation.get(1).deepCopy();
                    call.put("type", type);
                    ((ObjectNode) call.get("payload")).put("request_id", "decision").put("purpose", "route")
                            .putObject("debugDetails").put("request", "private");
                    conversation.insert(type.endsWith("start") ? 2 : 3, call);
                }
                for (int i = 0; i < conversation.size(); i++) ((ObjectNode) conversation.get(i)).put("seq", i + 1);
                exporter.observe(OWNER, link, conversation, true);
                var batch = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(batch);
                assertEquals(List.of(access.signIngest("tenant", "space", batch.bytes())), batch.signatures());
                var spans = ConfigurationStore.JSON.readTree(batch.bytes()).path("spans");
                assertEquals(2, spans.size());
                assertEquals("新提问", spans.at("/0/turn_preview/query").asText());
                assertEquals("新回复", spans.at("/0/turn_preview/reply").asText());
                assertEquals("选择智能体", spans.at("/1/name").asText());
                assertEquals(spans.at("/0/span_id"), spans.at("/1/parent_span_id"));
                assertFalse(spans.toString().contains("private"));
                // Non-debug channels may not opt in through an event, link or the presence of a key.
                exporter.observe(OWNER, link.deepCopy().put("debug", true),
                        turn("private question", "private answer", "session.status_idle"), false);
                var metadata = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(metadata);
                assertTrue(metadata.signatures().isEmpty());
                assertFalse(metadata.span().has("turn_preview"));
            }
            var off = config(dir, port, OWNER);
            try (var exporter = new OfficialRunExport(off, StudioExecutors.from(off))) {
                exporter.observe(OWNER, link, turn("private question", "private answer", "session.status_idle"), true);
                var metadata = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(metadata);
                assertTrue(metadata.signatures().isEmpty());
                assertFalse(metadata.span().has("turn_preview"));
            }
            assertTrue(requests.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static JsonNode preview(ArrayNode events) {
        return ObservedTurn.preview(gatewayLink(), LegacyExecutionProjection.ordered(events),
                events.get(1), events.get(4), true, true);
    }

    @Test
    void combinesOnlyUnambiguousPublicDeltasAndMasksBeforeTruncation() {
        var events = turn("test", "unused", "session.status_idle");
        for (int i = 2; i <= 3; i++) {
            var event = ((ObjectNode) events.get(i)).put("type", "agent.output.delta").put("reply_id", "reply");
            var payload = (ObjectNode) event.get("payload");
            payload.remove(List.of("text", "reasoning"));
            payload.put("reply_id", "reply")
                    .put("delta", i == 2 ? "开头 13812" : "345678 结尾");
        }
        assertEquals("开头 [REDACTED] 结尾", preview(events).path("reply").textValue());
        var reasoning = events.deepCopy();
        ((ObjectNode) reasoning.at("/2/payload")).put("type", "reasoning");
        assertFalse(preview(reasoning).has("reply"));
        ((ObjectNode) events.at("/2/payload")).put("delta", "pass");
        ((ObjectNode) events.at("/3/payload")).put("delta", "word=private");
        assertEquals("[REDACTED]", preview(events).path("reply").textValue());
        ((ObjectNode) events.get(3)).put("reply_id", "other");
        assertFalse(preview(events).has("reply"));
        var bounded = turn("前".repeat(15_997) + "13812345678", "答".repeat(15_998) + "🌲后缀", "session.status_idle");
        var result = preview(bounded);
        assertFalse(result.path("query").asText().contains("138"));
        assertTrue(result.path("query").asText().endsWith("…"));
        assertEquals("答".repeat(15_998) + "…", result.path("reply").textValue());
    }

    @Test
    void dropsUnboundAndPrivateEvidence() {
        for (String field : List.of("runId", "sessionId", "source", "member_key", "parentSessionId")) {
            var raw = turn("private", "private", "session.status_idle");
            ((ObjectNode) raw.get(0)).put(field, "other");
            ((ObjectNode) raw.get(3)).put(field, "other");
            assertTrue(preview(raw).isEmpty(), field);
        }
        var ambiguous = turn("private", "public", "session.status_idle");
        ambiguous.add((JsonNode) ambiguous.get(0).deepCopy());
        assertFalse(preview(ambiguous).has("query"));
        var tools = turn("Authorization: Bearer example", "private", "session.status_idle");
        ((ObjectNode) tools.get(3)).put("type", "tool.result");
        assertEquals("[REDACTED]", preview(tools).path("query").textValue());
        assertFalse(preview(tools).has("reply"));
        var hidden = turn("-----BEGIN " + "PRIVATE KEY-----\nprivate", "<think>private</think>", "session.status_idle");
        assertEquals("[REDACTED]", preview(hidden).path("query").textValue());
        assertFalse(preview(hidden).has("reply"));
        var credentials = preview(turn("我的密码是 private", "验证码为 123456", "session.status_idle"));
        assertEquals("[REDACTED]", credentials.path("query").textValue());
        assertEquals("[REDACTED]", credentials.path("reply").textValue());
    }

    @Test
    void nativeInputRequiresTheCompleteAdmissionAndAReplyCannotBleedIntoTheNextTurn() {
        var link = ConfigurationStore.JSON.createObjectNode().put("officialRuntimeSessionId", "managed");
        var raw = events(UUID.randomUUID().toString(), "session.status_idle");
        var input = raw.insertObject(0).put("type", "user.message");
        input.putObject("payload").put("text", "native input");
        raw.insertObject(1).put("type", "session.status_running").putObject("payload").put("status", "running");
        ((ObjectNode) raw.at("/3/payload")).put("text", "first reply");
        raw.addAll(events(UUID.randomUUID().toString(), "session.status_idle"));
        ((ObjectNode) raw.get(6)).put("type", "agent.child_message");
        for (int i = 0; i < raw.size(); i++) ((ObjectNode) raw.get(i)).put("seq", i + 1).put("sessionId", "managed");
        var ordered = LegacyExecutionProjection.ordered(raw);
        var first = ObservedTurn.preview(link, ordered, raw.get(2), raw.get(4), false, true);
        assertEquals("native input", first.path("query").textValue());
        assertEquals("first reply", first.path("reply").textValue());
        assertTrue(ObservedTurn.preview(link, ordered, raw.get(5), raw.get(7), false, true).isEmpty());
        ((ObjectNode) raw.get(1)).put("type", "other");
        assertFalse(ObservedTurn.preview(link, ordered, raw.get(2), raw.get(4), false, true).has("query"));
    }

    @Test
    void rejectsAmbiguousCredentials() throws Exception {
        var cfg = config(dir, 1, OWNER);
        Path file = Path.of(cfg.required("STUDIO_OBS_INGEST_FILE"));
        var entries = (ArrayNode) ConfigurationStore.JSON.readTree(file.toFile());
        var duplicate = entries.get(0).deepCopy();
        entries.add(duplicate);
        for (String field : List.of("workspaceId", "token")) {
            var changed = entries.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) changed.get(1))
                    .put(field, TOKEN + "2");
            ConfigurationStore.JSON.writeValue(file.toFile(), changed);
            var error =
                    assertThrows(
                            IllegalArgumentException.class,
                            () -> new OfficialRunExport(cfg, StudioExecutors.from(cfg)));
            assertFalse(error.getMessage().contains(TOKEN));
        }
    }

    @Test
    void shutdownDrainsTheLastAcceptedWindow() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<JsonNode>();
        server.createContext(
                "/v1/spans",
                exchange -> {
                    try (exchange) {
                        requests.add(ConfigurationStore.JSON.readTree(exchange.getRequestBody()));
                        exchange.sendResponseHeaders(200, -1);
                    }
                });
        server.start();
        try {
            var cfg = config(dir, server.getAddress().getPort(), OWNER);
            String run = UUID.randomUUID().toString();
            var link =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("id", UUID.randomUUID().toString())
                            .put("engine", "agentscope-service-java-2.0.5")
                            .put("agentId", "agent-1")
                            .put("configurationRevision", "7");
            try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
                exporter.observe(OWNER, link, events(run, "session.status_idle"));
            }
            assertEquals(1, requests.size());
            assertEquals(run, requests.remove().at("/spans/0/run_id").asText());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void exportsOnlyOwnedUnambiguousTerminalEvidenceAndDoesNotRetryOnFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new LinkedBlockingQueue<JsonNode>();
        server.createContext(
                "/v1/spans",
                x -> {
                    try (x) {
                        var headers = x.getRequestHeaders();
                        if ("POST".equals(x.getRequestMethod())
                                && ("Bearer " + TOKEN).equals(headers.getFirst("Authorization"))
                                && OWNER.tenantId()
                                        .equals(headers.getFirst("X-Studio-Expected-Tenant"))
                                && OWNER.workspaceId()
                                        .equals(headers.getFirst("X-Studio-Expected-Workspace"))) {
                            requests.add(ConfigurationStore.JSON.readTree(x.getRequestBody()));
                        }
                        x.sendResponseHeaders(503, -1);
                    }
                });
        server.start();
        var link =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", UUID.randomUUID().toString())
                        .put("engine", "agentscope-service-java-2.0.5")
                        .put("agentId", "agent-1")
                        .put("configurationRevision", "7");
        var cfg = config(dir, server.getAddress().getPort(), OWNER);
        try (var exporter = new OfficialRunExport(cfg, StudioExecutors.from(cfg))) {
            String excluded = UUID.randomUUID().toString();
            var raw = events(excluded, "session.status_idle");
            exporter.observe(new WorkspacePrincipal("tenant", "other", "owner"), link, raw);
            exporter.observe(new WorkspacePrincipal("other", "space", "owner"), link, raw);
            exporter.observe(OWNER, link.deepCopy().put("engine", "another"), raw);
            exporter.observe(OWNER, link, events(excluded, "session.status_terminated"));
            exporter.observe(OWNER, link, events(excluded, "session.requires_action"));
            var partial = raw.deepCopy();
            partial.remove(1);
            exporter.observe(OWNER, link, partial);
            var duplicate = raw.deepCopy().add(raw.get(0));
            exporter.observe(OWNER, link, duplicate);
            for (var field : List.of("source", "member_instance_id", "run_id")) {
                var child = raw.deepCopy();
                ((com.fasterxml.jackson.databind.node.ObjectNode) child.at("/2/payload"))
                        .put(field, "other");
                exporter.observe(OWNER, link, child);
            }
            var missing = raw.deepCopy();
            ((com.fasterxml.jackson.databind.node.ObjectNode) missing.at("/0/payload"))
                    .remove("occurred_at");
            exporter.observe(OWNER, link, missing);
            for (String terminal :
                    List.of("session.status_idle", "session.error", "session.interrupted")) {
                String run = UUID.randomUUID().toString();
                var current = events(run, terminal);
                exporter.observe(OWNER, link, current);
                JsonNode request = requests.poll(5, TimeUnit.SECONDS);
                assertNotNull(request);
                assertFalse(request.toString().contains("confidential"));
                assertEquals(1, request.path("spans").size());
                var span = request.at("/spans/0");
                assertEquals(run, span.path("run_id").asText());
                assertEquals(
                        218,
                        span.path("end_time_ms").asLong() - span.path("start_time_ms").asLong());
                assertEquals("7", span.at("/attributes/studio.configuration_revision").asText());
                String expected =
                        switch (terminal) {
                            case "session.status_idle" -> "ok";
                            case "session.error" -> "error";
                            default -> "unset";
                        };
                assertEquals(expected, span.path("status").asText());
                for (int n = 0; n < 3; ++n) exporter.observe(OWNER, link, current);
            }
            assertNull(requests.poll(100, TimeUnit.MILLISECONDS));
        } finally {
            server.stop(0);
        }
    }
}
