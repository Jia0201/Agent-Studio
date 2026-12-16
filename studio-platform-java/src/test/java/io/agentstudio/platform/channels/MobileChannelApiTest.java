package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.http.PlatformServer;
import io.agentstudio.platform.http.WorkbenchFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

class MobileChannelApiTest {
    static final String PARENT = "http://127.0.0.1:5173",
            CHILD = "http://127.0.0.1:5176",
            OTHER = "http://127.0.0.1:5199",
            NONCE = "random-test-nonce-123456";
    Jdbc db;
    Accounts accounts;
    Resources resources;
    Accounts.Actor actor;
    MobileChannelApi channels;
    MobileExperienceApi experience;
    String home, app, parentToken;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    c.createStatement()
                            .execute(
                                    "CREATE ALIAS JSON_VALUE FOR"
                                        + " 'io.agentstudio.platform.channels.MobileHomesTest.jsonValue'");
                    return null;
                });
        accounts = new Accounts(db, true);
        var ids = accounts.bootstrap("19900000508", "Controlled-mobile-only", "Mobile ticket test");
        parentToken = Passwords.token();
        String hash = Passwords.digest(parentToken);
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        hash,
                        "Mobile ticket test",
                        "19900000508",
                        "Test");
        db.tx(
                c -> {
                    long now = System.currentTimeMillis();
                    update(
                            c,
                            "INSERT INTO studio_auth_session_view (token_hash,user_id,space_id,expires_at,last_seen,revoked) VALUES (?,?,?,?,?,FALSE)",
                            hash,
                            actor.userId(),
                            actor.spaceId(),
                            now + 86400000,
                            now);
                    return null;
                });
        resources = new Resources(db, new byte[32], Set.of());
        experience = new MobileExperienceApi(resources, null);
        channels =
                new MobileChannelApi(resources, experience, Set.of(PARENT), Set.of(CHILD, OTHER));
        var store = new ConfigurationStore(ds);
        var saved =
                store.save(
                        actor.principal(),
                        null,
                        null,
                        "create",
                        ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION));
        app = saved.path("id").asText();
        new AgentPublications(store, resources, (p, s) -> AgentPublicationsTest.receipt(s))
                .publish(
                        actor,
                        app,
                        node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)),
                        "publish");
        var doc =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("kind", "mobile_home")
                        .put("name", "Home")
                        .put("applicationId", app)
                        .put("style", "chatgpt")
                        .put("title", "Title")
                        .put("description", "")
                        .put("inputPlaceholder", "Message")
                        .put("showHistory", true)
                        .put("showAttachments", false)
                        .put("showVoice", false);
        doc.putArray("questions");
        doc.putArray("cardVersionIds");
        var h = experience.homes.save(actor, null, null, "home", doc);
        home = h.path("id").asText();
        experience.homes.publish(
                actor,
                home,
                "home-publish",
                node(Map.of("versionId", h.path("versionId").asText(), "expectedRevision", 1)));
    }

    JsonNode request() {
        return node(Map.of("homeId", home, "audienceOrigin", CHILD, "nonce", NONCE));
    }

    JsonNode issue() throws Exception {
        return channels.issue(actor, PARENT, "1", request());
    }

    JsonNode exchange(JsonNode ticket) throws Exception {
        return channels.exchange(
                CHILD, "1", node(Map.of("ticket", ticket.path("ticket").asText(), "nonce", NONCE)));
    }

    @Test
    void hashesOnlyAndConsumptionTokenCannotActAsAccountOrBootstrapTicket() throws Exception {
        var ticket = issue();
        assertTrue(
                Instant.parse(ticket.path("expiresAt").asText())
                        .isBefore(Instant.now().plusSeconds(65)));
        var access = exchange(ticket);
        String token = access.path("accessToken").asText();
        assertTrue(
                Instant.parse(access.path("expiresAt").asText())
                        .isBefore(Instant.now().plusSeconds(905)));
        assertEquals(home, access.at("/presentation/homeId").asText());
        assertEquals(app, access.at("/presentation/applicationId").asText());
        assertNull(accounts.authenticate(token));
        assertNotNull(accounts.authenticate(parentToken));
        var bodies = db.read(c -> rows(c, "SELECT body_json FROM studio_res_version_view"));
        for (var row : bodies) {
            assertFalse(text(row, "body_json").contains(token));
            assertFalse(text(row, "body_json").contains(ticket.path("ticket").asText()));
            assertFalse(text(row, "body_json").contains(parentToken));
        }
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        channels.authenticate(
                                                "Bearer " + ticket.path("ticket").asText(),
                                                CHILD,
                                                "GET",
                                                null))
                        .status);
        assertEquals(
                409, assertThrows(ConfigurationStore.Failure.class, () -> exchange(ticket)).status);
    }

    @Test
    void originlessReadWorksButWrongOriginWritesMissingCsrfAndNonceAreRejected() throws Exception {
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.issue(actor, OTHER, "1", request()))
                        .status);
        var ticket = issue();
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        channels.exchange(
                                                OTHER,
                                                "1",
                                                node(
                                                        Map.of(
                                                                "ticket",
                                                                ticket.path("ticket").asText(),
                                                                "nonce",
                                                                NONCE))))
                        .status);
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        channels.exchange(
                                                CHILD,
                                                "1",
                                                node(
                                                        Map.of(
                                                                "ticket",
                                                                ticket.path("ticket").asText(),
                                                                "nonce",
                                                                "wrong-nonce-123456"))))
                        .status);
        String bearer = "Bearer " + exchange(ticket).path("accessToken").asText();
        assertEquals(
                actor.userId(), channels.authenticate(bearer, null, "GET", null).actor().userId());
        assertEquals(
                app,
                channels.authenticate(bearer, CHILD, "GET", null)
                        .claims()
                        .path("applicationId")
                        .asText());
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.authenticate(bearer, OTHER, "GET", null))
                        .status);
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.authenticate(bearer, null, "POST", "1"))
                        .status);
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.authenticate(bearer, CHILD, "POST", null))
                        .status);
        assertNotNull(channels.authenticate(bearer, CHILD, "POST", "1"));
    }

    @Test
    void revokedParentAndRemovedMembershipInvalidateEveryConsumptionRequest() throws Exception {
        String bearer = "Bearer " + exchange(issue()).path("accessToken").asText();
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_auth_session_view SET revoked=TRUE WHERE token_hash=?",
                            actor.sessionHash());
                    return null;
                });
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.authenticate(bearer, null, "GET", null))
                        .status);
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_auth_session_view SET revoked=FALSE WHERE token_hash=?",
                            actor.sessionHash());
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND"
                                    + " user_id=?",
                            actor.spaceId(),
                            actor.userId());
                    return null;
                });
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.authenticate(bearer, CHILD, "POST", "1"))
                        .status);
    }

    @Test
    void expiredTicketsAndScopeMismatchCannotBeExchanged() throws Exception {
        var ticket = issue();
        String id =
                MobileChannelApi.identifier(
                        MobileChannelApi.TICKET, Passwords.digest(ticket.path("ticket").asText()));
        db.tx(
                c -> {
                    var claims =
                            (ObjectNode)
                                    resources.get(
                                            c, actor, MobileChannelApi.TICKET, id, null, false);
                    claims.put("expiresAt", 0);
                    update(
                            c,
                            "UPDATE studio_res_version_view SET body_json=? WHERE resource_id=?"
                                    + " AND revision=1",
                            document(c, json(claims)),
                            id);
                    return null;
                });
        assertEquals(
                401, assertThrows(ConfigurationStore.Failure.class, () -> exchange(ticket)).status);
        var bad = (ObjectNode) request();
        bad.put("applicationId", UUID.randomUUID().toString());
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.issue(actor, PARENT, "1", bad))
                        .status);
        var disabled = new MobileChannelApi(resources, experience, Set.of(), Set.of());
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> disabled.issue(actor, PARENT, "1", request()))
                        .status);
    }

    @Test
    void concurrentExchangeConsumesExactlyOnce() throws Exception {
        var ticket = issue();
        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try {
            var futures = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++)
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    start.await();
                                    try {
                                        exchange(ticket);
                                        return 200;
                                    } catch (ConfigurationStore.Failure failure) {
                                        return failure.status;
                                    }
                                }));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var statuses = new ArrayList<Integer>();
            for (var f : futures) statuses.add(f.get(10, TimeUnit.SECONDS));
            Collections.sort(statuses);
            assertEquals(List.of(200, 409), statuses);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void httpConsumptionNeverUsesCookiesAndHasNoManagementOrDebugRoute() throws Exception {
        var accountApi = new WorkbenchFixture(accounts, resources, Set.of(PARENT), false);
        accountApi.mobileChannel = channels;
        try (var server =
                new PlatformServer(
                        0, new ConfigurationStore(db.source), Map.of(), null, accountApi.build())) {
            server.start();
            var client = java.net.http.HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.port();
            var bootstrap =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(base + "/api/mobile/bootstrap-tickets"))
                            .header("Origin", PARENT)
                            .header("X-Studio-Request", "1")
                            .header("Content-Type", "application/json")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(request())));
            assertEquals(
                    401,
                    client.send(
                                    bootstrap.build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            var issued =
                    client.send(
                            bootstrap.header("Cookie", "studio_session=" + parentToken).build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, issued.statusCode(), issued.body());
            var ticket = ConfigurationStore.JSON.readTree(issued.body());
            var exchangeRequest =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(base + "/api/mobile/channel/exchange"))
                            .header("Origin", CHILD)
                            .header("Content-Type", "application/json")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(
                                                    Map.of(
                                                            "ticket",
                                                            ticket.path("ticket").asText(),
                                                            "nonce",
                                                            NONCE))));
            assertEquals(
                    403,
                    client.send(
                                    exchangeRequest.build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            var exchanged =
                    client.send(
                            exchangeRequest.header("X-Studio-Request", "1").build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, exchanged.statusCode(), exchanged.body());
            String token =
                    ConfigurationStore.JSON.readTree(exchanged.body()).path("accessToken").asText();
            var read =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base + "/api/mobile/channel/presentation"))
                                    .header("Authorization", "Bearer " + token)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, read.statusCode());
            assertEquals(
                    home, ConfigurationStore.JSON.readTree(read.body()).path("homeId").asText());
            assertFalse(read.body().contains(token));
            var files = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create(base + "/api/mobile/channel/agent-session-files"));
            assertEquals(401, client.send(files.GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode());
            var capability = client.send(files.header("Authorization", "Bearer " + token).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, capability.statusCode());
            assertFalse(ConfigurationStore.JSON.readTree(capability.body()).path("enabled").asBoolean(true));
            var cookie =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(
                                                    base + "/api/mobile/channel/presentation"))
                                    .header("Cookie", "studio_session=" + parentToken)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(401, cookie.statusCode());
            var debug =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(base + "/api/mobile/channel/debug"))
                                    .header("Authorization", "Bearer " + token)
                                    .GET()
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(404, debug.statusCode());
            var override =
                    client.send(
                            java.net.http.HttpRequest.newBuilder(
                                            java.net.URI.create(base + "/api/mobile/channel/runs"))
                                    .header("Authorization", "Bearer " + token)
                                    .header("Origin", CHILD)
                                    .header("X-Studio-Request", "1")
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            java.net.http.HttpRequest.BodyPublishers.ofString(
                                                    json(
                                                            Map.of(
                                                                    "input",
                                                                    "hello",
                                                                    "applicationId",
                                                                    UUID.randomUUID().toString()))))
                                    .build(),
                            java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(400, override.statusCode());
        }
    }
}
