package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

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

    JsonNode key() throws Exception {
        return consumers.issueIntegrationKey(
                owner,
                publicId,
                "integration",
                node(Map.of("name", "Controlled customer backend")));
    }

    void customerMode() throws Exception {
        long revision = experiences.owned(owner, publicId).path("revision").asLong();
        experiences.publish(
                owner,
                publicId,
                node(
                        Map.of(
                                "expectedRevision",
                                Long.toString(revision),
                                "accessMode",
                                "customer",
                                "embedOrigins",
                                List.of())),
                "customer-mode");
    }

    JsonNode ticket(JsonNode key, String user, String nonce, String request) throws Exception {
        return consumers.customerTicket(
                publicId,
                key.path("integrationKey").asText(),
                node(Map.of("externalUserId", user, "nonce", nonce, "audienceOrigin", H5)),
                request);
    }

    JsonNode exchange(JsonNode ticket) throws Exception {
        return consumers.exchange(
                ticket.path("ticket").asText(), ticket.path("nonce").asText(), H5);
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
    void customerTicketsAreScopedStableSingleUseAndNeverBecomePlatformAccounts() throws Exception {
        customerMode();
        var integration = key();
        var one = ticket(integration, "alice", NONCE, "alice-one");
        assertEquals(one, ticket(integration, "alice", NONCE, "alice-one"));
        var alice = exchange(one);
        var bob = exchange(ticket(integration, "bob", NONCE, "bob-one"));
        var again = exchange(ticket(integration, "alice", NONCE, "alice-two"));
        assertEquals(alice.path("consumerId"), again.path("consumerId"));
        assertNotEquals(alice.path("consumerId"), bob.path("consumerId"));
        assertEquals(
                409, assertThrows(ConfigurationStore.Failure.class, () -> exchange(one)).status);
        assertNull(accounts.authenticate(alice.path("accessToken").asText()));
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        consumers.authenticate(
                                                "Bearer "
                                                        + integration
                                                                .path("integrationKey")
                                                                .asText(),
                                                H5))
                        .status);
        assertEquals(
                403,
                assertThrows(ConfigurationStore.Failure.class, () -> consumers.guest(publicId, H5))
                        .status);
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ticket(integration, "mallory", NONCE, "alice-one"))
                        .status);
    }

    @Test
    void integrationKeysAndSignedIssuanceReceiptsContainNoPlainCredentials() throws Exception {
        customerMode();
        var integration = key();
        assertEquals(integration, key());
        var one = ticket(integration, "private-external-user", NONCE, "customer");
        var access = exchange(one);
        for (var row :
                resources.db.read(
                        c -> rows(c, "SELECT body_json FROM studio_res_version_view"))) {
            String value = text(row, "body_json");
            for (String raw :
                    List.of(
                            integration.path("integrationKey").asText(),
                            one.path("ticket").asText(),
                            access.path("accessToken").asText(),
                            "private-external-user")) assertFalse(value.contains(raw));
        }
        for (var row :
                resources.db.read(
                        c -> rows(c, "SELECT response_json FROM studio_biz_request_view"))) {
            String value = text(row, "response_json");
            assertFalse(value.contains(integration.path("integrationKey").asText()));
            assertFalse(value.contains(one.path("ticket").asText()));
        }
        var listed = consumers.integrationKeys(owner, publicId);
        assertEquals(1, listed.path("items").size());
        assertFalse(listed.toString().contains("tokenHash"));
        assertFalse(listed.toString().contains(integration.path("integrationKey").asText()));
    }

    @Test
    void revocationUnpublishAndDisabledOwnerTakeEffectOnExistingCredentials() throws Exception {
        customerMode();
        var integration = key();
        var access = exchange(ticket(integration, "alice", NONCE, "alice"));
        consumers.revokeIntegrationKey(owner, publicId, integration.path("id").asText());
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(access), H5))
                        .status);
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> ticket(integration, "alice", NONCE, "again"))
                        .status);
        var another =
                consumers.issueIntegrationKey(
                        owner, publicId, "second", node(Map.of("name", "Second")));
        var token = exchange(ticket(another, "alice", NONCE, "another"));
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
    void previewRemainsBoundToLoginWhileCustomerModeDoesNotRequirePublisherLogin()
            throws Exception {
        var input =
                node(
                        Map.of(
                                "audienceOrigin",
                                H5,
                                "nonce",
                                NONCE,
                                "expectedRevision",
                                Long.toString(
                                        experiences
                                                .owned(owner, publicId)
                                                .path("revision")
                                                .asLong())));
        var preview = consumers.previewTicket(owner, publicId, input, "preview");
        var token = exchange(preview);
        assertEquals("preview", consumers.authenticate(bearer(token), H5).identityKind());
        assertNotEquals(owner.userId(), consumers.authenticate(bearer(token), H5).id());
        customerMode();
        var external = exchange(ticket(key(), "alice", NONCE, "external"));
        accounts.logout(owner);
        assertEquals(
                401,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(token), H5))
                        .status);
        assertEquals("customer", consumers.authenticate(bearer(external), H5).identityKind());
    }

    @Test
    void crossExperienceKeysAndManagementOwnersAreRejected() throws Exception {
        var other =
                experiences.create(
                        owner,
                        node(
                                Map.of(
                                        "name",
                                        "Other",
                                        "homeId",
                                        fixture.home,
                                        "applicationId",
                                        fixture.app)),
                        "other");
        String otherId = other.at("/experience/id").asText();
        experiences.publish(
                owner,
                otherId,
                node(
                        Map.of(
                                "expectedRevision",
                                "1",
                                "accessMode",
                                "customer",
                                "embedOrigins",
                                List.of())),
                "other-publish");
        var integration = key();
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        consumers.customerTicket(
                                                otherId,
                                                integration.path("integrationKey").asText(),
                                                node(
                                                        Map.of(
                                                                "externalUserId",
                                                                "alice",
                                                                "nonce",
                                                                NONCE,
                                                                "audienceOrigin",
                                                                H5)),
                                                "cross"))
                        .status);
        for (var outsider :
                List.of(
                        new Accounts.Actor(
                                "other",
                                owner.spaceId(),
                                owner.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                owner.userId(),
                                "other",
                                owner.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                owner.userId(),
                                owner.spaceId(),
                                "other",
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""))) {
            assertThrows(
                    ConfigurationStore.Failure.class,
                    () ->
                            consumers.issueIntegrationKey(
                                    outsider, publicId, "wrong", node(Map.of("name", "Wrong"))));
            assertThrows(
                    ConfigurationStore.Failure.class,
                    () ->
                            consumers.revokeIntegrationKey(
                                    outsider, publicId, integration.path("id").asText()));
        }
    }

    @Test
    void ticketNonceAndAudienceCannotBeReboundAndExpiredAccessIsDenied() throws Exception {
        customerMode();
        var t = ticket(key(), "alice", NONCE, "ticket");
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        consumers.exchange(
                                                t.path("ticket").asText(),
                                                "different-nonce-123456",
                                                H5))
                        .status);
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.exchange(t.path("ticket").asText(), NONCE, OTHER))
                        .status);
        var access = exchange(t);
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
    void concurrentExchangeCreatesOnlyOneAccessCredential() throws Exception {
        customerMode();
        var t = ticket(key(), "alice", NONCE, "ticket");
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var results = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++)
                results.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    try {
                                        exchange(t);
                                        return 200;
                                    } catch (ConfigurationStore.Failure e) {
                                        return e.status;
                                    }
                                }));
            start.countDown();
            var statuses = new ArrayList<Integer>();
            for (var result : results) statuses.add(result.get(10, TimeUnit.SECONDS));
            Collections.sort(statuses);
            assertEquals(List.of(200, 409), statuses);
            assertEquals(1, resources.list(owner, ExperienceConsumers.ACCESS).size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void ownerPermissionAndAccessModeChangesInvalidateExistingGuest() throws Exception {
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
        customerMode();
        assertEquals(
                403,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.authenticate(bearer(access), H5))
                        .status);
    }

    @Test
    void previewRejectsChangedOrNumericRevisionAndExpiredTicket() throws Exception {
        var input = node(Map.of("audienceOrigin", H5, "nonce", NONCE, "expectedRevision", "1"));
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> consumers.previewTicket(owner, publicId, input, "stale"))
                        .status);
        assertEquals(
                400,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        consumers.previewTicket(
                                                owner,
                                                publicId,
                                                node(
                                                        Map.of(
                                                                "audienceOrigin",
                                                                H5,
                                                                "nonce",
                                                                NONCE,
                                                                "expectedRevision",
                                                                2)),
                                                "numeric"))
                        .status);
        customerMode();
        var t = ticket(key(), "alice", NONCE, "ticket");
        String id =
                ExperienceConsumers.identifier(
                        ExperienceConsumers.TICKET, Passwords.digest(t.path("ticket").asText()));
        resources.db.tx(
                c -> {
                    var claims =
                            (ObjectNode)
                                    resources.get(
                                            c, owner, ExperienceConsumers.TICKET, id, null, false);
                    Resources.strip(claims);
                    claims.put("expiresAt", 0);
                    resources.save(c, owner, ExperienceConsumers.TICKET, id, claims, 1L);
                    return null;
                });
        assertEquals(401, assertThrows(ConfigurationStore.Failure.class, () -> exchange(t)).status);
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
