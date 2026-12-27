package io.agentstudio.platform.channels;

import static io.agentstudio.platform.channels.ExperienceGatewayFixture.add;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Checks ownership and durable delivery through the isolated execution gateway protocol.
 */
class GrantedExperienceExecutionTest {
    @TempDir Path pins;
    JdbcDataSource db;
    ConfigurationStore store;
    DefinitionCompiler compiler;
    ExecutionLinks links;
    GrantedExperienceExecution granted;
    WorkspacePrincipal owner, first, second;
    GrantedExperienceExecution.Grant grant;
    JsonNode saved;
    final ExperienceGatewayFixture gateway = new ExperienceGatewayFixture();

    static JsonNode json(Object value) {
        return ConfigurationStore.JSON.valueToTree(value);
    }

    @BeforeEach
    void setup() throws Exception {
        db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var c = db.getConnection()) {
            ProjectionFixture.install(c);
        }
        owner = new WorkspacePrincipal("test-tenant", "test-space", UUID.randomUUID().toString());
        first = consumer();
        second = consumer();
        store = new ConfigurationStore(db);
        var resources =
                json(
                        Map.of(
                                "environmentId",
                                "owner-environment",
                                "vaultIds",
                                List.of(),
                                "models",
                                List.of(
                                        Map.of(
                                                "id",
                                                "controlled",
                                                "revision",
                                                "1",
                                                "tenantId",
                                                owner.tenantId(),
                                                "workspaceId",
                                                owner.workspaceId(),
                                                "userId",
                                                owner.userId(),
                                                "configuration",
                                                Map.of(
                                                        "baseUrl",
                                                        "http://127.0.0.1:18107/v1",
                                                        "modelName",
                                                        "controlled",
                                                        "credentialRef",
                                                        "CONTROLLED_MODEL_KEY"))),
                                "mcpBindings",
                                List.of()));
        compiler = CompilerFixture.create(resources, pins);
        var definition =
                (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        ((ObjectNode) definition.at("/members/0"))
                .set("model", json(Map.of("id", "controlled", "revision", "1")));
        ((ObjectNode) definition.at("/members/0"))
                .put("systemPrompt", "PRIVATE_OWNER_INSTRUCTIONS");
        saved = store.save(owner, null, null, "save", definition);
        grant = grant(saved);
        gateway.start();
        links = new ExecutionLinks(db, store, compiler, gateway.client());
        granted = new GrantedExperienceExecution(store, links);
    }

    @AfterEach
    void stop() {
        gateway.close();
    }

    WorkspacePrincipal consumer() {
        return new WorkspacePrincipal(
                owner.tenantId(), owner.workspaceId(), UUID.randomUUID().toString());
    }

    GrantedExperienceExecution.Grant grant(JsonNode value) {
        return new GrantedExperienceExecution.Grant(
                owner,
                value.path("id").asText(),
                value.path("revision").asLong(),
                value.path("contentSha256").asText(),
                UUID.randomUUID().toString(),
                null);
    }

