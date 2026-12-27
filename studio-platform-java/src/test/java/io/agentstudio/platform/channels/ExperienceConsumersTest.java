package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import org.junit.jupiter.api.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

class ExperienceConsumersTest {
    static final String H5 = "http://127.0.0.1:5181",
            OTHER = "http://127.0.0.1:5199",
            NONCE = "controlled-consumer-nonce-12345";
    MobileChannelApiTest fixture;
    Resources resources;
    Accounts accounts;
    Accounts.Actor owner;
    ExperienceApplications experiences;
    ExperienceConsumers consumers;
    String publicId;

    @BeforeEach
    void setup() throws Exception {
        fixture = new MobileChannelApiTest();
        fixture.setup();
        resources = fixture.resources;
        accounts = fixture.accounts;
        owner = fixture.actor;
        experiences =
                new ExperienceApplications(
                        resources,
                        new ConfigurationStore(fixture.db.source),
                        H5,
                        () -> true,
                        () -> true);
        var created =
                experiences.create(
                        owner,
                        node(
                                Map.of(
                                        "name",
                                        "Controlled experience",
                                        "homeId",
                                        fixture.home,
                                        "applicationId",
                                        fixture.app)),
                        "experience");
        publicId = created.at("/experience/id").asText();
        experiences.publish(
                owner,
                publicId,
                node(
                        Map.of(
                                "expectedRevision",
                                "1",
                                "accessMode",
                                "public",
                                "embedOrigins",
                                List.of("https://host.example"))),
                "publish");
        consumers = new ExperienceConsumers(resources, accounts, experiences, Set.of(H5, OTHER));
    }

    String bearer(JsonNode token) {
        return "Bearer " + token.path("accessToken").asText();
    }

    void disablePublication() throws Exception {
        experiences.unpublish(owner, publicId, node(Map.of("expectedRevision", "2")), "offline");
    }

