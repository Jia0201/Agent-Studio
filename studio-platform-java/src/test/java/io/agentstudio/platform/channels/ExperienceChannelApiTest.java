package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.applications.DesignDocumentsApi;
import io.agentstudio.platform.compilation.CompilerFixture;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Real platform HTTP boundary against H2 and a controlled official-service protocol fixture. No
 * browser, shared database, model vendor, or production tool is used.
 */
class ExperienceChannelApiTest {
    static final String H5 = "http://127.0.0.1:5181", PARENT = "http://127.0.0.1:5180";
    static final String PHONE = "19900000821",
            PASSWORD = "Controlled-channel-only",
            NONCE = "controlled-channel-nonce-123456";
    static final String CHANNEL = "/api/mobile/experience-channel";
    @TempDir Path pins;
    Jdbc db;
    Accounts accounts;
    Accounts.Actor owner;
    Resources resources;
    ConfigurationStore configurations;
    MobileHomes homes;
    AgentPublications publications;
    ExperienceApplications experiences;
    ExperienceConsumers consumers;
    ExecutionLinks links;
    GrantedExperienceExecution granted;
    ExperienceChannelApi channel;
    PlatformServer platform;
    HttpServer official;
    String base, applicationId, homeId, experienceId;
    HttpClient anonymous = HttpClient.newHttpClient(), manager;
    CookieManager managerCookies;
    final Map<String, JsonNode> registered = new ConcurrentHashMap<>();
    final Map<String, ArrayNode> events = new ConcurrentHashMap<>();
    final Map<String, String> officialIdentities = new ConcurrentHashMap<>();
    final AtomicInteger chats = new AtomicInteger(),
            turns = new AtomicInteger(),
            cancels = new AtomicInteger();
    boolean failCancel;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    c.createStatement().execute(io.agentstudio.platform.persistence.H2Json.INSTALL);
                    return null;
                });
        accounts = new Accounts(db, true);
        var ids = accounts.bootstrap(PHONE, PASSWORD, "Channel owner");
        owner =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Channel owner",
                        PHONE,
                        "Test");
        resources = new Resources(db, new byte[32], Set.of());
        configurations = new ConfigurationStore(ds);
        homes = new MobileHomes(resources);
        var definition =
                (ObjectNode) ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        ((ObjectNode) definition.at("/members/0"))
                .set("model", node(Map.of("id", "controlled", "revision", "1")));
        ((ObjectNode) definition.at("/members/0"))
                .put("systemPrompt", "PRIVATE_OWNER_INSTRUCTIONS");
        applicationId =
                configurations
                        .save(owner.principal(), null, null, "configuration", definition)
                        .path("id")
                        .asText();
        publications =
                new AgentPublications(
                        configurations, resources, (p, s) -> AgentPublicationsTest.receipt(s));
        publications.publish(
                owner,
                applicationId,
                node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)),
                "release");
        var home = homes.save(owner, null, null, "home", homeDocument("Home one"));
        homeId = home.path("id").asText();
        homes.publish(
                owner,
                homeId,
                "publish-home",
                node(Map.of("versionId", home.path("versionId").asText(), "expectedRevision", 1)));
        experiences =
                new ExperienceApplications(
                        resources, configurations, H5, () -> true, () -> true, () -> true);
        experienceId =
                experiences
                        .create(
                                owner,
                                node(
                                        Map.of(
                                                "name",
                                                "Controlled experience",
                                                "homeId",
                                                homeId,
                                                "applicationId",
                                                applicationId)),
                                "experience")
                        .at("/experience/id")
                        .asText();
        publish("public", "experience-release");
        consumers = new ExperienceConsumers(resources, accounts, experiences, Set.of(H5));
        startOfficialFixture();
        var catalog =
                node(
                        Map.of(
                                "environmentId",
                                "controlled-owner-environment",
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
                                                owner.spaceId(),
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
        var uri = URI.create("http://127.0.0.1:" + official.getAddress().getPort());
        links =
                new ExecutionLinks(
                        ds,
                        configurations,
                        CompilerFixture.create(catalog, pins),
                        new OfficialServiceClient(uri, "controlled")
                                .dynamicScopes("test")
                                .runtime(uri, "controlled-internal-token-at-least-32-characters"));
        startServer();
        managerCookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        manager = HttpClient.newBuilder().cookieHandler(managerCookies).build();
        login(manager, PHONE, PASSWORD);
        String loginToken =
                managerCookies.getCookieStore().getCookies().stream()
                        .filter(c -> c.getName().equals("studio_session"))
                        .findFirst()
                        .orElseThrow()
                        .getValue();
        owner = accounts.authenticate(loginToken);
        assertNotNull(owner);
    }

    private void startServer() throws Exception {
        granted = new GrantedExperienceExecution(configurations, links);
        channel = new ExperienceChannelApi(consumers, configurations, granted);
        var api = new WorkbenchFixture(accounts, resources, Set.of(PARENT), false);
        api.experienceConsumer = new ExperienceConsumerApi(consumers);
        api.experienceChannel = channel;
        api.experienceEntry = new ExperienceEntryApi(experiences);
        api.experienceApplications = new ExperienceApplicationsApi(experiences);
        platform = new PlatformServer(0, configurations, Map.of(), links, api.build());
        platform.start();
        base = "http://127.0.0.1:" + platform.port();
    }

    @AfterEach
    void stop() {
        if (platform != null) platform.close();
        if (official != null) official.stop(0);
    }

    ObjectNode homeDocument(String name) {
        var doc =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("kind", "mobile_home")
                        .put("name", name)
                        .put("applicationId", applicationId)
                        .put("style", "chatgpt")
                        .put("title", "Hello")
                        .put("description", "")
                        .put("inputPlaceholder", "Message")
                        .put("showHistory", true)
                        .put("showAttachments", false)
                        .put("showVoice", false);
        doc.putArray("questions");
        doc.putArray("cardVersionIds");
        return doc;
    }

    JsonNode publish(String mode, String key) throws Exception {
        return experiences.publish(
                owner,
                experienceId,
                node(
                        Map.of(
                                "expectedRevision",
                                Long.toString(
                                        experiences
                                                .owned(owner, experienceId)
                                                .path("revision")
                                                .asLong()),
                                "accessMode",
                                mode,
                                "embedOrigins",
                                List.of("https://customer.example"))),
                key);
    }

    void startOfficialFixture() throws Exception {
        official = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        official.createContext(
                "/",
                x -> {
                    try {
                        String path = x.getRequestURI().getPath();
                        JsonNode response = node(Map.of());
                        int status = 200;
                        if (path.startsWith("/api/v1/namespaces"))
                            response = node(Map.of("name", "controlled"));
                        else if (path.equals("/api/v1/agents")) {
                            var body =
                                    (ObjectNode)
                                            ConfigurationStore.JSON.readTree(x.getRequestBody());
                            var definition = (ObjectNode) body.path("definition").deepCopy();
                            definition.put("version", 1);
                            var agent = body.deepCopy();
                            agent.remove("definition");
                            agent.put("status", "active");
                            var value = ConfigurationStore.JSON.createObjectNode();
                            value.set("agent", agent);
                            value.set("definition", definition);
                            registered.put(agent.path("id").asText(), value);
                            response = value;
                        } else if (path.startsWith("/api/v1/agents/")) {
                            response =
                                    registered.get(
                                            path.substring("/api/v1/agents/".length())
                                                    .replace("/definition", ""));
                            if (response == null) {
                                status = 404;
                                response = node(Map.of());
                            }
                        } else if (path.equals("/api/v1/chats")) {
                            chats.incrementAndGet();
                            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                            String id = UUID.randomUUID().toString();
                            officialIdentities.put(
                                    id,
                                    "namespace:"
                                            + body.path("tenant").asText()
                                            + ":"
                                            + body.path("namespace").asText());
                            events.put(id, ConfigurationStore.JSON.createArrayNode());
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
                        } else if (path.endsWith("/turns")) {
                            turns.incrementAndGet();
                            String id = path.split("/")[4];
                            var body = ConfigurationStore.JSON.readTree(x.getRequestBody());
                            if (body.path("message").asText().equals("unknown")) status = 503;
                            else {
                                add(
                                        events.get(id),
                                        "user.message",
                                        Map.of("text", body.path("message").asText()));
                                add(
                                        events.get(id),
                                        "session.run_started",
                                        Map.of("run_id", UUID.randomUUID().toString()));
                                status = 202;
                                response =
                                        node(
                                                Map.of(
                                                        "status",
                                                        "running",
                                                        "privateReceipt",
                                                        "PRIVATE_RECEIPT"));
                            }
                        } else if (path.startsWith("/api/sessions/") && path.endsWith("/events")) {
                            String id = path.split("/")[3];
                            if (!Objects.equals(
                                    officialIdentities.get(id),
                                    x.getRequestHeaders().getFirst("X-Builder-Internal-User")))
                                status = 403;
                            else if (x.getRequestMethod().equals("POST")) {
                                cancels.incrementAndGet();
                                if (failCancel) status = 503;
                                else response = node(Map.of("accepted", true));
                            } else response = events.get(id);
                        } else if (path.startsWith("/api/v1/sessions/") && path.endsWith("/events"))
                            response = node(Map.of("events", List.of()));
                        else status = 404;
                        byte[] encoded = ConfigurationStore.JSON.writeValueAsBytes(response);
                        x.getResponseHeaders().set("Content-Type", "application/json");
                        x.sendResponseHeaders(status, encoded.length);
                        x.getResponseBody().write(encoded);
                    } catch (Exception problem) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        official.start();
    }

    static void add(ArrayNode raw, String type, Map<String, Object> payload) {
        GrantedExperienceExecutionTest.add(raw, type, payload);
    }

    HttpResponse<String> request(
            HttpClient client,
            String method,
            String path,
            Object body,
            String bearer,
            String origin,
            String key)
            throws Exception {
        var b = HttpRequest.newBuilder(URI.create(base + path));
        if (bearer != null) b.header("Authorization", "Bearer " + bearer);
        if (origin != null) b.header("Origin", origin).header("X-Studio-Request", "1");
        if (key != null) b.header("Idempotency-Key", key);
        if (body != null) b.header("Content-Type", "application/json");
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Jdbc.json(body)));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode expect(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
        return ConfigurationStore.JSON.readTree(response.body());
    }

    JsonNode management(String method, String path, Object body, String key) throws Exception {
        return expect(200, request(manager, method, path, body, null, PARENT, key));
    }

    void login(HttpClient client, String phone, String password) throws Exception {
        var challenge =
                expect(200, request(client, "GET", "/api/auth/captcha", null, null, null, null));
        expect(
                200,
                request(
                        client,
                        "POST",
                        "/api/auth/login/password",
                        Map.of(
                                "phone",
                                phone,
                                "password",
                                password,
                                "challengeId",
                                challenge.path("challengeId").asText(),
                                "captcha",
                                "T3ST"),
                        null,
                        PARENT,
                        null));
    }

    JsonNode guest() throws Exception {
        return expect(
                201,
                request(
                        anonymous,
                        "POST",
                        "/api/mobile/experiences/" + experienceId + "/guest",
                        Map.of(),
                        null,
                        H5,
                        null));
    }

    String token(JsonNode response) {
        return response.path("accessToken").asText();
    }

    JsonNode exchange(JsonNode ticket) throws Exception {
        return expect(
                200,
                request(
                        anonymous,
                        "POST",
                        CHANNEL + "/exchange",
                        Map.of(
                                "ticket",
                                ticket.path("ticket").asText(),
                                "nonce",
                                ticket.path("nonce").asText()),
                        null,
                        H5,
                        null));
    }

    JsonNode customer(String integration, String user, String key) throws Exception {
        var issued =
                expect(
                        200,
                        request(
                                anonymous,
                                "POST",
                                "/api/mobile/experiences/" + experienceId + "/customer-tickets",
                                Map.of(
                                        "externalUserId",
                                        user,
                                        "audienceOrigin",
                                        H5,
                                        "nonce",
                                        NONCE),
                                integration,
                                null,
                                key));
        return exchange(issued);
    }

    JsonNode preview() throws Exception {
        var ticket =
                management(
                        "POST",
                        "/api/studio/experiences/" + experienceId + "/preview-tickets",
                        Map.of(
                                "audienceOrigin",
                                H5,
                                "nonce",
                                NONCE,
                                "expectedRevision",
                                Long.toString(
                                        experiences
                                                .owned(owner, experienceId)
                                                .path("revision")
                                                .asLong())),
                        UUID.randomUUID().toString());
        return exchange(ticket);
    }

    HttpResponse<String> sendResponse(String access, String text, String sid, String key)
            throws Exception {
        var body = ConfigurationStore.JSON.createObjectNode().put("input", text);
        if (sid != null) body.put("sessionId", sid);
        return request(anonymous, "POST", CHANNEL + "/runs", body, access, H5, key);
    }

    JsonNode send(String access, String text, String sid, String key) throws Exception {
        return expect(202, sendResponse(access, text, sid, key));
    }

    JsonNode get(String access, String path) throws Exception {
        return expect(200, request(anonymous, "GET", CHANNEL + path, null, access, null, null));
    }

    ArrayNode raw(String access, String sid) throws Exception {
        var c = consumers.authenticate("Bearer " + access, null);
        return events.get(
                links.session(c.runtimePrincipal(), sid).path("officialRuntimeSessionId").asText());
    }

    void complete(String access, String sid, String output) throws Exception {
        add(raw(access, sid), "agent.message", Map.of("text", output));
        add(raw(access, sid), "session.status_idle", Map.of());
    }

    @Test
    void fileCapabilityRequiresCurrentConsumerAndRejectsUnavailableUploadBeforeBinding() throws Exception {
        var access = token(guest());
        var reply = request(anonymous, "GET", CHANNEL + "/agent-session-files", null, access, null, null);
        assertEquals(200, reply.statusCode());
        var capability = ConfigurationStore.JSON.readTree(reply.body());
        assertEquals(node(Map.of("enabled", false, "scriptFiles", false)), capability);
        expect(401, request(anonymous, "GET", CHANNEL + "/agent-session-files", null, null, null, null));
        var consumer = consumers.authenticate("Bearer " + access, null);
        var failed = assertThrows(ConfigurationStore.Failure.class,
                () -> channel.send(consumer, node(Map.of("input", "test", "fileAccess", true)), "with-file"));
        assertEquals(409, failed.status);
        assertEquals(0, chats.get());
    }

    @Test
    void guestDownloadUsesBoundConsumerAndRejectsAnotherGuestOfSamePublication() throws Exception {
        String a = token(guest()), b = token(guest());
        var sent = send(a, "get file", null, "download-1");
        var consumer = consumers.authenticate("Bearer " + a, null);
        platform.close();
        links = ChannelFileFixture.downloads(resources, configurations);
        startServer();
        String suffix = ChannelFileFixture.attach(resources, links, consumer.runtimePrincipal(),
                sent.path("sessionId").asText(), sent.at("/run/id").asText());
        String url = CHANNEL + "/agent-session-files" + suffix;
        var data = request(anonymous, "GET", url, null, a, null, null);
        assertEquals(200, data.statusCode());
        assertEquals("abc", data.body());
        assertEquals("private, no-store", data.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(404, request(anonymous, "GET", url, null, b, null, null).statusCode());
        assertEquals(400, request(anonymous, "GET", url + "?v=1", null, a, null, null).statusCode());
    }

    @Test
    void guestsHaveIsolatedOfficialRuntimeIdentityAndIdempotentHttpDispatch() throws Exception {
        String a = token(guest()), b = token(guest());
        var first = send(a, "hello", null, "same-key");
        String sid = first.path("sessionId").asText();
        var other = send(b, "hello", null, "same-key");
        assertNotEquals(sid, other.path("sessionId").asText());
        assertEquals(2, chats.get());
        assertEquals(2, turns.get());
        assertEquals(2, new HashSet<>(officialIdentities.values()).size());
        var consumer = consumers.authenticate("Bearer " + a, null);
        assertNotEquals(owner.userId(), consumer.runtimePrincipal().userId());
        assertDoesNotThrow(() -> UUID.fromString(consumer.id()));
        assertEquals(sid, send(a, "hello", null, "same-key").path("sessionId").asText());
        assertEquals(2, turns.get());
        expect(409, sendResponse(a, "changed", null, "same-key"));
        assertEquals(2, turns.get());
        expect(404, request(anonymous, "GET", CHANNEL + "/sessions/" + sid, null, b, null, null));
        assertEquals(1, get(a, "/sessions").path("items").size());
        expect(401, request(manager, "GET", CHANNEL + "/sessions", null, null, null, null));
        expect(401, request(anonymous, "GET", "/api/auth/me", null, a, null, null));
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> links.session(owner.principal(), sid))
                        .status);
        assertFalse(first.toString().contains("PRIVATE"));
        assertFalse(first.toString().contains("official"));
        var ids = db.read(c -> rows(c, "SELECT DISTINCT user_id FROM studio_agent_delivery_view"));
        assertEquals(2, ids.size());
        for (var row : ids) assertNotEquals(owner.userId(), text(row, "user_id"));
    }

    @Test
    void unknownDispatchRetainsSessionBindingAndCannotBeTransparentlyReplayed() throws Exception {
        String access = token(guest());
        var first = sendResponse(access, "unknown", null, "unknown-request");
        assertEquals("DELIVERY_RESULT_UNKNOWN", expect(409, first).path("code").asText());
        var sessions = get(access, "/sessions").path("items");
        assertEquals(1, sessions.size());
        String sid = sessions.get(0).path("sessionId").asText();
        assertFalse(sid.isBlank());
        assertEquals(1, chats.get());
        assertEquals(1, turns.get());
        assertEquals(sid, get(access, "/sessions/" + sid).path("sessionId").asText());
        var retry = sendResponse(access, "unknown", null, "unknown-request");
        assertEquals(first.statusCode(), retry.statusCode());
        assertEquals(1, turns.get());
        assertEquals(1, chats.get());
        expect(409, sendResponse(access, "different", null, "unknown-request"));
        assertEquals(1, turns.get());
    }

    @Test
    void customerIdentityIsStableButCannotReadOtherCustomersOrPublisherPreview() throws Exception {
        publish("customer", "customer-mode");
        var integration =
                expect(
                        201,
                        request(
                                manager,
                                "POST",
                                "/api/studio/experiences/" + experienceId + "/integration-keys",
                                Map.of("name", "Controlled customer backend"),
                                null,
                                PARENT,
                                "integration"));
        String
                a =
                        token(
                                customer(
                                        integration.path("integrationKey").asText(),
                                        "alice",
                                        "alice-one")),
                b = token(customer(integration.path("integrationKey").asText(), "bob", "bob-one"));
        String sid = send(a, "hello", null, "first").path("sessionId").asText();
        send(b, "hello", null, "first");
        String again =
                token(customer(integration.path("integrationKey").asText(), "alice", "alice-two"));
        assertEquals(sid, get(again, "/sessions").at("/items/0/sessionId").asText());
        expect(404, request(anonymous, "GET", CHANNEL + "/sessions/" + sid, null, b, null, null));
        expect(
                401,
                request(
                        anonymous,
                        "GET",
                        "/api/studio/experiences/" + experienceId + "/preview/sessions",
                        null,
                        a,
                        null,
                        null));
        expect(
                403,
                request(
                        anonymous,
                        "POST",
                        "/api/mobile/experiences/" + experienceId + "/guest",
                        Map.of(),
                        null,
                        H5,
                        null));
        expect(
                401,
                request(
                        anonymous,
                        "GET",
                        CHANNEL + "/sessions",
                        null,
                        integration.path("integrationKey").asText(),
                        null,
                        null));
        expect(
                403,
                request(
                        anonymous,
                        "POST",
                        "/api/mobile/experiences/" + experienceId + "/customer-tickets",
                        Map.of(
                                "externalUserId",
                                "in-browser",
                                "audienceOrigin",
                                H5,
                                "nonce",
                                NONCE),
                        integration.path("integrationKey").asText(),
                        H5,
                        "browser-key"));
    }

    @Test
    void publicationOnlyChangesNewSessionsAndOldSessionRetainsPresentationAndGrant()
            throws Exception {
        String access = token(guest());
        var first = send(access, "first", null, "first");
        String sid = first.path("sessionId").asText();
        complete(access, sid, "done");
        var edited =
                (ObjectNode)
                        configurations
                                .get(owner.principal(), applicationId, null)
                                .path("definition")
                                .deepCopy();
        edited.put("name", "Agent two");
        configurations.save(owner.principal(), applicationId, 1L, "agent-two", edited);
        publications.publish(
                owner,
                applicationId,
                node(Map.of("expectedRevision", 2, "expectedDeploymentRevision", 1)),
                "release-two");
        var home = homes.save(owner, homeId, 1L, "home-two", homeDocument("Home two"));
        homes.publish(
                owner,
                homeId,
                "publish-home-two",
                node(Map.of("versionId", home.path("versionId").asText(), "expectedRevision", 2)));
        publish("public", "experience-two");
        assertEquals(
                first.path("presentation"), get(access, "/sessions/" + sid).path("presentation"));
        assertEquals("Home two", get(access, "/presentation").at("/document/name").asText());
        var old = send(access, "continue old", sid, "old-next");
        assertEquals(first.path("presentation"), old.path("presentation"));
        var fresh = send(access, "new version", null, "new-session");
        assertEquals("Home two", fresh.at("/presentation/document/name").asText());
        var runtime = consumers.authenticate("Bearer " + access, null).runtimePrincipal();
        assertEquals(1, links.session(runtime, sid).path("configurationRevision").asInt());
        assertEquals(
                2,
                links.session(runtime, fresh.path("sessionId").asText())
                        .path("configurationRevision")
                        .asInt());
    }

    @Test
    void eventsExposeOnlyActualRootResultAndNoPrivateModelToolOrChildPayload()
            throws Exception {
        String access = token(guest());
        var sent = send(access, "look up order", null, "order");
        String sid = sent.path("sessionId").asText(), run = sent.at("/run/id").asText();
        var raw = raw(access, sid);
        add(raw, "span.model_request_start", Map.of("request", "PRIVATE_MODEL_CONTEXT"));
        add(raw, "agent.tool_result", Map.of("result", "PRIVATE_TOOL_OUTPUT"));
        add(
                raw,
                "agent.message",
                Map.of("text", "PRIVATE_CHILD_OUTPUT", "source", "child/session"));
        complete(
                access,
                sid,
                "订单详情如下：\n```a2ui\n{\"version\":\"1.0\",\"createSurface\":{\"surfaceId\":\"o1\"}}\n```");
        var visible = get(access, "/sessions/" + sid + "/events?after=0&runId=" + run);
        assertEquals("succeeded", visible.at("/run/status").asText());
        assertEquals(3, visible.path("items").size());
        assertFalse(visible.toString().contains("PRIVATE"));
        assertFalse(visible.toString().contains("official"));
        assertTrue(
                get(
                                access,
                                "/sessions/"
                                        + sid
                                        + "/events?after="
                                        + visible.path("nextCursor").asText()
                                        + "&runId="
                                        + run)
                        .path("items")
                        .isEmpty());
        expect(
                404,
                request(
                        anonymous,
                        "GET",
                        CHANNEL + "/sessions/" + sid + "/cards?runId=" + run,
                        null,
                        access,
                        null,
                        null));
        expect(
                404,
                request(
                        anonymous,
                        "GET",
                        CHANNEL + "/sessions/" + sid + "/events?runId=" + UUID.randomUUID(),
                        null,
                        access,
                        null,
                        null));
        expect(
                404,
                request(
                        anonymous,
                        "GET",
                        CHANNEL + "/sessions/" + sid + "/evidence?runId=" + run,
                        null,
                        access,
                        null,
                        null));
    }

    @Test
    void previewManagementListsOnlyOwnersPreviewSessionsAndCannotReachGuestEvidence()
            throws Exception {
        String guest = token(guest()), preview = token(preview());
        String outside = send(guest, "guest input", null, "guest").path("sessionId").asText(),
                inside = send(preview, "preview input", null, "preview").path("sessionId").asText();
        String attempt = UUID.randomUUID().toString();
        for (var e : raw(preview, inside))
            if (e.path("type").asText().equals("session.run_started"))
                ((ObjectNode) e.path("payload")).put("attempt_id", attempt);
        String route = "/api/studio/experiences/" + experienceId + "/preview/sessions";
        var list = management("GET", route, null, null);
        assertEquals(1, list.path("items").size());
        assertEquals(inside, list.at("/items/0/sessionId").asText());
        var managementRun = management("GET", route + "/" + inside, null, null).at("/runs/0");
        assertEquals(attempt, managementRun.path("attemptId").asText());
        assertEquals("captured", managementRun.at("/capture/attempt").asText());
        var publicSession = get(preview, "/sessions/" + inside);
        assertFalse(publicSession.toString().contains(attempt));
        assertFalse(publicSession.at("/runs/0").has("capture"));
        assertEquals(
                inside,
                management("GET", route + "/" + inside, null, null).path("sessionId").asText());
        assertTrue(
                management("GET", route + "/" + inside + "/evidence", null, null)
                        .toString()
                        .contains("PRIVATE_OWNER_INSTRUCTIONS"));
        expect(
                404,
                request(
                        manager,
                        "GET",
                        route + "/" + outside + "/evidence",
                        null,
                        null,
                        null,
                        null));
        expect(
                404,
                request(
                        anonymous,
                        "GET",
                        CHANNEL + "/sessions/" + inside,
                        null,
                        guest,
                        null,
                        null));
        expect(
                401,
                request(
                        anonymous,
                        "GET",
                        route + "/" + inside + "/evidence",
                        null,
                        preview,
                        null,
                        null));
        management(
                "POST",
                "/api/admin/members",
                Map.of("phone", "19900000822", "password", PASSWORD),
                null);
        var other =
                HttpClient.newBuilder()
                        .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                        .build();
        login(other, "19900000822", PASSWORD);
        var denied = request(other, "GET", route, null, null, null, null);
        assertTrue(Set.of(403, 404).contains(denied.statusCode()), denied.body());
        management("POST", "/api/auth/logout", Map.of(), null);
        expect(401, request(anonymous, "GET", CHANNEL + "/sessions", null, preview, null, null));
        assertEquals(outside, get(guest, "/sessions").at("/items/0/sessionId").asText());
    }

    @Test
    void previewHistoryReadsPinnedGrantEvenWhenCurrentDraftCannotBePreviewed() throws Exception {
        String access = token(preview());
        String sid =
                send(access, "historical preview", null, "before-edit").path("sessionId").asText();
        complete(access, sid, "historical output");
        String route = "/api/studio/experiences/" + experienceId + "/preview/sessions";
        var original = management("GET", route + "/" + sid, null, null);
        var publicOriginal = get(access, "/sessions/" + sid);
        var unpublished =
                homes.save(
                        owner,
                        null,
                        null,
                        "unpublished-home",
                        homeDocument("Unpublished replacement"));
        long revision = experiences.owned(owner, experienceId).path("revision").asLong();
        experiences.saveDraft(
                owner,
                experienceId,
                revision,
                node(
                        Map.of(
                                "name",
                                "Pending configuration",
                                "homeId",
                                unpublished.path("id").asText(),
                                "applicationId",
                                applicationId)),
                "change-draft");
        assertEquals(
                "HOME_NOT_PUBLISHED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> experiences.preview(owner, experienceId))
                        .getMessage());
        assertEquals(publicOriginal, get(access, "/sessions/" + sid));
        assertEquals(sid, management("GET", route, null, null).at("/items/0/sessionId").asText());
        var historical = management("GET", route + "/" + sid, null, null);
        assertEquals(original, historical);
        var evidence = management("GET", route + "/" + sid + "/evidence", null, null);
        assertEquals(1, evidence.at("/configuration/revision").asInt());
        assertTrue(evidence.toString().contains("PRIVATE_OWNER_INSTRUCTIONS"));
        assertFalse(evidence.toString().contains("Unpublished replacement"));
    }

    @Test
    void unknownCancelIsDurableAndNotReplayedOrReportedAsActuallyCancelled() throws Exception {
        String access = token(guest());
        var sent = send(access, "active", null, "active");
        String sid = sent.path("sessionId").asText(), run = sent.at("/run/id").asText();
        String route = CHANNEL + "/sessions/" + sid + "/cancel?runId=" + run;
        failCancel = true;
        assertEquals(
                "CANCEL_RESULT_UNKNOWN",
                expect(409, request(anonymous, "POST", route, Map.of(), access, H5, null))
                        .path("code")
                        .asText());
        assertEquals(1, cancels.get());
        failCancel = false;
        assertEquals(
                "CANCEL_RESULT_UNKNOWN",
                expect(409, request(anonymous, "POST", route, Map.of(), access, H5, null))
                        .path("code")
                        .asText());
        assertEquals(1, cancels.get());
        assertEquals(
                "running",
                get(access, "/sessions/" + sid + "/events?runId=" + run)
                        .at("/run/status")
                        .asText());
        assertEquals(1, turns.get());
        assertEquals(1, chats.get());
    }

    @Test
    void acknowledgedCancelReplaysReceiptWithoutRepeatingOfficialInterrupt() throws Exception {
        String access = token(guest());
        var sent = send(access, "active", null, "active");
        String sid = sent.path("sessionId").asText(), run = sent.at("/run/id").asText();
        String route = CHANNEL + "/sessions/" + sid + "/cancel?runId=" + run;
        var first = expect(200, request(anonymous, "POST", route, Map.of(), access, H5, null));
        assertEquals("cancel_requested", first.path("status").asText());
        assertEquals(1, cancels.get());
        assertEquals(
                first, expect(200, request(anonymous, "POST", route, Map.of(), access, H5, null)));
        assertEquals(1, cancels.get());
        assertEquals(
                "running",
                get(access, "/sessions/" + sid + "/events?runId=" + run)
                        .at("/run/status")
                        .asText());
        expect(
                404,
                request(
                        anonymous,
                        "POST",
                        CHANNEL + "/sessions/" + sid + "/cancel?runId=" + UUID.randomUUID(),
                        Map.of(),
                        access,
                        H5,
                        null));
        assertEquals(1, cancels.get());
    }

    @Test
    void revokedCustomerKeyStopsExistingSessionReadsCancellationAndOutstandingTicketExchange()
            throws Exception {
        publish("customer", "customer-mode");
        var integration =
                expect(
                        201,
                        request(
                                manager,
                                "POST",
                                "/api/studio/experiences/" + experienceId + "/integration-keys",
                                Map.of("name", "Revocable customer backend"),
                                null,
                                PARENT,
                                "integration"));
        String rawKey = integration.path("integrationKey").asText();
        String access = token(customer(rawKey, "alice", "alice"));
        var sent = send(access, "active", null, "active");
        String sid = sent.path("sessionId").asText(), run = sent.at("/run/id").asText();
        var outstanding =
                expect(
                        200,
                        request(
                                anonymous,
                                "POST",
                                "/api/mobile/experiences/" + experienceId + "/customer-tickets",
                                Map.of(
                                        "externalUserId",
                                        "alice",
                                        "audienceOrigin",
                                        H5,
                                        "nonce",
                                        NONCE),
                                rawKey,
                                null,
                                "outstanding"));
        management(
                "POST",
                "/api/studio/experiences/"
                        + experienceId
                        + "/integration-keys/"
                        + integration.path("id").asText()
                        + "/revoke",
                Map.of(),
                null);
        for (String route :
                List.of(
                        "/sessions",
                        "/sessions/" + sid,
                        "/sessions/" + sid + "/events?runId=" + run))
            expect(401, request(anonymous, "GET", CHANNEL + route, null, access, null, null));
        expect(401, sendResponse(access, "after revoke", sid, "after-revoke"));
        expect(
                401,
                request(
                        anonymous,
                        "POST",
                        CHANNEL + "/sessions/" + sid + "/cancel?runId=" + run,
                        Map.of(),
                        access,
                        H5,
                        null));
        expect(
                401,
                request(
                        anonymous,
                        "POST",
                        CHANNEL + "/exchange",
                        Map.of("ticket", outstanding.path("ticket").asText(), "nonce", NONCE),
                        null,
                        H5,
                        null));
        expect(
                401,
                request(
                        anonymous,
                        "POST",
                        "/api/mobile/experiences/" + experienceId + "/customer-tickets",
                        Map.of("externalUserId", "alice", "audienceOrigin", H5, "nonce", NONCE),
                        rawKey,
                        null,
                        "after-revoke-ticket"));
        assertEquals(1, turns.get());
        assertEquals(0, cancels.get());
    }

    @Test
    void sameOwnerInAnotherWorkspaceCannotReadOrCancelOriginalConsumerSession() throws Exception {
        String access = token(guest());
        var sent = send(access, "original space", null, "first");
        String sid = sent.path("sessionId").asText(), run = sent.at("/run/id").asText();
        var space =
                expect(
                        201,
                        request(
                                manager,
                                "POST",
                                "/api/tenants/" + owner.tenantId() + "/workspaces",
                                Map.of("name", "Other isolated space"),
                                null,
                                PARENT,
                                "other-space"));
        String spaceId = space.path("id").asText();
        management("POST", "/api/me/context", Map.of("workspaceId", spaceId), null);
        String login =
                managerCookies.getCookieStore().getCookies().stream()
                        .filter(c -> c.getName().equals("studio_session"))
                        .findFirst()
                        .orElseThrow()
                        .getValue();
        var other = accounts.authenticate(login);
        assertNotNull(other);
        assertEquals(owner.userId(), other.userId());
        assertNotEquals(owner.spaceId(), other.spaceId());
        expect(
                404,
                request(
                        manager,
                        "GET",
                        "/api/studio/experiences/" + experienceId + "/preview/sessions",
                        null,
                        null,
                        null,
                        null));
        var definition =
                configurations.get(owner.principal(), applicationId, null).path("definition");
        String app =
                configurations
                        .save(other.principal(), null, null, "other-agent", definition)
                        .path("id")
                        .asText();
        publications.publish(
                other,
                app,
                node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)),
                "other-agent-release");
        var doc = homeDocument("Other space home").put("applicationId", app);
        var home = homes.save(other, null, null, "other-home", doc);
        homes.publish(
                other,
                home.path("id").asText(),
                "other-home-publish",
                node(Map.of("versionId", home.path("versionId").asText(), "expectedRevision", 1)));
        String otherExperience =
                experiences
                        .create(
                                other,
                                node(
                                        Map.of(
                                                "name",
                                                "Other space experience",
                                                "homeId",
                                                home.path("id").asText(),
                                                "applicationId",
                                                app)),
                                "other-experience")
                        .at("/experience/id")
                        .asText();
        experiences.publish(
                other,
                otherExperience,
                node(
                        Map.of(
                                "expectedRevision",
                                "1",
                                "accessMode",
                                "public",
                                "embedOrigins",
                                List.of())),
                "other-experience-publish");
        String otherAccess =
                token(
                        expect(
                                201,
                                request(
                                        anonymous,
                                        "POST",
                                        "/api/mobile/experiences/" + otherExperience + "/guest",
                                        Map.of(),
                                        null,
                                        H5,
                                        null)));
        assertTrue(get(otherAccess, "/sessions").path("items").isEmpty());
        expect(
                404,
                request(
                        anonymous,
                        "GET",
                        CHANNEL + "/sessions/" + sid,
                        null,
                        otherAccess,
                        null,
                        null));
        expect(404, sendResponse(otherAccess, "wrong space", sid, "wrong-space"));
        expect(
                404,
                request(
                        anonymous,
                        "POST",
                        CHANNEL + "/sessions/" + sid + "/cancel?runId=" + run,
                        Map.of(),
                        otherAccess,
                        H5,
                        null));
        assertEquals(sid, get(access, "/sessions").at("/items/0/sessionId").asText());
        assertEquals(1, turns.get());
        assertEquals(0, cancels.get());
    }

    @Test
    void publicEntryIsMinimalAndUnpublishRevokesExistingAccessBeforeAnotherDispatch()
            throws Exception {
        var entry =
                expect(
                        200,
                        request(
                                anonymous,
                                "GET",
                                "/api/mobile/experiences/" + experienceId + "/entry",
                                null,
                                null,
                                null,
                                null));
        var keys = new HashSet<String>();
        entry.fieldNames().forEachRemaining(keys::add);
        assertEquals(Set.of("experienceId", "accessMode", "name", "embedOrigins"), keys);
        assertEquals("public", entry.path("accessMode").asText());
        assertFalse(entry.toString().contains("PRIVATE"));
        String access = token(guest());
        send(access, "hello", null, "first");
        int before = turns.get();
        String revision =
                Long.toString(experiences.owned(owner, experienceId).path("revision").asLong());
        management(
                "POST",
                "/api/studio/experiences/" + experienceId + "/unpublish",
                Map.of("expectedRevision", revision),
                "offline");
        expect(
                404,
                request(
                        anonymous,
                        "GET",
                        "/api/mobile/experiences/" + experienceId + "/entry",
                        null,
                        null,
                        null,
                        null));
        expect(404, request(anonymous, "GET", CHANNEL + "/sessions", null, access, null, null));
        expect(404, sendResponse(access, "new", null, "after-offline"));
        assertEquals(before, turns.get());
    }
}
