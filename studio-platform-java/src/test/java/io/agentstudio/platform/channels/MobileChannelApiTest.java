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

class MobileChannelApiTest {
    static final String PARENT = "http://127.0.0.1:5173",
            CHILD = "http://127.0.0.1:5176",
            OTHER = "http://127.0.0.1:5199";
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
        var ids = accounts.bootstrap("19900000508", "Controlled-mobile-only", "Mobile preview test");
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
                        "Mobile preview test",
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
        return node(Map.of("homeId", home, "audienceOrigin", CHILD));
    }

    JsonNode preview() throws Exception {
        return channels.previewAccess(actor, PARENT, "1", request());
    }

    @Test
    void onlyTheAccessHashIsStoredAndCannotActAsAnAccount() throws Exception {
        var access = preview();
        assertFalse(access.has("ticket"));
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
            assertFalse(text(row, "body_json").contains(parentToken));
        }
    }

    @Test
    void originlessReadWorksButWrongOriginAndMissingCsrfAreRejected() throws Exception {
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class,
                () -> channels.previewAccess(actor, OTHER, "1", request())).status);
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class,
                () -> channels.previewAccess(actor, PARENT, null, request())).status);
        assertEquals(400, assertThrows(ConfigurationStore.Failure.class,
                () -> channels.previewAccess(actor, PARENT, "1", ((ObjectNode) request()).put("nonce", "obsolete"))).status);
        String bearer = "Bearer " + preview().path("accessToken").asText();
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
        String bearer = "Bearer " + preview().path("accessToken").asText();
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
    void expiredAccessAndScopeMismatchAreRejected() throws Exception {
        var access = preview();
        String id =
                MobileChannelApi.identifier(
                        MobileChannelApi.ACCESS, Passwords.digest(access.path("accessToken").asText()));
        db.tx(
                c -> {
                    var claims =
                            (ObjectNode)
                                    resources.get(
                                            c, actor, MobileChannelApi.ACCESS, id, null, false);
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
                401, assertThrows(ConfigurationStore.Failure.class, () -> channels.authenticate("Bearer " + access.path("accessToken").asText(), CHILD, "GET", null)).status);
        var bad = (ObjectNode) request();
        bad.put("applicationId", UUID.randomUUID().toString());
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> channels.previewAccess(actor, PARENT, "1", bad))
                        .status);
        var disabled = new MobileChannelApi(resources, experience, Set.of(), Set.of());
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> disabled.previewAccess(actor, PARENT, "1", request()))
                        .status);
    }

    @Test
    void distinctPreviewWindowsHaveIndependentAccess() throws Exception {
        var first = preview();
        var second = preview();
        assertFalse(first.path("accessToken").equals(second.path("accessToken")));
        for (var access : List.of(first, second)) {
            String token = access.path("accessToken").asText();
            assertEquals(actor.userId(), channels.authenticate("Bearer " + token, CHILD, "GET", null).actor().userId());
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
                                    java.net.URI.create(base + "/api/mobile/preview-access"))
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
            var access = ConfigurationStore.JSON.readTree(issued.body());
            assertFalse(access.has("ticket"));
            String token = access.path("accessToken").asText();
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
