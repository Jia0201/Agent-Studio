package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.compilation.CompiledTeamDefinition;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.SkillScripts;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

class ExecutionRoutingTest {
    @TempDir Path directory;
    private static final WorkspacePrincipal OWNER = new WorkspacePrincipal("tenant-a", "space-a", "user-a");

    private OfficialServiceClient client(URI endpoint, SessionMode mode) {
        return new OfficialServiceClient(endpoint, "a".repeat(32), JSON.createArrayNode(), 20,
                new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode.setting)))
                .runtime(endpoint, "b".repeat(32)).dynamicScopes("default");
    }

    @Test
    void routingContract() throws Exception {
        var endpoint = URI.create("http://127.0.0.1:18110");
        var nativeService = client(endpoint, SessionMode.OFF);
        var cases = JSON.readTree(Path.of("../studio-contracts/fixtures/execution-routing-v1.json").toFile());
        for (var sample : cases) {
            var mode = SessionMode.valueOf(sample.get("mode").asText().toUpperCase(java.util.Locale.ROOT));
            var routing = new ExecutionRouting(client(endpoint, mode));
            if (mode == SessionMode.EXECUTION && sample.path("nativeAvailable").asBoolean(true))
                routing.configure(nativeService);
            var def = JSON.createObjectNode();
            var members = def.putArray("members");
            for (int i = 0; i < sample.get("members").asInt(); i++) members.addObject().put("key", "m" + i);
            var policy = def.putObject("execution").put("collaboration", sample.path("collaboration").asText("single"));
            if ("supervisor".equals(policy.path("collaboration").asText()))
                def.putObject("presentation").put("kind", "multi");
            if (sample.path("memory").asBoolean()) ((ObjectNode) members.get(0)).putArray("memoryBindings").add("pin");
            if (sample.path("plan").asBoolean()) policy.put("mode", "plan");
            if (sample.has("tokens")) policy.set("maxTokens", sample.get("tokens"));
            String actual;
            try {
                var selected = routing.select(def);
                actual = selected == nativeService ? "managed" : selected.scoped() ? "gateway" : "direct";
            } catch (ConfigurationStore.Failure failure) {
                actual = failure.getMessage();
            }
            assertEquals(sample.get("expected").asText(), actual, sample::toString);
        }
        var routing = new ExecutionRouting(client(endpoint, SessionMode.EXECUTION));
        routing.configure(nativeService);
        var script = JSON.createObjectNode();
        script.putObject("definitionFiles").put(SkillScripts.FILE, "[]");
        assertEquals("AGENTSCOPE_NATIVE_SCRIPT_UNSUPPORTED", assertThrows(ConfigurationStore.Failure.class,
                () -> routing.checkCompiled(nativeService, script)).getMessage());
        for (var runtime : List.of("pi", "google-adk")) {
            var def = JSON.createObjectNode().put("runtime", runtime);
            def.putArray("members").addObject();
            def.putObject("execution").put("mode", "plan");
            assertEquals("SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY",
                    assertThrows(ConfigurationStore.Failure.class, () -> routing.select(def)).getMessage());
        }
    }

    @Test
    void onlyTheSelectedSdkCanConsumeCompactionOptions() throws Exception {
        var def = definition(false);
        var execution = (ObjectNode) def.get("execution");
        execution.put("collaboration", "single");
        var harness = execution.putObject("harnessCompaction").put("triggerMessages", 0);
        assertFalse(ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.OFF));
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.REQUIRED));
        execution.put("mode", "plan");
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        execution.put("mode", "react");
        harness.put("triggerMessages", 15);
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        harness.put("triggerMessages", 24);
        def.put("runtime", "google-adk");
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        execution.remove("harnessCompaction");
        var adk = execution.putObject("adkCompaction").put("compactionInterval", 4).put("overlapSize", 4);
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        adk.put("overlapSize", 0);
        assertFalse(ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        execution.remove("adkCompaction");
        def.put("runtime", "pi");
        var pi = execution.putObject("piCompaction").put("reserveTokens", 65535).put("keepRecentTokens", 1);
        assertThrows(ConfigurationStore.Failure.class, () -> ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        pi.put("keepRecentTokens", 0);
        assertFalse(ExecutionRouting.needsManaged(def, SessionMode.EXECUTION));
        assertEquals(ApplicationRuntime.PI_NATIVE, ApplicationRuntime.from(def, SessionMode.EXECUTION));
        assertEquals(ApplicationRuntime.PI, ApplicationRuntime.from(def, SessionMode.OFF));
        assertNotEquals(ApplicationRuntime.PI, ApplicationRuntime.byEngine(ApplicationRuntime.PI_NATIVE.engine));
    }

    private static ObjectNode definition(boolean team) throws Exception {
        var def = (ObjectNode) JSON.readTree(ConfigurationApiTest.DEFINITION);
        def.put("name", "业务数据分析助手");
        var main = (ObjectNode) def.at("/members/0");
        main.putObject("model").put("id", "controlled").put("revision", "1");
        main.put("systemPrompt", "分析业务数据");
        if (team) {
            def.withArray("members").add(main.deepCopy().put("key", "analyst").put("name", "分析员"));
            main.putArray("allowTargets").add("analyst");
        }
        def.putObject("limits").put("maxIterations", 8).put("timeoutMs", 120000);
        def.putObject("execution").put("mode", "react").put("collaboration", "supervisor").put("leader", "")
                .put("replan", false).put("showProgress", true).put("shareProgress", true)
                .put("discussion", false).put("review", false).put("reassign", false)
                .put("maxIterations", 8).put("timeoutSeconds", "").put("maxTokens", "")
                .put("steps", 8).put("replans", 0).put("parallelism", 1).put("rounds", 2);
        return def;
    }

    private DefinitionCompiler compiler() throws Exception {
        return CompilerFixture.create(JSON.readTree("""
                {"environmentId":"env-test","vaultIds":[],"models":[{"id":"controlled","revision":"1",
                 "tenantId":"tenant-a","workspaceId":"space-a","configuration":{"baseUrl":"http://127.0.0.1:18107/v1",
                 "modelName":"controlled-model","credentialRef":"CONTROLLED_MODEL_KEY"}}],"mcpBindings":[]}
                """), directory).fixedTeams(true);
    }

    private JdbcDataSource database() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = db.getConnection()) {
            ProjectionFixture.install(connection);
        }
        return db;
    }

    @Test
    void nativeReplyPreviewRequiresAnOwnedDebugOrCurrentWorkbenchRelease() throws Exception {
        var db = database();
        var store = new ConfigurationStore(db);
        var saved = store.save(OWNER, null, null, "team", definition(true));
        String team = saved.get("id").asText(), release = UUID.randomUUID().toString();
        try (var gateway = new Transport(true); var service = new Transport(false)) {
            var links = new ExecutionLinks(db, store, compiler(), client(gateway.endpoint(), SessionMode.EXECUTION))
                    .nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            var unmarked = links.createSession(OWNER, team, 1, "other");
            assertFalse(links.projectionPage(OWNER, unmarked, true).replyAllowed());
            var personal = links.createDebugSession(OWNER, team, 1, "personal", null);
            assertTrue(links.projectionPage(OWNER, personal, true).preview().has("text"));
            assertTrue(links.runtimeEvents(OWNER, personal.get("id").asText(), "0").isArray());
            var plaza = links.createPlazaSession(OWNER, team, 1, "web", release);
            assertFalse(links.projectionPage(OWNER, plaza, true).replyAllowed());
            new Jdbc(db, store.schema()).tx(c -> {
                Jdbc.update(c, """
                        INSERT INTO studio_agent_release_view (id,tenant_id,space_id,user_id,agent_id,version_number,
                            configuration_revision,configuration_hash,application_version_id,load_receipt_json,created_at)
                        VALUES (?,'tenant-a','space-a','user-a',?,1,1,?,?,?,1)
                        """, release, team, saved.get("contentSha256").asText(), release, Jdbc.document(c, "{}"));
                Jdbc.update(c, """
                        INSERT INTO studio_agent_deployment_view (id,tenant_id,space_id,user_id,agent_id,revision,
                            release_id,updated_at) VALUES (?,'tenant-a','space-a','user-a',?,1,?,1)
                        """, UUID.randomUUID().toString(), team, release);
                return null;
            });
            assertFalse(links.projectionPage(OWNER, plaza, false).replyAllowed());
            var current = links.projectionPage(OWNER, plaza, true);
            assertTrue(current.replyAllowed());
            assertTrue(current.events().isEmpty());
            assertEquals("正在生成", current.preview().path("text").textValue());
            assertTrue(gateway.calls.isEmpty());
        }
    }

    @Test
    void singleSupervisorStaysOnGatewayAndRealTeamResumesOnlyOnBoundService() throws Exception {
        var db = database();
        var store = new ConfigurationStore(db);
        var compiler = compiler();
        var single = store.save(OWNER, null, null, "single", definition(false)).path("id").asText();
        var team = store.save(OWNER, null, null, "team", definition(true)).path("id").asText();
        try (var gateway = new Transport(true); var service = new Transport(false)) {
            var primary = client(gateway.endpoint(), SessionMode.EXECUTION);
            var links = new ExecutionLinks(db, store, compiler, primary);
            assertEquals("AGENTSCOPE_NATIVE_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> links.createSession(OWNER, team, 1, "create")).getMessage());
            assertTrue(gateway.calls.isEmpty());
            links.nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            var solo = links.createSession(OWNER, single, 1, "solo");
            assertTrue(solo.path("officialSessionId").asText().startsWith("exec_"));
            String prompt = "介绍一下你的核心能力与适用场景";
            var sent = links.send(OWNER, solo.get("id").asText(), "turn", prompt);
            assertEquals("27", sent.at("/studio/beforeSequence").asText());
            assertTrue(gateway.calls.stream().noneMatch(path -> path.endsWith("/events")));
            assertEquals(1, gateway.turns.size());
            assertTrue(service.calls.isEmpty());
            int before = gateway.calls.size();
            var session = links.createSession(OWNER, team, 1, "create");
            assertEquals("managed", session.path("runner").asText());
            assertTrue(service.files.contains(CompiledTeamDefinition.FILE));
            String id = session.get("id").asText();
            var resumed = new ExecutionLinks(db, store, compiler, primary)
                    .nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            assertEquals(session, resumed.createSession(OWNER, team, 1, "create"));
            assertEquals("AGENTSCOPE_NATIVE_FILES_UNSUPPORTED", assertThrows(ConfigurationStore.Failure.class,
                    () -> resumed.send(OWNER, id, "turn", prompt, JSON.createArrayNode().add("attachment"))).getMessage());
            var receipt = resumed.send(OWNER, id, "turn", prompt, JSON.createArrayNode());
            assertEquals(receipt, resumed.send(OWNER, id, "turn", prompt));
            assertEquals(1, service.turns.size());
            assertEquals(JSON.createObjectNode().put("message", prompt), service.turns.get(0));
            resumed.events(OWNER, id, "0");
            resumed.cancel(OWNER, id, "run");
            assertTrue(service.calls.contains("GET /api/v1/sessions/control/events"));
            assertTrue(service.calls.contains("POST /api/sessions/worker/events"));
            assertThrows(ConfigurationStore.Failure.class, () -> resumed.closeSandbox(OWNER, id));
            for (var mode : List.of(SessionMode.REQUIRED, SessionMode.OFF)) {
                var other = new ExecutionLinks(db, store, compiler, client(service.endpoint(), mode));
                assertEquals("SANDBOX_SESSION_MODE_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                        () -> other.session(OWNER, id)).getMessage());
            }
            var changed = new ExecutionLinks(db, store, compiler, primary)
                    .nativeAgentScope(client(gateway.endpoint(), SessionMode.OFF));
            assertEquals("SANDBOX_SESSION_MODE_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                    () -> changed.send(OWNER, id, "different", prompt)).getMessage());
            var disconnected = new ExecutionLinks(db, store, compiler, primary);
            assertEquals("AGENTSCOPE_NATIVE_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> disconnected.session(OWNER, id)).getMessage());
            var legacy = new ExecutionLinks(db, store, compiler, client(service.endpoint(), SessionMode.OFF));
            var original = legacy.createSession(OWNER, team, 1, "legacy");
            assertFalse(original.has("runner"));
            assertEquals("SANDBOX_SESSION_MODE_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                    () -> resumed.session(OWNER, original.get("id").asText())).getMessage());
            assertEquals(before, gateway.calls.size());
        }
    }

    /** Distinct HTTP endpoints make accidental crossover observable even with matching agent IDs. */
    private static final class Transport implements AutoCloseable {
        private final HttpServer server;
        private final boolean scoped;
        private final String control;
        private final List<String> calls = new CopyOnWriteArrayList<>();
        private final List<String> files = new CopyOnWriteArrayList<>();
        private final List<JsonNode> turns = new CopyOnWriteArrayList<>();

        Transport(boolean scoped) throws IOException {
            this.scoped = scoped;
            control = scoped ? "exec_" + "1".repeat(32) : "control";
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }

        private ObjectNode receipt() {
            var result = JSON.createObjectNode().put("sessionId", control)
                    .put("runtimeSessionId", scoped ? control : "worker");
            if (scoped) result.put("runtime", "agentscope").put("engine", ApplicationRuntime.AGENTSCOPE.engine)
                    .put("runner", "harness").put("isolation", "execution");
            return result;
        }

        private void handle(HttpExchange request) throws IOException {
            try (request) {
                var path = request.getRequestURI().getPath();
                calls.add(request.getRequestMethod() + " " + path);
                if (scoped) path = path.replaceFirst("^/internal/isolated", "");
                var body = JSON.readTree(request.getRequestBody());
                var response = JSON.createObjectNode();
                JsonNode result = response;
                int status = 200;
                if (path.equals("/api/v1/runtimes")) {
                    response.put("sessionIsolation", "execution").putArray("runtimes").addObject()
                            .put("id", "agentscope").put("engineId", ApplicationRuntime.AGENTSCOPE.engine)
                            .put("runner", "harness").put("available", true).put("enabled", true)
                            .putArray("capabilities").add("execution-isolation");
                } else if (path.startsWith("/api/v1/agents/")) {
                    status = 404;
                } else if (path.equals("/api/workspaces")) {
                    response.put("id", "workspace");
                } else if (path.endsWith("/file")) {
                    files.add(body.get("path").asText());
                } else if (path.endsWith("/publish")) {
                    response.put("version", 1).put("digest", "pinned");
                } else if (path.equals("/api/v1/agents")) {
                    var agent = response.putObject("agent").put("status", "active");
                    for (String key : List.of("id", "tenant", "namespace", "agentKey")) agent.set(key, body.get(key));
                    response.set("definition", ((ObjectNode) body.get("definition")).put("version", 1));
                } else if (path.equals("/api/v1/chats")) {
                    response.set("chat", receipt().put("id", "chat").set("agentId", body.get("agentId")));
                } else if (scoped && path.endsWith("/cursor")) {
                    response.put("sessionId", control).put("lastSequence", "27");
                } else if (path.endsWith("/turns")) {
                    turns.add(body);
                    result = receipt().put("accepted", true).put("runId", "run").put("chatId", "chat");
                } else if (path.startsWith("/api/sessions/") && request.getRequestMethod().equals("GET")) {
                    if ("after=0&reply_preview=true".equals(request.getRequestURI().getQuery())) {
                        response.putArray("events");
                        response.putObject("replyPreview").put("text", "正在生成");
                    } else result = JSON.createArrayNode();
                } else if (path.endsWith("/events")) {
                    response.putArray("events");
                } else if (!path.startsWith("/api/v1/namespaces/")) {
                    status = 404;
                }
                var bytes = JSON.writeValueAsBytes(result);
                request.sendResponseHeaders(status, bytes.length);
                request.getResponseBody().write(bytes);
            }
        }

        @Override public void close() { server.stop(0); }
    }
}