    @Test
    void twoGuestsHaveIndependentIdentityAndWorkAfterPublisherLogout() throws Exception {
        var a = consumers.guest(publicId, H5);
        var b = consumers.guest(publicId, H5);
        var first = consumers.authenticate(bearer(a), H5);
        var second = consumers.authenticate(bearer(b), H5);
        assertNotEquals(first.id(), second.id());
        assertNotEquals(owner.userId(), first.runtimePrincipal().userId());
        assertEquals(owner.tenantId(), first.runtimePrincipal().tenantId());
        assertEquals(owner.userId(), first.snapshot().owner().userId());
        assertNull(accounts.authenticate(a.path("accessToken").asText()));
        assertEquals(first.id(), consumers.authenticate(bearer(a), null).id());
        accounts.logout(owner);
        assertEquals(first.id(), consumers.authenticate(bearer(a), H5).id());
        assertTrue(
                Instant.parse(a.path("expiresAt").asText())
                        .isBefore(Instant.now().plusSeconds(905)));
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(a), OTHER))
                        .status);
    }

    @Test
    void unpublishStopsExistingAccess() throws Exception {
        var token = consumers.guest(publicId, H5);
        long rev = experiences.owned(owner, publicId).path("revision").asLong();
        experiences.unpublish(
                owner, publicId, node(Map.of("expectedRevision", Long.toString(rev))), "offline");
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(token), H5))
                        .status);
    }

    @Test
    void existingConsumerIdentityUsesLatestPublicationForNewSessions() throws Exception {
        var old = consumers.guest(publicId, H5);
        var first = consumers.authenticate(bearer(old), H5);
        long revision = experiences.owned(owner, publicId).path("revision").asLong();
        experiences.publish(
                owner,
                publicId,
                node(
                        Map.of(
                                "expectedRevision",
                                Long.toString(revision),
                                "accessMode",
                                "public",
                                "embedOrigins",
                                List.of())),
                "v2");
        assertEquals(1, first.snapshot().publication().path("version").asInt());
        assertEquals(
                2,
                consumers
                        .authenticate(bearer(old), H5)
                        .snapshot()
                        .publication()
                        .path("version")
                        .asInt());
        assertEquals(
                2,
                consumers
                        .authenticate(bearer(consumers.guest(publicId, H5)), H5)
                        .snapshot()
                        .publication()
                        .path("version")
                        .asInt());
        assertEquals(first.id(), consumers.authenticate(bearer(old), H5).id());
    }

    @Test
    void previewOpensDirectlyAndRequiresAnActiveLogin() throws Exception {
        var input = node(Map.of("audienceOrigin", H5, "expectedRevision", "2"));
        JsonNode access;
        try (var timing = JdbcTiming.begin()) {
            access = consumers.previewAccess(owner, publicId, input, "preview");
            assertEquals(1, timing.borrows());
            assertTrue(timing.statements() <= 4, "preview statements=" + timing.statements());
        }
        assertFalse(access.has("ticket"));
        assertEquals(publicId, access.path("experienceId").asText());
        assertTrue(access.at("/presentation/document").isObject());
        assertEquals("preview", consumers.authenticate(bearer(access), H5).identityKind());
        assertEquals(400, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.previewAccess(owner, publicId,
                        ((ObjectNode) input.deepCopy()).put("nonce", NONCE), "old")).status);
        accounts.logout(owner);
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.previewAccess(owner, publicId, input, "preview")).status);
        assertEquals(1, previewCount());
    }

    private long previewCount() throws Exception {
        return resources.db.read(c -> number(one(c, """
                SELECT COUNT(*) AS total FROM studio_experience_preview_access
                 WHERE tenant_id=? AND space_id=? AND owner_id=? AND experience_id=?
                """, owner.tenantId(), owner.spaceId(), owner.userId(), publicId), "total"));
    }

    @Test
    void previewBlocksWrongAudienceRebindingAndRevocationAndReplaysOnlyTheSameRequest() throws Exception {
        var input = node(Map.of("audienceOrigin", H5, "expectedRevision", "2"));
        var issued = consumers.previewAccess(owner, publicId, input, "same");
        var again = consumers.previewAccess(owner, publicId, input, "same");
        assertTrue(issued.equals(again));
        var changed = node(Map.of("audienceOrigin", OTHER, "expectedRevision", "2"));
        assertEquals(409, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.previewAccess(owner, publicId, changed, "same")).status);
        assertEquals(1, previewCount());
        var access = issued;
        var row = resources.db.read(c -> one(c, "SELECT * FROM studio_experience_preview_access WHERE experience_id=?", publicId));
        for (var field : row.values()) {
            String value = Objects.toString(field);
            assertFalse(value.contains(access.get("accessToken").asText()));
        }
        assertEquals(403, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.authenticate(bearer(access), OTHER)).status);
        resources.db.tx(c -> update(c, "UPDATE studio_experience_preview_access SET is_revoked=1 WHERE experience_id=?", publicId));
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.authenticate(bearer(access), H5)).status);
    }

    @Test
    void previewRejectsExpiredAccessAndChangedDraft() throws Exception {
        var input = node(Map.of("audienceOrigin", H5, "expectedRevision", "2"));
        var access = consumers.previewAccess(owner, publicId, input, "expired");
        resources.db.tx(c -> update(c, "UPDATE studio_experience_preview_access SET access_until=0 WHERE experience_id=?", publicId));
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.authenticate(bearer(access), H5)).status);
        assertEquals(409, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.previewAccess(owner, publicId, input, "expired")).status);
        disablePublication();
        assertEquals(409, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.previewAccess(owner, publicId, input, "stale")).status);
        assertEquals(1, previewCount());
    }

    @Test
    void previewRemainsBoundToLoginWhilePublicGuestsDoNotRequirePublisherLogin()
            throws Exception {
        var input =
                node(
                        Map.of(
                                "audienceOrigin",
                                H5,
                                "expectedRevision",
                                Long.toString(
                                        experiences
                                                .owned(owner, publicId)
                                                .path("revision")
                                                .asLong())));
        var token = consumers.previewAccess(owner, publicId, input, "preview");
        try (var timing = JdbcTiming.begin()) {
            assertEquals("preview", consumers.authenticate(bearer(token), H5).identityKind());
            assertTrue(timing.statements() <= 2, "preview access=" + timing.statements());
        }
        assertNotEquals(owner.userId(), consumers.authenticate(bearer(token), H5).id());
        var external = consumers.guest(publicId, H5);
        accounts.logout(owner);
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(token), H5))
                        .status);
        assertEquals("guest", consumers.authenticate(bearer(external), H5).identityKind());
    }

    @Test
    void guestExpiryIsEnforced() throws Exception {
        var access = consumers.guest(publicId, H5);
        String id =
                ExperienceConsumers.identifier(
                        ExperienceConsumers.ACCESS,
                        Passwords.digest(access.path("accessToken").asText()));
        resources.db.tx(
                c -> {
                    var claims =
                            (ObjectNode)
                                    resources.get(
                                            c, owner, ExperienceConsumers.ACCESS, id, null, false);
                    Resources.strip(claims);
                    claims.put("expiresAt", 0);
                    resources.save(c, owner, ExperienceConsumers.ACCESS, id, claims, 1L);
                    return null;
                });
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(access), H5))
                        .status);
    }

    @Test
    void concurrentPreviewRetriesReturnTheSameAccess() throws Exception {
        var input = node(Map.of("audienceOrigin", H5, "expectedRevision", "2"));
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var results = new ArrayList<Future<JsonNode>>();
            for (int i = 0; i < 2; i++) results.add(pool.submit(() -> {
                start.await();
                return consumers.previewAccess(owner, publicId, input, "retry");
            }));
            start.countDown();
            assertTrue(results.get(0).get(10, TimeUnit.SECONDS).equals(results.get(1).get(10, TimeUnit.SECONDS)));
            assertEquals(1, previewCount());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ownerPermissionAndUnsupportedPublicationsInvalidateExistingGuest() throws Exception {
        var access = consumers.guest(publicId, H5);
        resources.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND"
                                    + " user_id=?",
                            owner.spaceId(),
                            owner.userId());
                    return null;
                });
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(access), H5))
                        .status);
        resources.db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=TRUE WHERE space_id=? AND"
                                    + " user_id=?",
                            owner.spaceId(),
                            owner.userId());
                    return null;
                });
        // A previously restricted publication must never become publicly accessible.
        resources.db.tx(c -> {
            var current = experiences.owned(owner, publicId);
            var updated = experiences.body(current);
            ((ObjectNode) updated.get("publication")).put("accessMode", "customer");
            return resources.save(c, owner, ExperienceApplications.KIND, publicId, updated, current.path("revision").asLong());
        });
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class,
                () -> consumers.authenticate(bearer(access), H5)).status);
        assertEquals(404, assertThrows(ConfigurationStore.Failure.class, () -> consumers.guest(publicId, H5)).status);
        assertEquals("offline", experiences.detail(owner, publicId).at("/experience/status").asText());
        assertFalse(experiences.detail(owner, publicId).has("publication"));
    }

    @Test
    void previewRejectsChangedOrNumericRevision() throws Exception {
        var input = node(Map.of("audienceOrigin", H5, "expectedRevision", "1"));
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.previewAccess(owner, publicId, input, "stale"))
                        .status);
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        consumers.previewAccess(
                                                owner,
                                                publicId,
                                                node(
                                                        Map.of(
                                                                "audienceOrigin",
                                                                H5,
                                                                "expectedRevision",
                                                                2)),
                                                "numeric"))
                        .status);
    }

    @Test
    void publicHttpEntryUsesOriginNotCookieAndDoesNotAcceptInjectedVisitorId() throws Exception {
        var api = new ExperienceConsumerApi(consumers);
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api",
                x -> {
                    try {
                        var result = api.handlePublic(x);
                        if (result == null) result = api.handleManagement(x, owner);
                        if (result == null)
                            result = new HttpApi.Result(404, Map.of("error", "NOT_HANDLED"));
                        byte[] body = ConfigurationStore.JSON.writeValueAsBytes(result.body());
                        x.sendResponseHeaders(result.status(), body.length);
                        x.getResponseBody().write(body);
                    } catch (ConfigurationStore.Failure e) {
                        byte[] body =
                                ConfigurationStore.JSON.writeValueAsBytes(
                                        Map.of("error", e.getMessage()));
                        x.sendResponseHeaders(e.status, body.length);
                        x.getResponseBody().write(body);
                    } catch (Exception e) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        server.start();
        try {
            var client = java.net.http.HttpClient.newHttpClient();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            for (String path : List.of("/api/mobile/experiences/" + publicId + "/customer-tickets",
                    "/api/mobile/experience-channel/exchange", "/api/studio/experiences/" + publicId + "/preview-tickets",
                    "/api/studio/experiences/" + publicId + "/integration-keys",
                    "/api/studio/experiences/" + publicId + "/integration-keys/" + publicId + "/revoke")) {
                var removed = java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + path))
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build();
                assertEquals(404, client.send(removed, java.net.http.HttpResponse.BodyHandlers.ofString()).statusCode());
            }
            var request =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(
                                            base
                                                    + "/api/mobile/experiences/"
                                                    + publicId
                                                    + "/guest"))
                            .header("Content-Type", "application/json")
                            .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}"));
            assertEquals(
                    403,
                    client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    201,
                    client.send(
                                    request.header("Origin", H5)
                                            .header("X-Studio-Request", "1")
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    400,
                    client.send(
                                    request.POST(
                                                    java.net.http.HttpRequest.BodyPublishers
                                                            .ofString("{\"userId\":\"publisher\"}"))
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    404,
                    client.send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create(
                                                            base
                                                                    + "/api/mobile/experience-channel/sessions"))
                                            .GET()
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
        } finally {
            server.stop(0);
        }
    }
}
