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
        return compiler(OWNER);
    }

    private DefinitionCompiler compiler(WorkspacePrincipal principal) throws Exception {
        var resources = JSON.readTree("""
                {"environmentId":"env-test","vaultIds":[],"models":[{"id":"controlled","revision":"1",
                 "tenantId":"tenant-a","workspaceId":"space-a","configuration":{"baseUrl":"http://127.0.0.1:18107/v1",
                 "modelName":"controlled-model","credentialRef":"CONTROLLED_MODEL_KEY"}}],"mcpBindings":[]}
                """);
        ((ObjectNode) resources.at("/models/0")).put("tenantId", principal.tenantId())
                .put("workspaceId", principal.workspaceId());
        return CompilerFixture.create(resources, directory).fixedTeams(true);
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
    void oneVerifiedRevisionAndOneRegistrationReadPerNewManagedChat() throws Exception {
        var db = database();
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var store = new ConfigurationStore(db) {
            @Override public JsonNode get(WorkspacePrincipal p, String id, Long version) throws Exception {
                reads.incrementAndGet();
                return super.get(p, id, version);
            }
        };
        String team = store.save(OWNER, null, null, "team", definition(true)).get("id").asText();
        try (var gateway = new Transport(true); var service = new Transport(false)) {
            var links = new ExecutionLinks(db, store, compiler(), client(gateway.endpoint(), SessionMode.EXECUTION))
                    .nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            links.createDebugSession(OWNER, team, 1, "first", null);
            service.calls.clear();
            reads.set(0);
            var revision = store.byRevision(OWNER, team, 1);
            ((ObjectNode) revision.saved()).put("id", "untrusted");
            var first = links.submitWorkbench(revision, null, null, "new", "one", "test", null, null, true);
            assertEquals(1, reads.get());
            assertEquals(3, service.calls.size(), service.calls.toString());
            assertTrue(service.calls.get(0).endsWith("/definition"));
            assertEquals("POST /api/v1/chats", service.calls.get(1));
            assertTrue(service.calls.get(2).endsWith("/turns"));
            service.calls.clear();
            try (var timing = io.agentstudio.platform.commons.logging.JdbcTiming.begin()) {
                var next = store.byRevision(OWNER, team, 1);
                var sent = links.submitWorkbench(next, first.sessionId(), null, "ignored", "two", "next", null, null, true);
                assertEquals(first.sessionId(), sent.sessionId());
                // Revision + relational values, session + routing, lock + claim, receipt + ACK.
                assertEquals(7, timing.statements());
            }
            assertEquals(1, service.calls.size());
            assertEquals(2, reads.get());
            var wrongRelease = UUID.randomUUID().toString();
            assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                    () -> links.submitWorkbench(revision, first.sessionId(), wrongRelease, "ignored", "three",
                            "third", null, null, true)).status);
            assertEquals(1, service.calls.size());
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
            assertEquals("41", sent.at("/studio/beforeSequence").asText());
            assertTrue(gateway.calls.stream().noneMatch(path -> path.endsWith("/cursor")));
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
            int start = service.calls.size();
            var accepted = resumed.sendWorkbench(OWNER, id, "workbench", prompt, null, null);
            assertEquals("42", accepted.path("inputEventSeq").asText());
            assertEquals("41", accepted.at("/studio/beforeSequence").asText());
            assertEquals(accepted, resumed.sendWorkbench(OWNER, id, "workbench", prompt, null, null));
            assertEquals(1, service.calls.size() - start);
            assertTrue(service.calls.get(start).endsWith("/turns"));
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

    @Test
    void publishedManagedChatUsesPinnedRegistrationOnlyOnOpen() throws Exception {
        var fixture = new io.agentstudio.platform.channels.PublishedExecutionTest();
        fixture.pins = directory.resolve("fixture");
        try (var gateway = new Transport(true); var service = new Transport(false)) {
            fixture.setup();
            var owner = fixture.actor.principal();
            var links = new ExecutionLinks(fixture.db.source, fixture.store, compiler(owner),
                    client(gateway.endpoint(), SessionMode.EXECUTION))
                    .nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            fixture.publications = new io.agentstudio.platform.applications.AgentPublications(
                    fixture.store, fixture.resources, links::prepareConfiguration);
            fixture.app = fixture.store.save(owner, null, null, "pinned", definition(true)).path("id").asText();
            fixture.publish(1, 0);
            var deployment = fixture.db.read(c -> fixture.publications.pointer(c, fixture.actor, fixture.app, false))
                    .get("id").toString();
            var release = fixture.store.byPlazaDeployment(owner, deployment, true);
            assertEquals(1, release.revision().registration().path("officialDefinitionVersion").asInt());
            service.calls.clear();
            var first = links.submitWorkbench(release.revision(), null, release.releaseId(),
                    "new", "one", "hello", null, null, true);
            assertEquals(List.of("POST /api/v1/chats/registered", "POST /api/v1/chats/chat/turns"), service.calls);
            var next = fixture.store.byPlazaDeployment(owner, deployment, false);
            assertNull(next.revision().registration());
            service.calls.clear();
            links.submitWorkbench(next.revision(), first.sessionId(), next.releaseId(),
                    "unused", "two", "next", null, null, true);
            assertEquals(List.of("POST /api/v1/chats/chat/turns"), service.calls);
            service.calls.clear();
            try (var dispatcher = new WorkbenchDispatch(fixture.db,
                    io.agentstudio.platform.commons.concurrent.StudioExecutors.defaults())) {
                links.workbenchDispatch(dispatcher);
                String publishedKey = ConfigurationStore.hash("web:" + deployment + ":widget");
                String turnKey = ConfigurationStore.hash("published-turn:" + publishedKey);
                String sid = links.startWorkbench(release.revision(), null, release.releaseId(),
                        "new-fast", turnKey, "widget", "hello", null, null).path("sessionId").asText();
                JsonNode accepted = dispatcher.status(owner, sid, "widget", deployment);
                assertTrue(accepted.path("accepted").asBoolean(), accepted.toString());
                assertEquals("widget", accepted.at("/receipt/studio/requestKey").asText());
                assertThrows(ConfigurationStore.Failure.class, () -> dispatcher.status(owner, sid, turnKey, null));
                assertEquals(List.of("POST /api/v1/chats/registered", "POST /api/v1/chats/chat/turns"), service.calls);
            }
            service.calls.clear();
            service.pinResponse = 2;
            assertEquals("PUBLICATION_CONFIGURATION_MISMATCH",
                    assertThrows(ConfigurationStore.Failure.class, () -> links.submitWorkbench(
                        release.revision(), null, release.releaseId(), "fresh", "three", "no", null, null, true))
                        .getMessage());
            assertEquals(List.of("POST /api/v1/chats/registered"), service.calls);
            assertTrue(gateway.calls.isEmpty());
        } finally {
            fixture.stop();
        }
    }

    @Test
    void workbenchClaimPrecedesReceiptAndNeverResubmits() throws Exception {
        var fixture = new io.agentstudio.platform.channels.PublishedExecutionTest();
        fixture.pins = directory.resolve("deferred");
        try (var gateway = new Transport(true); var service = new Transport(false)) {
            fixture.setup();
            var owner = fixture.actor.principal();
            var links = new ExecutionLinks(fixture.db.source, fixture.store, compiler(owner),
                    client(gateway.endpoint(), SessionMode.EXECUTION))
                    .nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            try (var dispatcher = new WorkbenchDispatch(fixture.db,
                    io.agentstudio.platform.commons.concurrent.StudioExecutors.defaults())) {
                links.workbenchDispatch(dispatcher);
                var app = fixture.store.save(owner, null, null, "test", definition(true)).path("id").asText();
                var revision = fixture.store.byRevision(owner, app, 1);
                service.block = new java.util.concurrent.CountDownLatch(1);
                var first = links.startWorkbench(revision, null, null, "one", "one", "one", "hello", null, null);
                String id = first.get("sessionId").asText();
                assertFalse(first.has("accepted"));
                assertEquals("submitting", first.get("state").asText());
                assertEquals(first, links.startWorkbench(revision, null, null, "one", "one", "one", "hello", null, null));
                assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(ConfigurationStore.Failure.class, () ->
                        links.startWorkbench(revision, null, null, "one", "one", "one", "different", null, null)).getMessage());
                assertEquals("submitting", dispatcher.status(owner, id, "one", null).path("state").asText());
                service.block.countDown();
                JsonNode admitted = dispatcher.status(owner, id, "one", null);
                assertTrue(admitted.path("accepted").asBoolean(), admitted.toString());
                assertEquals("42", admitted.at("/receipt/inputEventSeq").asText());
                assertEquals("one", admitted.at("/receipt/studio/requestKey").asText());
                assertEquals(1, service.turns.size());
                assertThrows(ConfigurationStore.Failure.class, () -> dispatcher.status(OWNER, id, "one", null));
                assertThrows(ConfigurationStore.Failure.class, () -> dispatcher.status(owner, id, "one", UUID.randomUUID().toString()));
                service.calls.clear();
                links.startWorkbench(revision, id, null, "two", "two", "two", "next", null, null);
                assertTrue(dispatcher.status(owner, id, "two", null).path("accepted").asBoolean());
                assertEquals(List.of("POST /api/v1/chats/chat/turns"), service.calls);
                service.calls.clear();
                String newId = links.startWorkbench(revision, null, null, "three", "three", "three",
                        "new", null, null).path("sessionId").asText();
                assertTrue(dispatcher.status(owner, newId, "three", null).path("accepted").asBoolean());
                assertEquals(List.of("POST /api/v1/chats/registered", "POST /api/v1/chats/chat/turns"), service.calls);
                service.pinResponse = 2;
                String denied = links.startWorkbench(revision, null, null, "four", "four", "four",
                        "new", null, null).path("sessionId").asText();
                assertEquals("rejected",dispatcher.status(owner, denied, "four", null).path("state").asText());
                assertEquals(3, service.turns.size());
            }
        } finally { fixture.stop(); }
    }

    @Test
    void waitingForNativeTextReadsOnlyTheVerifiedTailAndNeverCachesPreview() throws Exception {
        var f = new io.agentstudio.platform.channels.PublishedExecutionTest();
        f.pins = directory.resolve("live");
        try (var gateway = new Transport(true); var service = new Transport(false)) {
            f.setup();
            var owner = f.actor.principal();
            var links = new ExecutionLinks(f.db.source, f.store, compiler(owner),
                    client(gateway.endpoint(), SessionMode.EXECUTION))
                    .nativeAgentScope(client(service.endpoint(), SessionMode.OFF));
            var app = f.store.save(owner, null, null, "test", definition(true)).path("id").asText();
            var id = links.createDebugSession(owner, app, 1, "first", null).path("id").asText();
            String run = UUID.randomUUID().toString();
            var projection = new LegacyExecutionProjection(f.db, f.store, links);
            var events = JSON.createArrayNode();
            events.addObject().put("type","user.message").put("seq",1).put("id","input")
                    .putObject("payload").put("text","hello");
            events.addObject().put("type","session.run_started").put("seq",2).put("id","start")
                    .putObject("payload").put("run_id",run);
            events.addObject().put("type","span.model_request_start").put("sessionId","worker")
                    .put("seq",3).put("id","open").putObject("payload").put("reply_id","r").put("run_id",run);
            service.preview = JSON.createObjectNode().put("runId",run).put("sessionId","worker")
                    .put("eventId","evt_" + "1".repeat(32)).put("replyId","r").put("text","first");
            service.timeline = events;
            var first = Jdbc.node(projection.workbenchEvents(f.actor, id, run, null, "0", true));
            assertEquals("first", first.at("/replyPreview/text").asText());
            service.preview = service.preview.deepCopy().put("text","first + fresh");
            var second = Jdbc.node(projection.workbenchEvents(f.actor, id, run, null, "3", true));
            assertTrue(second.path("unchanged").asBoolean());
            assertFalse(second.has("run"));
            assertEquals("first + fresh", second.at("/replyPreview/text").asText());
            assertEquals(List.of(0,2), service.readAfter);
            service.timeline = events.deepCopy().add(JSON.createObjectNode().put("type","session.status_idle")
                    .put("seq",4).put("id","done"));
            var changed = Jdbc.node(projection.workbenchEvents(f.actor, id, run, null, "3", true));
            assertEquals("4", changed.path("nextCursor").asText());
            assertTrue(changed.has("run"));
            assertFalse(changed.has("replyPreview"));
            assertEquals(List.of(0,2,2,0), service.readAfter);
        } finally { f.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value=ApplicationRuntime.class, names={"PI_NATIVE","GOOGLE_ADK"})
    void gatewayReusesOnlyCurrentRegistrationAndReadsOnlyNewText(ApplicationRuntime runtime) throws Exception {
        var f = new io.agentstudio.platform.channels.PublishedExecutionTest();
        f.pins = directory.resolve("gateway-" + runtime.id);
        try (var gateway = new Transport(true)) {
            gateway.runtime = runtime;
            gateway.epoch = UUID.randomUUID().toString();
            f.setup();
            var owner = f.actor.principal();
            var links = new ExecutionLinks(f.db.source, f.store, compiler(owner),
                    client(gateway.endpoint(), SessionMode.EXECUTION));
            var definition = definition(false).put("runtime",runtime.id);
            var policy = ((ObjectNode)definition.get("execution")).put("collaboration","single");
            if (runtime == ApplicationRuntime.GOOGLE_ADK)
                policy.putObject("adkCompaction").put("compactionInterval", 4).put("overlapSize", 0);
            else policy.putObject("piCompaction").put("reserveTokens", 8192).put("keepRecentTokens", 4096);
            var app = f.store.save(owner, null, null, "test", definition).path("id").asText();
            var revision = f.store.byRevision(owner, app, 1);
            var first = links.submitWorkbench(revision,null,null,"first","one","hello",null,null,true);
            assertEquals("41",first.receipt().at("/studio/beforeSequence").asText());
            assertEquals(1,gateway.calls.stream().filter(c->c.endsWith("/runtimes")).count());
            assertFalse(gateway.calls.stream().anyMatch(c->c.endsWith("/cursor")));
            String id = first.sessionId();
            gateway.calls.clear();
            links.submitWorkbench(revision,id,null,"second","two","next",null,null,true);
            assertEquals(1,gateway.calls.stream().filter(c->c.endsWith("/runtimes")).count());
            assertFalse(gateway.calls.stream().anyMatch(c->c.endsWith("/cursor") || c.endsWith("/events")));
            var projection = new LegacyExecutionProjection(f.db, f.store, links);
            String run = UUID.randomUUID().toString();
            var events = JSON.createArrayNode();
            events.addObject().put("type","user.message").put("seq",1).put("id","input")
                    .putObject("payload").put("text","hello").put("run_id",run);
            events.addObject().put("type","session.run_started").put("seq",2).put("id","start")
                    .putObject("payload").put("run_id",run);
            gateway.timeline = events;
            assertEquals("2",Jdbc.node(projection.workbenchEvents(f.actor,id,run,null,"0",false)).path("nextCursor").asText());
            assertTrue(Jdbc.node(projection.workbenchEvents(f.actor,id,run,null,"2",true)).path("unchanged").asBoolean());
            var fragment = events.addObject().put("type","agent.output.delta").put("seq",3).put("id","text")
                    .put("runId",run).put("run_id",run).put("reply_id","r").put("occurredAt","2026-01-01T00:00:00Z");
            fragment.putObject("payload").put("run_id",run).put("reply_id","r").put("delta","hello").put("hidden","secret");
            var page = Jdbc.node(projection.workbenchEvents(f.actor,id,run,null,"2",true,true));
            assertTrue(page.path("deltaOnly").asBoolean(),page::toString);
            assertEquals("hello",page.at("/items/0/payload/delta").asText());
            assertFalse(page.toString().contains("secret"));
            assertEquals(List.of(0,1,1),gateway.readAfter);
            fragment.put("id","replaced");
            assertTrue(Jdbc.node(projection.workbenchEvents(f.actor,id,run,null,"3",true,true)).has("run"));
            assertEquals(List.of(0,1,1,2,0),gateway.readAfter);
            gateway.calls.clear();
            links.createDebugSession(owner,app,1,"second",null);
            assertFalse(gateway.calls.stream().anyMatch(c->c.contains("/agents")));
            assertFalse(links.prepareConfiguration(owner, revision.saved()).has("registrationEpoch"));
            assertEquals(1, gateway.files.stream().filter("AGENTS.md"::equals).count());
            gateway.epoch = UUID.randomUUID().toString();
            gateway.registered = null;
            links.createDebugSession(owner,app,1,"third",null);
            assertTrue(gateway.calls.stream().anyMatch(c->c.endsWith("/agents")));
            assertEquals(2, gateway.files.stream().filter("AGENTS.md"::equals).count());
            gateway.omitSequence = true;
            int submitted = gateway.turns.size();
            for (int i = 0; i < 2; i++) {
                assertEquals("DELIVERY_RESULT_UNKNOWN", assertThrows(ConfigurationStore.Failure.class,
                        () -> links.send(owner, id, "missing-sequence", "once")).getMessage());
            }
            assertEquals(submitted + 1, gateway.turns.size());
        } finally { f.stop(); }
    }

    /** Distinct HTTP endpoints make accidental crossover observable even with matching agent IDs. */
    private static final class Transport implements AutoCloseable {
        private final HttpServer server;
        private final boolean scoped;
        private final String control;
        private volatile JsonNode registered;
        private ApplicationRuntime runtime = ApplicationRuntime.AGENTSCOPE;
        private volatile String epoch;
        private volatile boolean omitSequence;
        private volatile int pinResponse = 1;
        private volatile JsonNode timeline;
        private volatile ObjectNode preview;
        private final List<Integer> readAfter = new CopyOnWriteArrayList<>();
        private volatile java.util.concurrent.CountDownLatch block;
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
            if (scoped) result.put("runtime", runtime.id).put("engine", runtime.engine)
                    .put("runner", runtime == ApplicationRuntime.AGENTSCOPE ? "harness" : runtime.id).put("isolation", "execution");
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
                    if (epoch != null) response.put("registrationEpoch",epoch);
                    response.put("sessionIsolation", "execution").putArray("runtimes").addObject()
                            .put("id", runtime.id).put("engineId", runtime.engine)
                            .put("runner", runtime == ApplicationRuntime.AGENTSCOPE ? "harness" : runtime.id)
                            .put("available", true).put("enabled", true)
                            .putArray("capabilities").add("execution-isolation");
                } else if (path.startsWith("/api/v1/agents/")) {
                    if (registered != null && path.equals("/api/v1/agents/" + registered.at("/agent/id").asText() + "/definition")
                            && request.getRequestURI().getQuery().contains("includeAgent=true"))
                        result = registered;
                    else status = 404;
                } else if (path.equals("/api/workspaces")) {
                    response.put("id", "workspace");
                } else if (path.endsWith("/file")) {
                    files.add(body.get("path").asText());
                } else if (path.endsWith("/publish")) {
                    response.put("version", 1).put("digest", "pinned");
                } else if (path.equals("/api/v1/agents")) {
                    var agent = response.putObject("agent").put("status", "active");
                    if (scoped) agent.put("runtime",runtime.id).put("engine",runtime.engine);
                    for (String key : List.of("id", "tenant", "namespace", "agentKey")) agent.set(key, body.get(key));
                    response.set("definition", ((ObjectNode) body.get("definition")).put("version", 1));
                    registered = response.deepCopy();
                } else if (path.equals("/api/v1/chats/registered")) {
                    if (!body.path("agentKey").equals(registered.at("/agent/agentKey"))
                            || !body.path("agentId").equals(registered.at("/agent/id"))
                            || !body.path("definitionVersion").equals(registered.at("/definition/version"))) status = 409;
                    response.put("definitionVersion", pinResponse)
                            .set("chat", receipt().put("id", "chat").set("agentId", body.get("agentId")));
                } else if (path.equals("/api/v1/chats")) {
                    if (epoch != null && !epoch.equals(body.path("registrationEpoch").textValue())) status = 409;
                    response.set("chat", receipt().put("id", "chat").set("agentId", body.get("agentId")));
                } else if (scoped && path.endsWith("/cursor")) {
                    response.put("sessionId", control).put("lastSequence", "27");
                } else if (path.endsWith("/turns")) {
                    if (block != null) {
                        try { block.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    turns.add(body);
                    var accepted = receipt().put("accepted", true).put("runId", "run").put("chatId", "chat");
                    if (!omitSequence) accepted.put("inputEventSeq", "42");
                    result = accepted;
                } else if (path.startsWith("/api/sessions/") && request.getRequestMethod().equals("GET")) {
                    if (timeline != null) {
                        int after = Integer.parseInt(request.getRequestURI().getQuery().split("&")[0].substring(6));
                        readAfter.add(after);
                        var page = response.putArray("events");
                        for (var event : timeline) if (event.path("seq").asLong() > after) page.add(event);
                        if (scoped) result = page;
                        response.set("replyPreview", preview);
                    } else if ("after=0&reply_preview=true".equals(request.getRequestURI().getQuery())) {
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
