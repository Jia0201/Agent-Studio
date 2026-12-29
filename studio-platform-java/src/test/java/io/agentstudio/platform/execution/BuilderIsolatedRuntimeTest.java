package io.agentstudio.platform.execution;

import static io.agentstudio.platform.execution.BuilderGatewayStub.ANSWER;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.A2uiCardsApi;
import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentBuilderApi;
import io.agentstudio.platform.compilation.CompiledSnapshots;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.execution.BuilderGatewayStub.Fault;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.BuilderStore;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.SessionFiles;
import io.agentstudio.platform.resources.SkillPackagesApi;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Synthetic loopback HTTP contract. Never starts the actual runtime or a session container. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BuilderIsolatedRuntimeTest {
    BuilderRuntimeTest.Fixture fixture;

    @BeforeAll
    void setup() throws Exception {
        fixture = BuilderRuntimeTest.fixture();
    }

    @ParameterizedTest
    @EnumSource(value = SessionMode.class, names = {"EXECUTION", "REQUIRED"})
    void gatewayProgressAndCleanupPersistBeforeReplay(SessionMode mode) throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, null, mode);
                var socket = new SkillTurnSocketFixture()) {
            stub.builderTurn(socket, true);
            var apps = new AgentApplicationsApi(new ConfigurationStore(fixture.source()), fixture.resources(), stub.links);
            var api = new AgentBuilderApi(apps, fixture.deployment());
            BuilderRuntimeTest.verifyProgress(stub.server, stub.base, api, fixture, mode == SessionMode.EXECUTION ? "execution" : "sandbox");
            assertEquals(0, stub.polls.get());
            assertEquals(0, stub.previews.get());
            assertEquals(1, stub.turns.get());
            assertEquals(0, stub.deletes.get());
            var history = new DebugSessionHistory(fixture.resources(), stub.links, Runnable::run);
            var page = history.page(fixture.actor(), null, java.util.Map.of());
            assertTrue(page.path("total").asInt() >= 1);
            assertEquals(BuiltinAgent.AGENT.runtimeId(), page.at("/items/0/agentId").asText());
            assertEquals(32, page.at("/items/0/traceId").asText().length());
        }
    }

    @Test
    void queuedFollowupSendsTheLatestDraftSeparatelyAndOnlyOnce() throws Exception {
        var owner = fixture.actor().principal();
        var store = new BuilderStore(fixture.db());
        String id = UUID.randomUUID().toString();
        var previous = JSON.createObjectNode().put("id", id).put("revision", 1).put("mode", "auto")
                .put("builderDeploymentId", fixture.deployment());
        previous.putArray("turns").addObject().put("input", "第一轮需求").put("reply", "原名")
                .put("runtimeSessionId", "never-forward");
        var draft = previous.putObject("draft").put("name", "原名").put("runtime", "agentscope")
                .putNull("deploymentId").put("systemPrompt", "仅供草稿");
        draft.putArray("mcpConnectionIds");
        draft.putArray("skillVersionIds");
        var lease = store.begin(owner, id, 0, "start", ConfigurationStore.hash(id), "start");
        store.complete(owner, lease, previous, true);

        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION);
                var socket = new SkillTurnSocketFixture()) {
            var client = HttpClient.newHttpClient();
            stub.builderTurn(socket, false);
            var apps = new AgentApplicationsApi(new ConfigurationStore(fixture.source()), fixture.resources(), stub.links);
            var api = new AgentBuilderApi(apps, fixture.deployment());
            var path = "/api/agent-builder/sessions/" + id;
            stub.server.createContext(path, exchange -> {
                try (exchange) {
                    api.handle(exchange, fixture.actor());
                    exchange.sendResponseHeaders(204, -1);
                } catch (Exception failure) {
                    stub.violation.compareAndSet(null, failure);
                }
            });
            var command = JSON.createObjectNode().put("action", "dispatch").put("revision", 1);
            command.set("draft", draft.deepCopy().put("name", "手动改名"));
            command.putObject("enqueue").put("action", "message").put("input", "追加后缀");
            var request = HttpRequest.newBuilder(stub.base.resolve(path))
                    .header("Idempotency-Key", "qb-" + UUID.randomUUID())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(command.toString())).build();
            assertEquals(204, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(204, client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(1, stub.turns.get());
            assertEquals("追加后缀", stub.message);
            assertEquals(stub.agentId, stub.submitted.path("expectedAgentId").asText());
            assertEquals("手动改名", stub.submitted.at("/builderContext/draft/name").asText());
            assertEquals("第一轮需求", stub.submitted.at("/builderContext/history/0/input").asText());
            assertFalse(stub.submitted.toString().contains("never-forward"));
            var bound = store.get(owner, id).at("/runtimeBinding/runtimeSessionId");
            assertEquals(stub.session, bound.asText());
            var firstRun = stub.run;
            stub.run = UUID.randomUUID().toString();
            stub.builderTurn(socket, false);
            command.put("revision", 2);
            ((ObjectNode) command.get("enqueue")).put("input", "接着上次聊");
            var follow = HttpRequest.newBuilder(stub.base.resolve(path))
                    .header("Idempotency-Key", "qb-" + UUID.randomUUID())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(command.toString())).build();
            assertEquals(204, client.send(follow, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(1, stub.chats.get());
            assertEquals(1, stub.registrations.size());
            assertEquals(2, stub.turns.get());
            assertEquals(0, stub.deletes.get());
            assertTrue(stub.submitted.at("/builderContext/history").isEmpty());
            var saved = store.get(owner, id);
            assertEquals(bound, saved.at("/turns/2/runtimeSessionId"));
            assertEquals(firstRun, saved.at("/turns/1/runId").asText());
            assertEquals(stub.run, saved.at("/turns/2/runId").asText());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void startupPreloadsThreeBuildersAndFirstCardOnlyOpensChat(boolean fileAccess) throws Exception {
        var actor = fixture.actor();
        var now = System.currentTimeMillis();
        var token = UUID.randomUUID().toString();
        String sessionSql = "INSERT INTO studio_auth_session_view"
                + " (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)";
        fixture.db().tx(c -> Jdbc.update(c, sessionSql, token, actor.userId(), actor.spaceId(), now + 120000, now));
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION, BuiltinAgent.CARD);
                var socket = new SkillTurnSocketFixture()) {
            stub.client.eventPort(socket.port());
            stub.epoch = UUID.randomUUID().toString();
            if (fileAccess) stub.links.sessionFiles(new SessionFiles(fixture.resources(), new SkillPackagesApi.Blobs() {
                public void put(String key, byte[] bytes) { fail("Registration cannot write an attachment"); }
                public byte[] get(String key) { return fail("Registration cannot read an attachment"); }
            }, false));
            var apps = new AgentApplicationsApi(
                    new ConfigurationStore(fixture.source()), fixture.resources(), stub.links, Runnable::run);
            apps.builders.start(null);
            assertEquals(List.of(BuiltinAgent.AGENT, BuiltinAgent.SKILL, BuiltinAgent.CARD), stub.registrations);
            // The workbench requests fileAccess even when no input file was selected.
            assertEquals(32, stub.homeIterations.get());
            assertEquals(0, stub.chats.get());
            assertEquals(0, stub.turns.get());
            stub.builderTurn(socket, false);
            var api = new A2uiCardsApi(fixture.resources(), stub.links, false);
            assertTrue(api.generateCard(actor, "preloaded-first-" + fileAccess, cardRequest()).has("a2uiJsonl"));
            assertEquals(3, stub.registrations.size());
            assertEquals(1, stub.chats.get());
            assertEquals(1, stub.turns.get());
            assertEquals(0, stub.polls.get());
            // A changed epoch invalidates all three receipts, without submitting any additional turn.
            stub.epoch = UUID.randomUUID().toString();
            new AgentApplicationsApi(new ConfigurationStore(fixture.source()), fixture.resources(),
                    stub.links, Runnable::run).builders.start(null);
            assertEquals(6, stub.registrations.size());
            assertEquals(1, stub.chats.get());
        } finally {
            fixture.db().tx(c -> Jdbc.update(c, "DELETE FROM studio_auth_session_view WHERE token_hash=?", token));
        }
    }

    private ObjectNode cardRequest() {
        return JSON.createObjectNode().put("deploymentId", fixture.deployment())
                .put("scenario", "设计发货进度卡").put("referenceBrief", "浅蓝色背景，右侧插图");
    }

    @Test
    void cardDesignRejectsMissingGatewayAndNeverContactsNativeEndpoints() throws Exception {
        var actor = fixture.actor();
        var resources = fixture.resources();
        var unavailable = new A2uiCardsApi(resources, null, false);
        assertEquals("BUILDER_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                () -> unavailable.generateCard(actor, "no-gateway", cardRequest())).getMessage());
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.OFF, BuiltinAgent.CARD)) {
            var api = new A2uiCardsApi(resources, stub.links, false);
            var failure = assertThrows(ConfigurationStore.Failure.class,
                    () -> api.generateCard(actor, "disabled-gateway", cardRequest()));
            assertEquals(503, failure.status);
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", failure.getMessage());
            var runtime = stub.links.builderRuntime(resources);
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> runtime.generateCard(actor, fixture.deployment(), "system", "task", "denied")).getMessage());
            var saved = JSON.createObjectNode().put("id", BuiltinAgent.CARD.runtimeId());
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> stub.links.registerBuilder(actor.principal(), saved, null)).getMessage());
            var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"));
            var controlOnly = new OfficialServiceClient(stub.base, "control", JSON.createArrayNode(), 8, origins)
                    .dynamicScopes("default");
            var incomplete = new ExecutionLinks(fixture.source(), new ConfigurationStore(fixture.source()),
                    new DefinitionCompiler(JSON.createObjectNode(), resources), controlOnly);
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> new A2uiCardsApi(resources, incomplete, false)
                            .generateCard(actor, "no-events", cardRequest())).getMessage());
            assertEquals(0, stub.requests.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = SessionMode.class, names = {"EXECUTION", "REQUIRED"})
    void cardDesignRejectsGatewayWithoutTurnSocketBeforeRegistration(SessionMode mode) throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, null, mode, BuiltinAgent.CARD)) {
            var api = new A2uiCardsApi(fixture.resources(), stub.links, mode == SessionMode.REQUIRED);
            var failure = assertThrows(ConfigurationStore.Failure.class,
                    () -> api.generateCard(fixture.actor(), "no-turn-socket-" + mode, cardRequest()));
            assertEquals(0, stub.turns.get());
            assertEquals(0, stub.requests.get());
            assertEquals(503, failure.status);
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", failure.getMessage());
            var runtime = stub.links.builderRuntime(fixture.resources());
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> runtime.generateCard(fixture.actor(), fixture.deployment(), "system", "task", "denied"))
                    .getMessage());
            assertEquals(0, stub.requests.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = SessionMode.class, names = {"EXECUTION", "REQUIRED"})
    void cardCreationAndRefinementEachUseOnePrivateGatewayTurn(SessionMode mode) throws Exception {
        var request = cardRequest();
        for (var action : List.of("create", "refine")) {
            try (var stub = new BuilderGatewayStub(fixture, null, mode, BuiltinAgent.CARD);
                var socket = new SkillTurnSocketFixture()) {
                stub.builderTurn(socket, false);
                var api = new A2uiCardsApi(fixture.resources(), stub.links, mode == SessionMode.REQUIRED);
                String key = "card-" + mode + "-" + action;
                var result = api.generateCard(fixture.actor(), key, request);
                int calls = stub.requests.get();
                assertEquals(result, api.generateCard(fixture.actor(), key, request));
                assertEquals(result, new A2uiCardsApi(fixture.resources(), null, false)
                        .generateCard(fixture.actor(), key, request));
                assertEquals(calls, stub.requests.get());
                assertEquals(0, stub.polls.get());
                assertEquals(1, stub.turns.get());
                assertEquals(1, stub.deletes.get());
                BuilderRuntimeTest.verifyCardDefinition(stub.definition, stub.files.deepCopy());
                assertTrue(stub.message.contains("设计发货进度卡"));
                assertTrue(stub.message.contains("浅蓝色背景"));
                assertFalse(stub.message.contains(fixture.deployment()));
                assertTrue(result.path("a2uiJsonl").asText().contains("示例"));
                if (action.equals("refine")) {
                    assertTrue(stub.message.contains("currentJsonl"));
                    assertTrue(stub.message.contains("将标题改成深蓝色"));
                } else {
                    request.put("currentJsonl", result.path("a2uiJsonl").asText())
                            .put("instruction", "将标题改成深蓝色");
                }
            }
        }
    }

    @Test
    void cardDesignPreservesWorkspaceAndSandboxRestrictions() throws Exception {
        var db = fixture.db();
        var other = BuilderRuntimeTest.owner(db, new Accounts(db, true), "19900000003");
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION, BuiltinAgent.CARD);
                var socket = new SkillTurnSocketFixture()) {
            stub.client.eventPort(socket.port());
            var api = new A2uiCardsApi(fixture.resources(), stub.links, false);
            assertEquals("BUILDER_MODEL_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> api.generateCard(other, "foreign-card", cardRequest())).getMessage());
            var strict = new A2uiCardsApi(fixture.resources(), stub.links, true);
            assertEquals("BUILDER_SESSION_SANDBOX_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                    () -> strict.generateCard(fixture.actor(), "strict-card", cardRequest())).getMessage());
            assertEquals(0, stub.requests.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"CATALOG_UNAVAILABLE", "CHAT_GATEWAY", "READ_FAILED"})
    void cardGatewayFailureDoesNotFallbackOrResubmit(Fault fault) throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, fault, SessionMode.EXECUTION, BuiltinAgent.CARD);
                var socket = new SkillTurnSocketFixture()) {
            if (fault == Fault.READ_FAILED) stub.builderTurn(socket, false);
            else stub.client.eventPort(socket.port());
            var api = new A2uiCardsApi(fixture.resources(), stub.links, false);
            String key = "card-failure-" + fault;
            int requests = 0;
            for (int i = 0; i < 2; i++) {
                var failure = assertThrows(ConfigurationStore.Failure.class,
                        () -> api.generateCard(fixture.actor(), key, cardRequest()));
                assertEquals(fault.code, failure.getMessage());
                assertEquals(fault == Fault.READ_FAILED ? 409 : 503, failure.status);
                if (i == 0) requests = stub.requests.get();
                else assertEquals(requests, stub.requests.get());
            }
            assertTrue(requests > 0);
            assertEquals(fault == Fault.READ_FAILED ? 1 : 0, stub.turns.get());
            assertEquals(0, stub.polls.get());
        }
    }

    @ParameterizedTest
    @EnumSource(value = SessionMode.class, names = {"OFF", "EXECUTION"})
    void homeRuntimeRefusesNativeOrIncompleteGatewayBeforeRegistration(SessionMode mode) throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, null, mode)) {
            var origins = new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"));
            var controlOnly = new OfficialServiceClient(stub.base, "control", JSON.createArrayNode(), 8, origins)
                    .dynamicScopes("default");
            var links = mode == SessionMode.OFF ? stub.links : new ExecutionLinks(
                    fixture.source(), new ConfigurationStore(fixture.source()),
                    new DefinitionCompiler(JSON.createObjectNode(), fixture.resources()), controlOnly);
            var runtime = links.builderRuntime(fixture.resources());
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> runtime.generateAgent(
                    fixture.actor(), fixture.deployment(), "system", "task", "denied", null,
                    new BuilderRunRecords(null)));
            assertEquals(503, failure.status);
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", failure.getMessage());
            assertEquals(0, stub.requests.get());
        }
    }

    @Test
    void privateBuilderCannotFallBackToHttpWithoutTheGatewaySocket() throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION)) {
            var runtime = stub.links.builderRuntime(fixture.resources());
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> runtime.generateAgent(
                    fixture.actor(), fixture.deployment(), "system", "task", "no-socket", null,
                    new BuilderRunRecords(null)));
            assertEquals("BUILDER_RUNTIME_UNAVAILABLE", failure.getMessage());
            assertEquals(0, stub.requests.get());
        }
    }

    @Test
    void homeDraftProgressComesFromTheOriginalGatewayStreamBeforeCompletion() throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION);
                var socket = new SkillTurnSocketFixture()) {
            stub.builderTurn(socket, true);
            var frames = JSON.createArrayNode();
            var records = BuilderRunRecords.forAgent(frames::add);
            var runtime = stub.links.builderRuntime(fixture.resources());
            var text = new StringBuilder();
            runtime.generateAgent(fixture.actor(), fixture.deployment(), "system", "task",
                    "draft-progress", text::append, records);
            assertEquals("订单助手", text.toString());
            var steps = frames.findValuesAsText("step");
            assertTrue(steps.contains("draft"), steps.toString());
            assertTrue(steps.indexOf("draft") < steps.indexOf("reply"));
            var preview = frames.get(steps.indexOf("draft"));
            assertEquals("name", preview.path("field").asText());
            assertEquals(3, preview.size());
            assertEquals(1, stub.turns.get());
            assertEquals(0, stub.polls.get());
        }
    }

    @Test
    void gatewayPinsOwnerAndStreamsOnlyThePublicReplyBeforeCompletion() throws Exception {
        var db = fixture.db();
        var other = BuilderRuntimeTest.owner(db, new Accounts(db, true), "19900000002");
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION);
                var socket = new SkillTurnSocketFixture()) {
            stub.waitForPreview = true;
            stub.builderTurn(socket, true);
            var runtime = stub.links.builderRuntime(fixture.resources());
            assertThrows(ConfigurationStore.Failure.class, () -> runtime.generateAgent(
                    other, fixture.deployment(), "system", "task", "forbidden", null,
                    new BuilderRunRecords(null)));
            assertEquals(0, stub.requests.get());
            var chunks = new ArrayList<String>();
            var records = new BuilderRunRecords(null);
            var tails = new ArrayList<String>();
            records.skillPreview(tails::add);
            var result = runtime.generateAgent(
                    fixture.actor(), fixture.deployment(), "system\n", "task", "stream", text -> {
                        chunks.add(text);
                        if (chunks.size() == 2) stub.released.countDown();
                    }, records);
            assertEquals(new BuilderRuntime.Result(ANSWER, stub.session, stub.run), result);
            assertTrue(tails.isEmpty());
            assertEquals(0, stub.polls.get());
            assertEquals(List.of("订单", "助手"), chunks);
            assertEquals(0, stub.previews.get());
            assertEquals(1, stub.turns.get());
            assertEquals("system", stub.definition.path("system").asText());
            assertEquals("1", stub.files.path(BuiltinAgent.NO_MEMORY_FILE).textValue());
            assertTrue(stub.files.path("skills/agent-builder-workflow/SKILL.md").asText()
                    .contains("agent-builder-workflow"));
            assertTrue(stub.files.path("skills/agent-prompt-design/SKILL.md").asText()
                    .contains("## 协作与交接"));
            assertTrue(stub.files.has("skills/agent-prompt-design/references/examples.md"));
            String id = stub.definition.path("model").asText().substring("studio:".length());
            var pin = JSON.readTree(new CompiledSnapshots(db).model(id));
            assertEquals(fixture.deployment(), pin.at("/source/deploymentId").asText());
            assertEquals(fixture.actor().userId(), pin.at("/source/userId").asText());
            assertFalse(pin.toString().contains("fixture-key-only"));
            try (var c = db.connection()) {
                for (var table : List.of("studio_agent_app_view", "studio_agent_session_view"))
                    assertEquals(0, Jdbc.number(Jdbc.one(c, "SELECT COUNT(*) AS n FROM " + table), "n"));
            }
        }
    }

    @Test
    void unavailablePreviewUsesGatewayReceiptWithoutRedispatch() throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION);
                var socket = new SkillTurnSocketFixture()) {
            stub.builderTurn(socket, false);
            var chunks = new ArrayList<String>();
            var result = stub.links.builderRuntime(fixture.resources()).generateAgent(
                    fixture.actor(), fixture.deployment(), "system", "task", "no-stream",
                    chunks::add, new BuilderRunRecords(null));
            assertEquals(ANSWER, result.text());
            assertTrue(chunks.isEmpty());
            assertEquals(0, stub.previews.get());
            assertEquals(0, stub.polls.get());
            assertEquals(1, stub.turns.get());
        }
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void failClosedWithoutRedispatch(Fault fault) throws Exception {
        try (var stub = new BuilderGatewayStub(fixture, fault);
                var socket = new SkillTurnSocketFixture()) {
            stub.prepareFailure(socket);
            var records = new ArrayList<String>();
            var runtime = stub.links.builderRuntime(fixture.resources());
            var progress = new BuilderRunRecords(event -> records.add(event.path("step").textValue()));
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> runtime.generateAgent(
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
        try (var stub = new BuilderGatewayStub(fixture, fault, SessionMode.EXECUTION);
                var socket = new SkillTurnSocketFixture()) {
            stub.prepareFailure(socket);
            var runtime = stub.links.builderRuntime(fixture.resources());
            var failure = assertThrows(ConfigurationStore.Failure.class, () -> runtime.generateAgent(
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
        try (var stub = new BuilderGatewayStub(fixture, null, SessionMode.EXECUTION);
                var socket = new SkillTurnSocketFixture()) {
            stub.builderTurn(socket, false);
            var runtime = stub.links.builderRuntime(fixture.resources());
            var result = runtime.generateAgent(fixture.actor(), fixture.deployment(), "system", "task",
                    "exec-success", null, new BuilderRunRecords(null));
            assertEquals(ANSWER, result.text());
            assertEquals(stub.session, result.sessionId());
            assertEquals(1, stub.turns.get());
            assertEquals(1, stub.deletes.get());
        }
    }
}
