package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class PublishedExecutionTest {
    private static final Map<String, String> ENGINES =
            Map.of("pi", "pi-agent-java-0.1.0", "google-adk", "google-adk-java-1.16.0");
    public @TempDir Path pins;
    public Jdbc db;
    public ConfigurationStore store;
    public Resources resources;
    public Accounts.Actor actor;
    public AgentPublications publications;
    PublishedExecution published;
    public ExecutionLinks execution;
    HttpServer server;
    public String app;
    public AtomicInteger turns = new AtomicInteger(), cancelled = new AtomicInteger();
    public boolean failObservation = false;
    volatile boolean failRegistration = false, failChat = false;
    Map<String, JsonNode> agents = new ConcurrentHashMap<>();
    public Map<String, ArrayNode> events = new ConcurrentHashMap<>();

    public @BeforeEach void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000308", "Controlled-published-only", "Channel tests");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Channel tests",
                        "19900000308",
                        "Test");
        store = new ConfigurationStore(ds);
        resources = new Resources(db, new byte[32], Set.of());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    try {
                        String path = x.getRequestURI().getPath();
                        String runtime = x.getRequestHeaders().getFirst("X-Studio-Agent-Runtime");
                        JsonNode response = ConfigurationStore.JSON.createObjectNode();
                        int status = 200;
                        if (path.equals("/api/v1/agents") && failRegistration) {
                            x.sendResponseHeaders(503, 2);
                            x.getResponseBody().write("{}".getBytes());
                            x.close();
                            return;
                        }
                        if (path.equals("/api/v1/runtimes")) {
                            response = node(Map.of(
                                    "sessionIsolation", "off",
                                    "runtimes", ENGINES.entrySet().stream().map(entry -> Map.of(
                                            "id", entry.getKey(), "engineId", entry.getValue(),
                                            "enabled", true, "available", true)).toList()));
                        } else if (path.equals("/api/v1/agents")) {
                            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                            var definition = (ObjectNode) body.path("definition").deepCopy();
                            definition.put("version", 1);
                            var agent = (ObjectNode) body.deepCopy();
                            agent.remove("definition");
                            agent.put("status", "active");
                            if (runtime != null && ENGINES.containsKey(runtime))
                                agent.put("runtime", runtime).put("engine", ENGINES.get(runtime));
                            var registered = ConfigurationStore.JSON.createObjectNode();
                            registered.set("agent", agent);
                            registered.set("definition", definition);
                            agents.put(agent.path("id").asText(), registered);
                            response = registered;
                        } else if (path.startsWith("/api/v1/agents/")) {
                            response =
                                    agents.get(
                                            path.substring("/api/v1/agents/".length())
                                                    .replace("/definition", ""));
                            if (response == null) {
                                status = 404;
                                response = node(Map.of());
                            }
                        } else if (path.equals("/api/v1/chats")) {
                            String id = UUID.randomUUID().toString();
                            events.put(id, ConfigurationStore.JSON.createArrayNode());
                            if (failChat) status = 500;
                            response =
                                    node(
                                            Map.of(
                                                    "chat",
                                                    Map.of(
                                                            "id",
                                                            id,
                                                            "sessionId",
                                                            id,
                                                            "runtimeSessionId",
                                                            id)));
                            if (runtime != null && ENGINES.containsKey(runtime)) {
                                var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                                var agent = agents.get(body.path("agentId").asText()).path("agent");
                                if (!runtime.equals(agent.path("runtime").asText())) status = 409;
                                ((ObjectNode) response.path("chat"))
                                        .put("agentId", agent.path("id").asText())
                                        .put("runtime", runtime)
                                        .put("engine", ENGINES.get(runtime));
                            }
                        } else if (path.endsWith("/turns")) {
                            turns.incrementAndGet();
                            String id = path.split("/")[4];
                            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                            if (body.path("message").asText().equals("unknown")) {
                                x.close();
                                return;
                            }
                            var raw = events.get(id);
                            String run = UUID.randomUUID().toString();
                            raw.add(
                                    node(
                                            Map.of(
                                                    "type",
                                                    "user.message",
                                                    "seq",
                                                    raw.size() + 1,
                                                    "createdAt",
                                                    System.currentTimeMillis(),
                                                    "payload",
                                                    Map.of(
                                                            "text",
                                                            body.path("message").asText()))));
                            raw.add(
                                    node(
                                            Map.of(
                                                    "type",
                                                    "session.run_started",
                                                    "seq",
                                                    raw.size() + 1,
                                                    "createdAt",
                                                    System.currentTimeMillis(),
                                                    "payload",
                                                    Map.of("run_id", run))));
                            status = 202;
                            response = node(Map.of("status", "running"));
                        } else if (path.startsWith("/api/sessions/") && path.endsWith("/events")) {
                            String id = path.split("/")[3];
                            if (x.getRequestMethod().equals("POST")) {
                                cancelled.incrementAndGet();
                                response = node(Map.of("accepted", true));
                            } else if (failObservation && turns.get() > 0) {
                                status = 503;
                            } else response = events.get(id);
                        } else status = 404;
                        byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(response);
                        x.sendResponseHeaders(status, bytes.length);
                        x.getResponseBody().write(bytes);
                        x.close();
                    } catch (Exception failure) {
                        x.close();
                    }
                });
        server.start();
        var staticResources =
                node(
                        Map.of(
                                "environmentId",
                                "test-env",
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
                                                actor.tenantId(),
                                                "workspaceId",
                                                actor.spaceId(),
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
        var scopes =
                node(
                        List.of(
                                Map.of(
                                        "tenantId",
                                        actor.tenantId(),
                                        "workspaceId",
                                        actor.spaceId(),
                                        "userId",
                                        actor.userId(),
                                        "officialTenant",
                                        "default",
                                        "officialNamespace",
                                        "controlled-channel")));
        var base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        execution =
                new ExecutionLinks(
                        ds,
                        store,
                        CompilerFixture.create(staticResources, pins),
                        new OfficialServiceClient(base, "controlled-token", scopes)
                                .runtime(base, "controlled-internal-token-at-least-32-characters"));
        publications =
                new AgentPublications(store, resources, (p, s) -> AgentPublicationsTest.receipt(s));
        published = new PublishedExecution(store, resources, execution, publications);
        app =
                store.save(actor.principal(), null, null, "create", definition("First"))
                        .path("id")
                        .asText();
    }

    public @AfterEach void stop() {
        if (server != null) server.stop(0);
    }

    public JsonNode definition(String name) throws Exception {
        var d = (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        d.put("name", name);
        var member = (ObjectNode) d.path("members").get(0);
        member.set("model", node(Map.of("id", "controlled", "revision", "1")));
        member.put("systemPrompt", "Instructions");
        return d;
    }

    public void publish(long revision, long pointer) throws Exception {
        publications.publish(
                actor,
                app,
                node(Map.of("expectedRevision", revision, "expectedDeploymentRevision", pointer)),
                "publish-" + revision);
    }

    @Test
    void plazaAndExternalDispatchOnlyThePublishedRuntimeAndRollbackRestoresIt() throws Exception {
        publications = new AgentPublications(store, resources, execution::prepareConfiguration);
        published = new PublishedExecution(store, resources, execution, publications);
        store.save(actor.principal(), app, 1L, "pi", ((ObjectNode) definition("Pi")).put("runtime", "pi"));
        publish(2, 0);
        var pi = published.current(actor, app);
        String deployment = pi.at("/deployment/id").asText();
        assertEquals(ENGINES.get("pi"), pi.path("engine").asText());
        var first = published.sendPlaza(actor, null, "hello", "first", deployment, null, true);
        String session = first.path("sessionId").asText();
        assertEquals(ENGINES.get("pi"), execution.session(actor.principal(), session).path("engine").asText());
        published.sendPlaza(actor, session, "next", "next", deployment, null, true);

        store.save(actor.principal(), app, 2L, "adk",
                ((ObjectNode) definition("ADK")).put("runtime", "google-adk"));
        var external = published.send(actor, app, null, "before", "before", true);
        String original = external.path("sessionId").asText();
        assertEquals(ENGINES.get("pi"), execution.session(actor.principal(), original).path("engine").asText());
        publish(3, 1);
        var second = published.sendPlaza(actor, null, "adk", "adk", deployment, null, true);
        assertEquals(ENGINES.get("google-adk"),
                execution.session(actor.principal(), second.path("sessionId").asText()).path("engine").asText());
        assertThrows(ConfigurationStore.Failure.class,
                () -> published.sendPlaza(actor, session, "old", "old", deployment, null, true));
        published.send(actor, app, original, "continue", "continue", true);
        var fresh = published.send(actor, app, null, "after", "after", true);
        assertEquals(ENGINES.get("google-adk"),
                execution.session(actor.principal(), fresh.path("sessionId").asText()).path("engine").asText());
        publications.rollback(actor, deployment,
                node(Map.of("releaseId", pi.at("/release/id").asText(), "expectedRevision", 2)), "rollback");
        var restored = published.sendPlaza(actor, null, "again", "again", deployment, null, true);
        assertEquals(ENGINES.get("pi"),
                execution.session(actor.principal(), restored.path("sessionId").asText()).path("engine").asText());
        assertEquals(7, turns.get());
    }

    @Test
    void enabledExternalChannelCannotDispatchAnUnpublishedDraft() throws Exception {
        publications.channels(true, false, true);
        var failure =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> published.send(actor, app, null, "hello", "draft-external", true));
        assertEquals(409, failure.status);
        assertEquals("AGENT_NOT_PUBLISHED", failure.getMessage());
        assertTrue(agents.isEmpty());
        assertTrue(events.isEmpty());
        assertEquals(0, turns.get());
    }

    @Test
    void onlyFormalPointerExecutesAndRetriesKeepOriginalVersionAfterNewPublication()
            throws Exception {
        assertEquals(
                "AGENT_NOT_PUBLISHED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> published.send(actor, app, null, "hello", "first"))
                        .getMessage());
        assertEquals(0, turns.get());
        publish(1, 0);
        store.save(actor.principal(), app, 1L, "edit", definition("Second"));
        var first = published.send(actor, app, null, "hello", "first");
        String session = first.path("sessionId").asText();
        assertTrue(first.path("accepted").asBoolean());
        assertEquals(
                1,
                execution
                        .session(actor.principal(), session)
                        .path("configurationRevision")
                        .asLong());
        assertFalse(first.path("run").isNull());
        publish(2, 1);
        var replay = published.send(actor, app, null, "hello", "first");
        assertEquals(session, replay.path("sessionId").asText());
        assertEquals(1, turns.get());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> published.send(actor, app, null, "different", "first"))
                        .status);
        var newer = published.send(actor, app, null, "new", "new");
        assertEquals(
                2,
                execution
                        .session(actor.principal(), newer.path("sessionId").asText())
                        .path("configurationRevision")
                        .asLong());
        published.send(actor, app, session, "continue", "continue");
        assertEquals(
                1,
                execution
                        .session(actor.principal(), session)
                        .path("configurationRevision")
                        .asLong());
    }

    @Test
    void scopeAndRunOwnershipAreEnforcedBeforeDispatchOrCancellation() throws Exception {
        publish(1, 0);
        var sent = published.send(actor, app, null, "hello", "first");
        String session = sent.path("sessionId").asText(),
                run = sent.path("run").path("id").asText();
        var other =
                new Accounts.Actor(
                        UUID.randomUUID().toString(),
                        actor.spaceId(),
                        actor.tenantId(),
                        "admin",
                        "admin",
                        true,
                        "",
                        "other",
                        "19900000999",
                        "Test");
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> published.runs(other, app, session))
                        .status);
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        published.cancel(
                                                actor, app, session, UUID.randomUUID().toString()))
                        .status);
        assertEquals(0, cancelled.get());
        assertEquals(run, published.run(actor, app, session, run).path("id").asText());
        assertFalse(node(published.events(actor, app, session, run, "0")).path("items").isEmpty());
        published.cancel(actor, app, session, run);
        assertEquals(1, cancelled.get());
        db.tx(
                c -> {
                    update(c, "UPDATE studio_iam_user_view SET disabled=TRUE WHERE id=?", actor.userId());
                    return null;
                });
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> published.send(actor, app, session, "blocked", "blocked"))
                        .status);
        assertEquals(1, turns.get());
    }

    @Test
    void unknownDispatchDoesNotAutomaticallyReplayAndObservationFailureKeepsAcknowledgement()
            throws Exception {
        publish(1, 0);
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> published.send(actor, app, null, "unknown", "lost"))
                        .status);
        int before = turns.get();
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> published.send(actor, app, null, "unknown", "lost"))
                        .status);
        assertEquals(before, turns.get());
        // For a new session: pre-send cursor succeeds, then the post-ack read fails.
        failObservation = false;
        var first = published.send(actor, app, null, "safe", "safe");
        String session = first.path("sessionId").asText();
        failObservation = true;
        var replay = published.send(actor, app, session, "safe", "safe");
        assertTrue(replay.path("accepted").asBoolean());
        assertTrue(replay.path("run").isNull());
        assertEquals("unavailable", replay.path("observationStatus").asText());
        assertEquals(before + 1, turns.get());
    }

    @Test
    void anUnpublishedDebugSessionCannotBypassThePublicationBoundary() throws Exception {
        var link = execution.createSession(actor.principal(), app, 1, "debug");
        assertEquals(
                "SESSION_CONFIGURATION_NOT_PUBLISHED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        published.send(
                                                actor,
                                                app,
                                                link.path("id").asText(),
                                                "hello",
                                                "not-published"))
                        .getMessage());
        assertEquals(0, turns.get());
    }

    @Test
    void mobileEventsExposeOnlyUserOutputAndRealStatusWithoutDebugPayloads() throws Exception {
        publish(1, 0);
        var sent = published.send(actor, app, null, "hello", "consumer");
        String session = sent.path("sessionId").asText(),
                run = sent.path("run").path("id").asText();
        String official =
                execution
                        .session(actor.principal(), session)
                        .path("officialRuntimeSessionId")
                        .asText();
        var raw = events.get(official);
        raw.add(
                node(
                        Map.of(
                                "type",
                                "span.model_request_start",
                                "seq",
                                3,
                                "payload",
                                Map.of("request", Map.of("system", "PRIVATE_SYSTEM_PROMPT")))));
        raw.add(
                node(
                        Map.of(
                                "type",
                                "agent.message",
                                "seq",
                                4,
                                "createdAt",
                                System.currentTimeMillis(),
                                "payload",
                                Map.of("text", "Visible answer"))));
        raw.add(
                node(
                        Map.of(
                                "type",
                                "session.status_idle",
                                "seq",
                                5,
                                "createdAt",
                                System.currentTimeMillis(),
                                "payload",
                                Map.of())));
        raw.add(
                node(
                        Map.of(
                                "type",
                                "agent.tool_result",
                                "seq",
                                6,
                                "payload",
                                Map.of("input", "PRIVATE_TOOL_INPUT"))));
        var safe = published.publicEvents(actor, app, session, "0", run);
        String encoded = safe.toString();
        assertFalse(encoded.contains("PRIVATE_SYSTEM_PROMPT"));
        assertFalse(encoded.contains("PRIVATE_TOOL_INPUT"));
        assertFalse(encoded.contains("officialEvent"));
        assertTrue(encoded.contains("Visible answer"));
        assertEquals("6", safe.path("nextCursor").asText());
        assertEquals("succeeded", safe.at("/run/status").asText());
        assertEquals(3, safe.path("items").size());
        assertTrue(published.publicEvents(actor, app, session, "6", run).path("items").isEmpty());
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        published.publicEvents(
                                                actor,
                                                app,
                                                session,
                                                "0",
                                                UUID.randomUUID().toString()))
                        .status);
    }

    @Test
    void independentMobileHistoryReadsOnlyItsBoundSessionAndSafeRunFields() throws Exception {
        publish(1, 0);
        String parentToken = Passwords.token(), parentHash = Passwords.digest(parentToken);
        actor =
                new Accounts.Actor(
                        actor.userId(),
                        actor.spaceId(),
                        actor.tenantId(),
                        actor.role(),
                        actor.tenantRole(),
                        actor.platformAdmin(),
                        parentHash,
                        actor.displayName(),
                        actor.phone(),
                        actor.workspaceName());
        db.tx(
                c -> {
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_auth_session_view (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                            parentHash,
                            actor.userId(),
                            actor.spaceId(),
                            now + 86400000,
                            now);
                    return null;
                });
        var experience = new MobileExperienceApi(resources, published);
        var doc = (ObjectNode) new MobileHomesTest().doc("Mobile");
        doc.put("applicationId", app);
        var h = experience.homes.save(actor, null, null, "mobile-home", doc);
        String home = h.path("id").asText();
        experience.homes.publish(
                actor,
                home,
                "mobile-publish",
                node(Map.of("versionId", h.path("versionId").asText(), "expectedRevision", 1)));
        var sent =
                experience.send(
                        actor,
                        home,
                        "mobile-run",
                        node(Map.of("input", "hello", "applicationId", app)));
        String session = sent.path("sessionId").asText();
        var channels =
                new MobileChannelApi(
                        resources,
                        experience,
                        Set.of("http://127.0.0.1:5173"),
                        Set.of("http://127.0.0.1:5176"));
        String nonce = "history-nonce-123456";
        var ticket =
                channels.issue(
                        actor,
                        "http://127.0.0.1:5173",
                        "1",
                        node(
                                Map.of(
                                        "homeId",
                                        home,
                                        "audienceOrigin",
                                        "http://127.0.0.1:5176",
                                        "nonce",
                                        nonce)));
        String token =
                channels.exchange(
                                "http://127.0.0.1:5176",
                                "1",
                                node(
                                        Map.of(
                                                "ticket",
                                                ticket.path("ticket").asText(),
                                                "nonce",
                                                nonce)))
                        .path("accessToken")
                        .asText();
        var channelServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        channelServer.createContext(
                "/",
                x -> {
                    int status;
                    Object body;
                    try {
                        var result = channels.handleChannel(x);
                        status = result.status();
                        body = result.body();
                    } catch (ConfigurationStore.Failure error) {
                        status = error.status;
                        body = Map.of("code", error.getMessage());
                    } catch (Exception error) {
                        status = 500;
                        body = Map.of("code", "TEST_HANDLER_FAILURE");
                    }
                    byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(body);
                    x.sendResponseHeaders(status, bytes.length);
                    x.getResponseBody().write(bytes);
                    x.close();
                });
        channelServer.start();
        try {
            var client = java.net.http.HttpClient.newHttpClient();
            String url =
                    "http://127.0.0.1:"
                            + channelServer.getAddress().getPort()
                            + "/api/mobile/channel/sessions/";
            var response =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(URI.create(url + session))
                                    .header("Authorization", "Bearer " + token)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            var body = ConfigurationStore.JSON.readTree(response.body());
            assertEquals(session, body.path("sessionId").asText());
            assertEquals(home, body.at("/presentation/homeId").asText());
            assertEquals(1, body.path("runs").size());
            assertFalse(response.body().contains("definition"));
            assertFalse(response.body().contains("officialEvent"));
            assertFalse(response.body().contains("receipt"));
            var foreign =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            URI.create(url + UUID.randomUUID()))
                                    .header("Authorization", "Bearer " + token)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(404, foreign.statusCode());
            String runId = sent.at("/run/id").asText();
            var legacyCards =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            URI.create(url + session + "/cards?runId=" + runId))
                                    .header("Authorization", "Bearer " + token)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(404, legacyCards.statusCode());

        } finally {
            channelServer.stop(0);
        }
    }

    @Test
    void mobileTicketSnapshotCannotSilentlyStartAgainstRepublishedHome() throws Exception {
        publish(1, 0);
        db.read(
                c -> {
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    return null;
                });
        var experience = new MobileExperienceApi(resources, published);
        var doc = (ObjectNode) new MobileHomesTest().doc("First home");
        doc.put("applicationId", app);
        var h = experience.homes.save(actor, null, null, "home-create", doc);
        String home = h.path("id").asText();
        experience.homes.publish(
                actor,
                home,
                "home-publish",
                node(Map.of("versionId", h.path("versionId").asText(), "expectedRevision", 1)));
        var snapshot = experience.homes.presentation(actor, home);
        var input = node(Map.of("input", "hello", "applicationId", app));
        var accepted = experience.send(actor, home, "original", input, snapshot);
        String session = accepted.path("sessionId").asText();
        assertEquals(1, turns.get());
        doc.put("title", "Changed home");
        var changed = experience.homes.save(actor, home, 1L, "home-edit", doc);
        experience.homes.publish(
                actor,
                home,
                "home-republish",
                node(
                        Map.of(
                                "versionId",
                                changed.path("versionId").asText(),
                                "expectedRevision",
                                2)));
        var failure =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () -> experience.send(actor, home, "new-request", input, snapshot));
        assertEquals(409, failure.status);
        assertEquals("MOBILE_PRESENTATION_CHANGED", failure.getMessage());
        assertEquals(1, turns.get());
        // A durable prior request remains resumable after republish; no duplicate turn.
        assertEquals(
                session,
                experience
                        .send(actor, home, "original", input, snapshot)
                        .path("sessionId")
                        .asText());
        assertEquals(1, turns.get());
        assertEquals(
                snapshot.path("versionId"),
                experience.binding(actor, home, session).at("/presentation/versionId"));
    }
}
