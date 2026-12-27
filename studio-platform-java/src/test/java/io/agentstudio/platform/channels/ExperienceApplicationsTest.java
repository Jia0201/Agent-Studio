package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static io.agentstudio.platform.channels.ExperienceDirectoryQuery.experiences;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.RequestFields;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.nio.file.*;
import java.util.*;

public class ExperienceApplicationsTest {
    Jdbc db;
    Resources resources;
    ConfigurationStore configurations;
    Accounts.Actor actor;
    MobileHomes homes;
    AgentPublications publications;
    ExperienceApplications experiences;
    String home, agent;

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
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000731", "Controlled-experience-only", "Experience test");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Experience test",
                        "19900000731",
                        "Test");
        resources = new Resources(db, new byte[32], Set.of());
        configurations = new ConfigurationStore(ds);
        homes = new MobileHomes(resources);
        publications =
                new AgentPublications(
                        configurations, resources, (p, s) -> AgentPublicationsTest.receipt(s));
        agent =
                configurations
                        .save(
                                actor.principal(),
                                null,
                                null,
                                "agent",
                                AgentPublicationsTest.definition("Agent one"))
                        .path("id")
                        .asText();
        publications.publish(
                actor,
                agent,
                node(Map.of("expectedRevision", 1, "expectedDeploymentRevision", 0)),
                "publish-agent");
        var saved = homes.save(actor, null, null, "home", homeDocument("Home one"));
        home = saved.path("id").asText();
        homes.publish(
                actor,
                home,
                "publish-home",
                node(Map.of("versionId", saved.path("versionId").asText(), "expectedRevision", 1)));
        experiences =
                new ExperienceApplications(
                        resources,
                        configurations,
                        "http://127.0.0.1:5181",
                        () -> true,
                        () -> true);
    }

    ObjectNode homeDocument(String name) {
        var d =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("kind", "mobile_home")
                        .put("name", name)
                        .putNull("applicationId")
                        .put("style", "chatgpt")
                        .put("title", "Hello")
                        .put("description", "")
                        .put("inputPlaceholder", "Message")
                        .put("showHistory", true)
                        .put("showAttachments", false)
                        .put("showVoice", false);
        d.putArray("questions");
        d.putArray("cardVersionIds");
        return d;
    }

    JsonNode draft(String name) {
        return node(Map.of("name", name, "homeId", home, "applicationId", agent));
    }

    JsonNode publish(String id, long revision, String mode, String key) throws Exception {
        return experiences.publish(
                actor,
                id,
                node(
                        Map.of(
                                "expectedRevision",
                                Long.toString(revision),
                                "accessMode",
                                mode,
                                "embedOrigins",
                                List.of("https://customer.example"))),
                key);
    }

    @Test
    void privateGrantKeepsTheReleasedEngineWithoutChangingThePublicContract() throws Exception {
        String engine = "pi-coding-agent-1.10.0";
        configurations.save(actor.principal(), agent, 1L, "save-pi",
                ((ObjectNode) AgentPublicationsTest.definition("Pi")).put("runtime", "pi"));
        publications = new AgentPublications(configurations, resources,
                (p, s) -> ((ObjectNode) AgentPublicationsTest.receipt(s)).put("engine", engine));
        var release = publications.publish(actor, agent,
                node(Map.of("expectedRevision", 2, "expectedDeploymentRevision", 1)), "publish-pi");
        var created = experiences.create(actor, draft("Private pin"), "new");
        String id = created.at("/experience/id").asText();
        var response = publish(id, 1, "public", "publish-pin");
        assertFalse(response.path("publication").has("engine"));
        assertFalse(experiences.detail(actor, id).path("publication").has("engine"));
        var grant = ExperienceChannelApi.grant(experiences.published(id));
        assertEquals(engine, grant.engine());
        assertEquals(release.at("/release/id").asText(), grant.publicationId());
        assertEquals(2, grant.revision());
    }

    @Test
    void createSavePublishUnpublishAreVersionedIdempotentAndKeepStablePublicId() throws Exception {
        var created = experiences.create(actor, draft("First"), "create");
        String id = created.at("/experience/id").asText();
        assertEquals("draft", created.at("/experience/status").asText());
        assertEquals(json(created), json(experiences.create(actor, draft("First"), "create")));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> experiences.create(actor, draft("Other"), "create"));
        var first = publish(id, 1, "public", "publish");
        assertEquals(json(first), json(publish(id, 1, "public", "publish")));
        assertEquals("published", first.at("/experience/status").asText());
        assertEquals(1, first.at("/publication/version").asInt());
        assertFalse(first.at("/experience/hasUnpublishedChanges").asBoolean());
        String url = first.at("/publication/url").asText();
        assertTrue(url.endsWith("/e/" + id));
        var edited = experiences.saveDraft(actor, id, 2, draft("Edited"), "edit");
        assertTrue(edited.at("/experience/hasUnpublishedChanges").asBoolean());
        assertEquals(first.path("publication"), experiences.published(id).publication());
        var second = publish(id, 3, "public", "publish-second");
        assertEquals(url, second.at("/publication/url").asText());
        assertEquals(2, second.at("/publication/version").asInt());
        experiences.unpublish(actor, id, node(Map.of("expectedRevision", "4")), "offline");
        assertEquals("offline", experiences.detail(actor, id).at("/experience/status").asText());
        assertEquals(
                "EXPERIENCE_UNPUBLISHED",
                assertThrows(ConfigurationStore.Failure.class, () -> experiences.published(id))
                        .getMessage());
        assertEquals(1, first.at("/publication/version").asInt());
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> experiences.saveDraft(actor, id, 1, draft("Stale"), "stale"))
                        .status);
    }

    private JsonNode freeze(Accounts.Actor owner, String id) throws Exception {
        return db.tx(c -> {
            resources.writeContext(c, owner);
            var current = resources.get(c, owner, ExperienceApplications.KIND, id, null, true);
            return experiences.freeze(c, owner, current.path("draft"));
        });
    }

    @Test
    void snapshotReadsTheCurrentHomeOnceAndKeepsThePublishedVersionAfterEditing() throws Exception {
        String id = experiences.create(actor, draft("Preview"), "new").at("/experience/id").asText();
        JsonNode original;
        try (var timing = JdbcTiming.begin()) {
            original = freeze(actor, id);
            assertTrue(timing.statements() <= 12, "snapshot statements=" + timing.statements());
        }
        var edited = homes.save(actor, home, 1L, "edit-home", homeDocument("Unpublished"));
        assertNotEquals(edited.path("versionId"), original.path("homeVersionId"));
        var preview = freeze(actor, id);
        assertEquals(original.path("presentation"), preview.path("presentation"));
        var published = publish(id, 1, "public", "publish");
        assertEquals(original.path("homeVersionId"), published.at("/publication/homeVersionId"));
    }

    @Test
    void snapshotRejectsAnInconsistentHomePin() throws Exception {
        String id = experiences.create(actor, draft("Preview"), "new").at("/experience/id").asText();
        var edited = homes.save(actor, home, 1L, "edit-home", homeDocument("Unpublished"));
        db.tx(c -> {
            var pin = homes.pointer(c, actor, home);
            var inconsistent = node(Map.of("homeId", home, "revisionPinned", 1,
                    "versionIdPinned", edited.path("versionId").asText()));
            return resources.save(c, actor, MobileHomes.POINTER, pin.path("id").asText(),
                    inconsistent, pin.path("revision").asLong());
        });
        assertEquals("HOME_PUBLICATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> freeze(actor, id)).getMessage());
    }

    @Test
    void homeAndAgentPublicationChangesNeverMutateExistingExperienceSnapshot() throws Exception {
        String id =
                experiences.create(actor, draft("Frozen"), "create").at("/experience/id").asText();
        var original = publish(id, 1, "public", "pub").path("publication");
        var nextHome = homes.save(actor, home, 1L, "next-home", homeDocument("Home two"));
        homes.publish(
                actor,
                home,
                "publish-next-home",
                node(
                        Map.of(
                                "versionId",
                                nextHome.path("versionId").asText(),
                                "expectedRevision",
                                2)));
        configurations.save(
                actor.principal(),
                agent,
                1L,
                "next-agent",
                AgentPublicationsTest.definition("Agent two"));
        publications.publish(
                actor,
                agent,
                node(Map.of("expectedRevision", 2, "expectedDeploymentRevision", 1)),
                "publish-next-agent");
        assertEquals(original, experiences.published(id).publication());
        var preview = freeze(actor, id);
        assertEquals(2, preview.path("configurationRevision").asInt());
        assertEquals("Home two", preview.at("/presentation/document/name").asText());
        var next = publish(id, 2, "public", "pub2");
        assertEquals(2, next.at("/publication/configurationRevision").asInt());
        assertNotEquals(original.path("homeVersionId"), next.at("/publication/homeVersionId"));
    }

    @Test
    void privateScopesAndDisabledOwnerDenyAccessWithoutOwnerLoginDependency() throws Exception {
        String id =
                experiences.create(actor, draft("Private"), "create").at("/experience/id").asText();
        publish(id, 1, "public", "pub");
        assertEquals("", experiences.published(id).owner().sessionHash());
        for (var outsider :
                List.of(
                        new Accounts.Actor(
                                "other",
                                actor.spaceId(),
                                actor.tenantId(),
                                "member",
                                "member",
                                false,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                actor.userId(),
                                "other",
                                actor.tenantId(),
                                "member",
                                "member",
                                false,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                actor.userId(),
                                actor.spaceId(),
                                "other",
                                "member",
                                "member",
                                false,
                                "",
                                "",
                                "",
                                ""))) {
            assertThrows(ConfigurationStore.Failure.class, () -> experiences.owned(outsider, id));
            assertThrows(ConfigurationStore.Failure.class, () -> freeze(outsider, id));
            assertThrows(
                    ConfigurationStore.Failure.class, () -> experiences.list(outsider, experiences(Map.of())));
        }
        db.tx(
                c -> {
                    update(
                            c,
                            "UPDATE studio_org_space_member_view SET enabled=FALSE WHERE space_id=? AND"
                                    + " user_id=?",
                            actor.spaceId(),
                            actor.userId());
                    return null;
                });
        assertEquals(
                "EXPERIENCE_OWNER_UNAVAILABLE",
                assertThrows(ConfigurationStore.Failure.class, () -> experiences.published(id))
                        .getMessage());
    }

    @Test
    void paginationFiltersAndMissingBaseNeverFabricatePublicUrl() throws Exception {
        experiences.create(actor, draft("A 100%"), "a");
        experiences.create(actor, draft("B"), "b");
        var page = experiences.list(actor, experiences(Map.of("pageSize", "1")));
        assertEquals(2, page.path("total").asInt());
        assertEquals(1, page.path("items").size());
        assertEquals(1, experiences.list(actor, experiences(Map.of("search", "%"))).path("total").asInt());
        assertThrows(ConfigurationStore.Failure.class, () -> experiences(Map.of("page", "0")));
        var disabled = new ExperienceApplications(resources, configurations, null);
        String id =
                disabled.create(actor, draft("No public host"), "disabled")
                        .at("/experience/id")
                        .asText();
        assertFalse(disabled.list(actor, experiences(Map.of())).at("/capabilities/publish").asBoolean());
        assertEquals(
                "EXPERIENCE_PUBLIC_BASE_UNCONFIGURED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        disabled.publish(
                                                actor,
                                                id,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                "1",
                                                                "accessMode",
                                                                "public",
                                                                "embedOrigins",
                                                                List.of())),
                                                "pub"))
                        .getMessage());
        assertFalse(disabled.detail(actor, id).has("publication"));
    }

    @Test
    void legacyBoundHomeCannotBeOverriddenByDifferentAgent() throws Exception {
        String other =
                configurations
                        .save(
                                actor.principal(),
                                null,
                                null,
                                "other-agent",
                                AgentPublicationsTest.definition("Other"))
                        .path("id")
                        .asText();
        var bound = homeDocument("Bound").put("applicationId", agent);
        var saved = homes.save(actor, home, 1L, "bound", bound);
        homes.publish(
                actor,
                home,
                "bound-pub",
                node(Map.of("versionId", saved.path("versionId").asText(), "expectedRevision", 2)));
        assertEquals(
                "HOME_APPLICATION_MISMATCH",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        experiences.create(
                                                actor,
                                                node(
                                                        Map.of(
                                                                "name",
                                                                "Bad",
                                                                "homeId",
                                                                home,
                                                                "applicationId",
                                                                other)),
                                                "bad"))
                        .getMessage());
        String id = experiences.create(actor, draft("Good"), "good").at("/experience/id").asText();
        assertEquals(
                agent, freeze(actor, id).path("applicationId").asText());
        assertEquals(agent, homes.get(actor, home).at("/document/applicationId").asText());
    }

    @Test
    void publishWithoutPublishedHomeOrAgentIsRejectedAndDraftRemains() throws Exception {
        var unpublished =
                homes.save(actor, null, null, "unpublished-home", homeDocument("Unpublished"));
        String id =
                experiences
                        .create(
                                actor,
                                node(
                                        Map.of(
                                                "name",
                                                "Pending",
                                                "homeId",
                                                unpublished.path("id").asText(),
                                                "applicationId",
                                                agent)),
                                "pending")
                        .at("/experience/id")
                        .asText();
        assertEquals(
                "HOME_NOT_PUBLISHED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> publish(id, 1, "public", "pub"))
                        .getMessage());
        assertEquals(1, experiences.detail(actor, id).at("/draft/revision").asInt());
    }

    @Test
    void failedRepublishKeepsExistingPublicSnapshotAndNeverRebindsOriginalHome() throws Exception {
        String id =
                experiences.create(actor, draft("Stable"), "create").at("/experience/id").asText();
        var stable = publish(id, 1, "public", "first").path("publication");
        var missing = homes.save(actor, null, null, "pending-home", homeDocument("Pending home"));
        var edit =
                node(
                        Map.of(
                                "name",
                                "Pending draft",
                                "homeId",
                                missing.path("id").asText(),
                                "applicationId",
                                agent));
        experiences.saveDraft(actor, id, 2, edit, "edit");
        assertEquals(
                "HOME_NOT_PUBLISHED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> publish(id, 3, "public", "fail"))
                        .getMessage());
        assertEquals(stable, experiences.published(id).publication());
        assertEquals("Pending draft", experiences.detail(actor, id).at("/draft/name").asText());
        assertTrue(homes.get(actor, home).at("/document/applicationId").isNull());
    }

    @Test
    void sharedInputContractsAndOriginRefinementsMatchTypescript() throws Exception {
        var cases =
                ConfigurationStore.JSON.readTree(
                        Files.readString(
                                Path.of(
                                        "../studio-contracts/fixtures/experience-applications.json")));
        for (var sample : cases) {
            var validator =
                    switch (sample.path("schema").asText()) {
                        case "draft" -> experiences.draftContract;
                        case "publish" -> experiences.publishContract;
                        default -> experiences.unpublishContract;
                    };
            assertEquals(
                    sample.path("wireValid").asBoolean(),
                    validator.valid(sample.path("input")),
                    sample.path("name").asText());
            if (!sample.path("schema").asText().equals("draft")
                    && sample.path("wireValid").asBoolean()) {
                boolean valid = true;
                try {
                    RequestFields.expectedRevision(sample.path("input"));
                    for (var origin : sample.at("/input/embedOrigins"))
                        ExperienceApplications.origin(origin.asText());
                } catch (ConfigurationStore.Failure invalid) {
                    valid = false;
                }
                assertEquals(sample.path("valid").asBoolean(), valid, sample.path("name").asText());
            }
        }
    }

    @Test
    void actualResponsesMatchSharedSchemasAndCapabilityReadinessIsNotAssumed() throws Exception {
        var detail =
                new io.agentstudio.contracts.ContractValidator("experience-detail.schema.json");
        var page = new io.agentstudio.contracts.ContractValidator("experience-page.schema.json");
        var created = experiences.create(actor, draft("Contract response"), "create");
        assertTrue(detail.valid(created));
        String id = created.at("/experience/id").asText();
        assertTrue(detail.valid(publish(id, 1, "public", "pub")));
        assertTrue(page.valid(experiences.list(actor, experiences(Map.of()))));
        var unready =
                new ExperienceApplications(resources, configurations, "http://127.0.0.1:5181");
        var capabilities = unready.list(actor, experiences(Map.of())).path("capabilities");
        assertFalse(capabilities.has("customerIdentity"));
        for (String field :
                List.of("preview", "publish", "publicVisitor", "floating"))
            assertFalse(capabilities.path(field).asBoolean());
        assertEquals(
                "EXPERIENCE_ACCESS_NOT_READY",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        unready.publish(
                                                actor,
                                                id,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                "2",
                                                                "accessMode",
                                                                "public",
                                                                "embedOrigins",
                                                                List.of())),
                                                "not-ready"))
                        .getMessage());
    }

    @Test
    void httpRoutesUseStringRevisionsAndRejectForgedPublicationFields() throws Exception {
        var boundary = new ExperienceApplicationsApi(experiences);
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                x -> {
                    try {
                        var result = boundary.handle(x, actor);
                        byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(result.body());
                        x.getResponseHeaders().set("Content-Type", "application/json");
                        x.sendResponseHeaders(result.status(), bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (ConfigurationStore.Failure e) {
                        x.sendResponseHeaders(e.status, -1);
                    } catch (Exception e) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        server.start();
        try {
            var client = java.net.http.HttpClient.newHttpClient();
            String base =
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/api/studio/experiences";
            var request =
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create(base))
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", "http-create")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(draft("HTTP"))))
                            .build();
            var response = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(201, response.statusCode());
            var detail = ConfigurationStore.JSON.readTree(response.body());
            assertTrue(detail.at("/draft/revision").isTextual());
            String id = detail.at("/experience/id").asText();
            var forged =
                    java.net.http.HttpRequest.newBuilder(
                                    java.net.URI.create(base + "/" + id + "/publish"))
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", "forged")
                            .POST(
                                    java.net.http.HttpRequest.BodyPublishers.ofString(
                                            json(
                                                    Map.of(
                                                            "expectedRevision",
                                                            "1",
                                                            "accessMode",
                                                            "public",
                                                            "embedOrigins",
                                                            List.of(),
                                                            "configurationRevision",
                                                            "99"))))
                            .build();
            assertEquals(
                    400,
                    client.send(forged, java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
            assertEquals(
                    200,
                    client.send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    java.net.URI.create(
                                                            base + "?page=1&pageSize=12"))
                                            .GET()
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.ofString())
                            .statusCode());
        } finally {
            server.stop(0);
        }
    }
}
