package io.agentstudio.platform.channels;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.compilation.DefinitionCompiler;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Controlled official HTTP service: exercises ownership and durable delivery, never calls a model.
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
    HttpServer server;
    URI base;
    final Map<String, JsonNode> agents = new ConcurrentHashMap<>();
    final Map<String, ArrayNode> events = new ConcurrentHashMap<>();
    final Map<String, String> identities = new ConcurrentHashMap<>();
    final AtomicInteger chats = new AtomicInteger(),
            turns = new AtomicInteger(),
            cancels = new AtomicInteger();
    boolean failChat, failRegistration;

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
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    try {
                        String path = x.getRequestURI().getPath();
                        JsonNode response = json(Map.of());
                        int status = 200;
                        if (path.startsWith("/api/v1/namespaces")) {
                            response = json(Map.of("name", "controlled"));
                        } else if (path.equals("/api/v1/agents")) {
                            if (failRegistration) {
                                status = 503;
                            } else {
                                var body =
                                        (ObjectNode)
                                                ConfigurationStore.JSON.readTree(
                                                        x.getRequestBody());
                                var definitionNode =
                                        (ObjectNode) body.path("definition").deepCopy();
                                definitionNode.put("version", 1);
                                var agent = body.deepCopy();
                                agent.remove("definition");
                                agent.put("status", "active");
                                var registered = ConfigurationStore.JSON.createObjectNode();
                                registered.set("agent", agent);
                                registered.set("definition", definitionNode);
                                agents.put(agent.path("id").asText(), registered);
                                response = registered;
                            }
                        } else if (path.startsWith("/api/v1/agents/")) {
                            response =
                                    agents.get(
                                            path.substring("/api/v1/agents/".length())
                                                    .replace("/definition", ""));
                            if (response == null) {
                                status = 404;
                                response = json(Map.of());
                            }
                        } else if (path.equals("/api/v1/chats")) {
                            chats.incrementAndGet();
                            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                            String id = UUID.randomUUID().toString();
                            identities.put(
                                    id,
                                    "namespace:"
                                            + body.path("tenant").asText()
                                            + ":"
                                            + body.path("namespace").asText());
                            events.put(id, ConfigurationStore.JSON.createArrayNode());
                            response =
                                    json(
                                            Map.of(
                                                    "chat",
                                                    Map.of(
                                                            "id",
                                                            id,
                                                            "sessionId",
                                                            id,
                                                            "runtimeSessionId",
                                                            id)));
                            if (failChat) status = 503;
                        } else if (path.endsWith("/turns")) {
                            turns.incrementAndGet();
                            String id = path.split("/")[4];
                            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                            if (body.path("message").asText().equals("unknown")) {
                                status = 503;
                            } else {
                                var raw = events.get(id);
                                add(
                                        raw,
                                        "user.message",
                                        Map.of("text", body.path("message").asText()));
                                add(
                                        raw,
                                        "session.run_started",
                                        Map.of("run_id", UUID.randomUUID().toString()));
                                status = 202;
                                response =
                                        json(
                                                Map.of(
                                                        "status",
                                                        "running",
                                                        "privateReceipt",
                                                        "PRIVATE_RECEIPT"));
                            }
                        } else if (path.startsWith("/api/sessions/") && path.endsWith("/events")) {
                            String id = path.split("/")[3];
                            if (!Objects.equals(
                                    identities.get(id),
                                    x.getRequestHeaders().getFirst("X-Builder-Internal-User"))) {
                                status = 403;
                            } else if (x.getRequestMethod().equals("POST")) {
                                cancels.incrementAndGet();
                                response = json(Map.of("accepted", true));
                            } else response = events.get(id);
                        } else if (path.startsWith("/api/v1/sessions/")
                                && path.endsWith("/events")) {
                            response = json(Map.of("events", List.of()));
                        } else status = 404;
                        var bytes = ConfigurationStore.JSON.writeValueAsBytes(response);
                        x.sendResponseHeaders(status, bytes.length);
                        x.getResponseBody().write(bytes);
                        x.close();
                    } catch (Exception failure) {
                        x.close();
                    }
                });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        links =
                new ExecutionLinks(
                        db,
                        store,
                        compiler,
                        new OfficialServiceClient(base, "controlled")
                                .dynamicScopes("test")
                                .runtime(base, "controlled-internal-token-at-least-32-characters"));
        granted = new GrantedExperienceExecution(store, links);
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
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
        var nativePi = new GrantedExperienceExecution.Grant(owner, grant.applicationId(), 2L,
                pi.path("contentSha256").asText(), grant.publicationId(), "pi-coding-agent-1.10.0");
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> granted.currentFiles(nativePi, first)).getMessage());
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> granted.createSession(nativePi, first, "no-switch")).getMessage());
        assertEquals("SESSION_ENGINE_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> PublishedExecution.requireSessionEngine(changed, nativePi.engine(), "pi-agent-java-0.1.0"))
                .getMessage());
        assertTrue(agents.isEmpty());
        assertEquals(0, chats.get());
    }

    static void add(ArrayNode raw, String type, Map<String, Object> payload) {
        raw.add(
                json(
                        Map.of(
                                "id",
                                UUID.randomUUID().toString(),
                                "type",
                                type,
                                "seq",
                                raw.size() + 1,
                                "createdAt",
                                System.currentTimeMillis(),
                                "payload",
                                payload)));
    }

    String session(JsonNode sent) {
        return sent.path("sessionId").asText();
    }

    ArrayNode raw(String sid) throws Exception {
        return events.get(links.session(first, sid).path("officialRuntimeSessionId").asText());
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
        assertEquals(2, agents.size());
        assertEquals(2, new HashSet<>(identities.values()).size());
        assertEquals(2, turns.get());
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
        assertEquals(2, turns.get());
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
        var unsafe =
                new ExecutionLinks(
                        db,
                        store,
                        compiler,
                        new OfficialServiceClient(base, "controlled", scopes)
                                .dynamicScopes("test"));
        assertEquals(
                "GRANTED_RUNTIME_REQUIRES_ISOLATED_SCOPE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        unsafe.createGrantedSession(
                                                owner, first, grant.applicationId(), 1, "static"))
                        .getMessage());
        assertEquals(0, chats.get());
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
        failRegistration = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> granted.createSession(grant, first, "preparation"));
        assertEquals(0, chats.get());
        failRegistration = false;
        granted.createSession(grant, first, "preparation");
        assertEquals(1, chats.get());
        failChat = true;
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> granted.createSession(grant, first, "lost-chat"));
        int before = chats.get();
        failChat = false;
        assertEquals(
                "SESSION_PROVISIONING_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.createSession(grant, first, "lost-chat"))
                        .getMessage());
        assertEquals(before, chats.get());
        assertEquals(
                "DELIVERY_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.send(grant, first, null, "unknown", "lost-turn"))
                        .getMessage());
        int dispatched = turns.get();
        assertEquals(
                "DELIVERY_RESULT_UNKNOWN",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> granted.send(grant, first, null, "unknown", "lost-turn"))
                        .getMessage());
        assertEquals(dispatched, turns.get());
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
        assertEquals(0, cancels.get());
        assertEquals(
                "cancel_requested", granted.cancel(grant, first, sid, run).path("status").asText());
        assertEquals(1, cancels.get());
        add(
                raw,
                "session.error",
                Map.of("error", Map.of("code", "PRIVATE_CODE", "message", "PRIVATE_STACK_TRACE")));
        assertFalse(
                granted.publicEvents(grant, first, sid, "8", run).toString().contains("PRIVATE"));
    }
}