    @Test
    void refusesPiEngineDriftBeforeReadingFilesOrCreatingConsumerSessions() throws Exception {
        var changed = ((ObjectNode) saved.path("definition").deepCopy()).put("runtime", "pi");
        var pi = store.save(owner, grant.applicationId(), 1L, "pi", changed);
        var oldPi = new GrantedExperienceExecution.Grant(owner, grant.applicationId(), 2L,
                pi.path("contentSha256").asText(), grant.publicationId(), "pi-agent-java-0.1.0");
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> granted.currentFiles(oldPi, first)).getMessage());
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> granted.createSession(oldPi, first, "no-switch")).getMessage());
        assertEquals("SESSION_ENGINE_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> PublishedExecution.requireSessionEngine(changed, oldPi.engine(), "pi-coding-agent-1.10.0"))
                .getMessage());
        assertTrue(gateway.agents.isEmpty());
        assertEquals(0, gateway.chats.get());
    }

    String session(JsonNode sent) {
        return sent.path("sessionId").asText();
    }

    ArrayNode raw(String sid) throws Exception {
        return gateway.events.get(links.session(first, sid).path("officialRuntimeSessionId").asText());
    }

    @Test
    void guestCompilesOwnersPinsButOfficialNamespacesSessionsAndDeliveriesAreIndependent()
            throws Exception {
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> store.get(first, grant.applicationId(), 1L))
                        .status);
        assertThrows(ConfigurationStore.Failure.class, () -> compiler.compile(first, saved));
        var a = granted.send(grant, first, null, "hello", "same-key");
        var b = granted.send(grant, second, null, "hello", "same-key");
        assertNotEquals(session(a), session(b));
        assertEquals(first.tenantId() + "/" + first.workspaceId() + "/" + first.userId(),
                gateway.subject(links.session(first, session(a)).get("officialChatId").asText()));
        assertEquals(second.tenantId() + "/" + second.workspaceId() + "/" + second.userId(),
                gateway.subject(links.session(second, session(b)).get("officialChatId").asText()));
        assertEquals(1, gateway.agents.size());
        assertEquals(2, new HashSet<>(gateway.identities.values()).size());
        assertEquals(2, gateway.turns.get());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.session(grant, second, session(a)))
                        .status);
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> links.session(owner, session(a)))
                        .status);
        assertFalse(a.toString().contains("PRIVATE_RECEIPT"));
        assertFalse(a.toString().contains("official"));
        assertFalse(a.toString().contains("Instructions"));
        var replay = granted.send(grant, first, null, "hello", "same-key");
        assertEquals(session(a), session(replay));
        assertEquals(2, gateway.turns.get());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        granted.send(
                                                grant, first, session(a), "different", "same-key"))
                        .status);
        try (var c = db.getConnection();
                var st = c.createStatement();
                var rs =
                        st.executeQuery("SELECT COUNT(DISTINCT user_id) FROM studio_agent_delivery_view")) {
            assertTrue(rs.next());
            assertEquals(2, rs.getInt(1));
        }
    }

    @Test
    void invalidOwnerScopeHashAndWildcardOfficialMappingCannotGrantExecution() throws Exception {
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.createSession(grant, owner, "same-owner"))
                        .status);
        var foreign = new WorkspacePrincipal("another", owner.workspaceId(), first.userId());
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.createSession(grant, foreign, "foreign"))
                        .status);
        var wrong =
                new GrantedExperienceExecution.Grant(
                        owner, grant.applicationId(), 1, "0".repeat(64), grant.publicationId(), grant.engine());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.createSession(wrong, first, "hash"))
                        .status);
        var scopes =
                json(
                        List.of(
                                Map.of(
                                        "tenantId",
                                        owner.tenantId(),
                                        "workspaceId",
                                        owner.workspaceId(),
                                        "officialTenant",
                                        "test",
                                        "officialNamespace",
                                        "shared")));
        var unsafe = new GrantedExperienceExecution(store,
                new ExecutionLinks(db, store, compiler, gateway.client("execution", scopes)));
        assertEquals("GRANTED_RUNTIME_REQUIRES_ISOLATED_SCOPE", assertThrows(ConfigurationStore.Failure.class,
                () -> unsafe.createSession(grant, first, "static")).getMessage());
        assertEquals(0, gateway.chats.get());
    }

    @Test
    void fixedGrantDoesNotSwitchAfterEditsAndWrongVersionCannotReadSession() throws Exception {
        var link = granted.createSession(grant, first, "binding-first");
        String sid = link.path("id").asText();
        var edited = (ObjectNode) saved.path("definition").deepCopy();
        edited.put("name", "New version");
        var newer = store.save(owner, grant.applicationId(), 1L, "edit", edited);
        var next = grant(newer);
        granted.send(grant, first, sid, "old version remains", "turn");
        assertEquals(1, links.session(first, sid).path("configurationRevision").asLong());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.session(next, first, sid))
                        .status);
        assertEquals(
                "PRIVATE_OWNER_INSTRUCTIONS",
                granted.evidence(grant, first, sid)
                        .at("/configuration/definition/members/0/systemPrompt")
                        .asText());
    }

    @Test
    void unknownCreationAndDispatchAreNeverAutomaticallyReplayed() throws Exception {
        gateway.failRegistration = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> granted.createSession(grant, first, "preparation"));
        assertEquals(0, gateway.chats.get());
        gateway.failRegistration = false;
        granted.createSession(grant, first, "preparation");
        assertEquals(1, gateway.chats.get());
        gateway.failChat = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> granted.createSession(grant, first, "lost-chat"));
        int before = gateway.chats.get();
        gateway.failChat = false;
        assertEquals(
                "SESSION_PROVISIONING_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.createSession(grant, first, "lost-chat"))
                        .getMessage());
        assertEquals(before, gateway.chats.get());
        assertEquals(
                "DELIVERY_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.send(grant, first, null, "unknown", "lost-turn"))
                        .getMessage());
        int dispatched = gateway.turns.get();
        assertEquals(
                "DELIVERY_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.send(grant, first, null, "unknown", "lost-turn"))
                        .getMessage());
        assertEquals(dispatched, gateway.turns.get());
    }

    @Test
    void sendChecksThePinnedRevisionOncePerRequestAndReadsFromTheReceipt() throws Exception {
        var reads = new AtomicInteger();
        var counted = new ConfigurationStore(db) {
            @Override
            public JsonNode get(WorkspacePrincipal actor, String id, Long revision) throws Exception {
                reads.incrementAndGet();
                return super.get(actor, id, revision);
            }
        };
        var scoped = new GrantedExperienceExecution(counted, new ExecutionLinks(db, counted, compiler, gateway.client()));
        var opened = scoped.prepare(grant, first, null, "first-session", null);
        var firstTurn = scoped.send(opened, "first", "first-turn", null, null, true);
        assertEquals("first", firstTurn.at("/run/input").asText());
        assertEquals(1, reads.get());
        var raw = raw(opened.id());
        add(raw, "agent.message", Map.of("text", "first answer"));
        add(raw, "session.status_idle", Map.of());
        gateway.eventQueries.clear();
        var next = scoped.send(grant, first, opened.id(), "next", "second-turn", null, true);
        assertEquals("next", next.at("/run/input").asText());
        assertEquals(2, reads.get());
        // The gateway returns the input sequence on dispatch, so no pre-delivery history read is needed.
        assertEquals("4", next.at("/run/lastSequence").asText());
        assertTrue(gateway.eventQueries.isEmpty());
        assertEquals(0, gateway.httpTurns.get());
        assertEquals(2, gateway.turns.get());
    }

    @Test
    void gatewayWithoutWebSocketCannotFallBackToHttpDelivery() {
        var primary = new ExecutionLinks(db, store, compiler,
                gateway.withoutPush("execution", ConfigurationStore.JSON.createArrayNode()));
        var channel = new GrantedExperienceExecution(store, primary);
        assertEquals("AGENT_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                () -> channel.send(grant, first, null, "no delivery", "disabled")).getMessage());
        assertEquals(0, gateway.requests.get());
        assertEquals(0, gateway.httpTurns.get());
    }

    @Test
    void gatewayChannelRejectsDirectAndSessionOnlyTransportsBeforeDelivery() throws Exception {
        for (String mode : List.of("off", "required")) {
            String session = UUID.randomUUID().toString();
            bindSession(session, mode.equals("off") ? UUID.randomUUID().toString()
                    : "sbx_" + UUID.randomUUID().toString().replace("-", ""));
            var primary = new ExecutionLinks(db, store, compiler,
                    gateway.client(mode, ConfigurationStore.JSON.createArrayNode()));
            var channel = new GrantedExperienceExecution(store, primary);
            assertEquals(session, channel.session(grant, first, session).get("id").asText());
            assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                    () -> channel.session(grant, second, session)).status);
            assertEquals(503, assertThrows(ConfigurationStore.Failure.class,
                    () -> channel.files(json(Map.of("input", "hello")))).status);
            for (var id : Arrays.asList(null, session))
                assertEquals("AGENT_RUNTIME_UNAVAILABLE", assertThrows(ConfigurationStore.Failure.class,
                        () -> channel.send(grant, first, id, "no delivery", "blocked")).getMessage());
        }
        assertEquals(0, gateway.requests.get());
        assertEquals(0, gateway.chats.get());
        assertEquals(0, gateway.turns.get());
    }

    private void bindSession(String sid, String runtime) throws Exception {
        new Jdbc(db).tx(c -> Jdbc.update(c, """
                INSERT INTO studio_agent_session_view (tenant_id,workspace_id,user_id,session_id,
                    agent_id,configuration_revision,engine,created_at,official_session_id,
                    official_agent_id,official_chat_id,official_runtime_session_id)
                VALUES (?,?,?,?,?,?,?,?,?,'controlled','test-chat',?)
                """, first.tenantId(), first.workspaceId(), first.userId(), sid, grant.applicationId(),
                grant.revision(), "agentscope-service-java-2.0.5", java.time.Instant.now().toString(),
                runtime, runtime));
    }

    @Test
    void publicEvidenceShowsOnlyRootOutputStatusAndAdvancesPastPrivateEvidence() throws Exception {
        var sent = granted.send(grant, first, null, "hello", "public");
        String sid = session(sent), run = sent.at("/run/id").asText();
        var raw = raw(sid);
        add(raw, "span.model_request_start", Map.of("request", "PRIVATE_MODEL_PROMPT"));
        add(raw, "agent.message", Map.of("text", "ROOT_OUTPUT"));
        ((ObjectNode) raw.get(raw.size() - 1)).putNull("source");
        ((ObjectNode) raw.get(raw.size() - 1).path("payload")).putNull("source");
        add(
                raw,
                "agent.message",
                Map.of("text", "PRIVATE_CHILD_OUTPUT", "source", "child/session"));
        add(raw, "agent.child_message", Map.of("text", "PRIVATE_NEW_CHILD_OUTPUT"));
        add(raw, "agent.tool_result", Map.of("result", "PRIVATE_TOOL_RESULT"));
        add(raw, "session.status_idle", Map.of());
        var out = granted.publicEvents(grant, first, sid, "0", run);
        assertEquals("8", out.path("nextCursor").asText());
        assertEquals(3, out.path("items").size());
        assertEquals("ROOT_OUTPUT", out.at("/run/result/text").asText());
        assertEquals("succeeded", out.at("/run/status").asText());
        assertFalse(out.toString().contains("PRIVATE"));
        assertFalse(out.toString().contains("official"));
        assertFalse(out.toString().contains("definition"));
        assertTrue(granted.publicEvents(grant, first, sid, "8", run).path("items").isEmpty());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.publicEvents(grant, second, sid, "0", run))
                        .status);
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        granted.cancel(
                                                grant, first, sid, UUID.randomUUID().toString()))
                        .status);
        assertEquals(0, gateway.cancels.get());
        assertEquals(
                "cancel_requested", granted.cancel(grant, first, sid, run).path("status").asText());
        assertEquals(1, gateway.cancels.get());
        add(
                raw,
                "session.error",
                Map.of("error", Map.of("code", "PRIVATE_CODE", "message", "PRIVATE_STACK_TRACE")));
        assertFalse(
                granted.publicEvents(grant, first, sid, "8", run).toString().contains("PRIVATE"));
    }
}
