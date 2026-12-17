package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.applications.AgentApplicationsApi;
import io.agentstudio.platform.applications.AgentPublications;
import io.agentstudio.platform.applications.AgentPublicationsTest;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

public class StudioDirectoryApiTest {
    Jdbc db;
    ConfigurationStore store;
    Resources resources;
    Accounts.Actor actor;
    AgentPublications publications;
    StudioDirectoryApi api;
    AtomicInteger reads = new AtomicInteger();
    String agent;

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
                                        + " 'io.agentstudio.platform.http.StudioDirectoryApiTest.jsonValue'");
                    return null;
                });
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000307", "Controlled-directory-only", "目录测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "目录测试",
                        "19900000307",
                        "测试空间");
        store = new ConfigurationStore(ds);
        resources = new Resources(db, new byte[32], Set.of());
        publications =
                new AgentPublications(store, resources, (p, s) -> AgentPublicationsTest.receipt(s));
        agent =
                store.save(
                                actor.principal(),
                                null,
                                null,
                                "create",
                                definition("Published name", "bot"))
                        .path("id")
                        .asText();
        api =
                new StudioDirectoryApi(
                        db,
                        (a, s) -> {
                            reads.incrementAndGet();
                            return ConfigurationStore.JSON.createArrayNode();
                        },
                        3000);
    }

    @AfterEach
    void close() {
        api.close();
    }

    public static String jsonValue(String value, String path) throws Exception {
        return value == null
                ? null
                : ConfigurationStore.JSON.readTree(value).path(path.substring(2)).asText();
    }

    JsonNode definition(String name, String icon) throws Exception {
        var d = (ObjectNode) AgentPublicationsTest.definition(name);
        var presentation =
                d.putObject("presentation")
                        .put("versionId", UUID.randomUUID().toString())
                        .put("kind", "single")
                        .put("templateKey", "single")
                        .put("goal", "Frozen goal");
        presentation.putObject("members");
        presentation.putObject("icon").put("kind", "builtin").put("name", icon);
        return d;
    }

    JsonNode publish(int revision, int pointer, String key) throws Exception {
        return publications.publish(
                actor,
                agent,
                node(Map.of("expectedRevision", revision, "expectedDeploymentRevision", pointer)),
                key);
    }

    void session(String id, Accounts.Actor owner) throws Exception {
        db.read(
                c -> {
                    update(
                            c,
                            "INSERT INTO studio_agent_session_view"
                                + " (tenant_id,workspace_id,user_id,session_id,agent_id,configuration_revision,engine,created_at,official_session_id)"
                                + " VALUES (?,?,?,?,?,1,'agentscope-service-java-2.0.4',?,?)",
                            owner.tenantId(),
                            owner.spaceId(),
                            owner.userId(),
                            id,
                            agent,
                            "2026-11-01T00:00:00Z",
                            "official-" + id);
                    return null;
                });
    }

    JsonNode events(String id) throws Exception {
        return ConfigurationStore.JSON.readTree(
                """
[{"seq":"1","type":"user.message","payload":{"text":"Controlled input"}},
 {"seq":"2","createdAt":"2026-11-01T00:00:01Z","type":"session.run_started","payload":{"run_id":"%s"}},
 {"seq":"3","type":"agent.message","payload":{"text":"Controlled answer"}},
 {"seq":"4","type":"session.status_idle","payload":{}}]
"""
                        .formatted(id));
    }

    @Test
    void firstPaintReadsOnlyAuthorizedCountsAndReflectsPublication() throws Exception {
        var scope = WorkspaceScope.member(actor);
        var draft = node(api.homeTotals(scope));
        assertEquals(node(api.overview(actor)).get("applications"), draft.get("applications"));
        assertEquals(0, draft.at("/cards/total").asInt(-1));
        publish(1, 0, "home-publish");
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "result-card",
                                null,
                                (ObjectNode)
                                        node(
                                                Map.of(
                                                        "document", Map.of(
                                                                "kind", "result_card",
                                                                "name", "Published card"),
                                                        "publishedVersionId",
                                                        UUID.randomUUID().toString())),
                                null));
        var view = node(api.homeTotals(scope));
        assertEquals(1, view.at("/applications/published").asInt());
        assertEquals(1, view.at("/cards/published").asInt());
        assertEquals(1, view.at("/cards/total").asInt());
        var listing = new AgentApplicationsApi(store, resources, null);
        JsonNode item = node(listing.list(scope, Map.of(), true)).path("items").get(0);
        var old = (ObjectNode) node(listing.list(actor, Map.of())).path("items").get(0);
        publications.decorateAll(actor, List.of(old));
        assertEquals(old, item);
        var cardList = resources.privateLists(scope, "result-card", "application-template");
        assertEquals(resources.list(actor, "result-card"), cardList.get("result-card"));
        assertTrue(cardList.get("application-template").isEmpty());
        assertFalse(view.has("recentRuns"));
        assertEquals(0, reads.get());
        var invalid = WorkspaceScope.session("a".repeat(64));
        assertEquals(
                401,
                assertThrows(ConfigurationStore.Failure.class, () -> api.homeTotals(invalid))
                        .status);
    }

    @Test
    void draftCountAndEmptyRunHistoryAreActualAndDoNotContactRuntime() throws Exception {
        var view = node(api.overview(actor));
        assertEquals(1, view.at("/applications/total").asInt());
        assertEquals(1, view.at("/applications/draft").asInt());
        assertEquals(0, view.at("/applications/published").asInt());
        assertTrue(view.path("recentRuns").isEmpty());
        assertFalse(view.has("recentRunsError"));
        assertEquals(0, reads.get());
        assertTrue(node(api.gallery(actor)).path("items").isEmpty());
    }

    @Test
    void galleryUsesPublishedSnapshotAndRollbackWhileDraftKeepsChanging() throws Exception {
        var first = publish(1, 0, "p1");
        store.save(actor.principal(), agent, 1L, "edit", definition("Pending name", "headset"));
        var pending = node(api.overview(actor));
        assertEquals(1, pending.at("/applications/published").asInt());
        assertEquals(1, pending.at("/applications/draft").asInt());
        assertEquals("Published name", node(api.gallery(actor)).at("/items/0/name").asText());
        assertEquals("bot", node(api.gallery(actor)).at("/items/0/icon/name").asText());
        var second = publish(2, 1, "p2");
        assertEquals("Pending name", node(api.gallery(actor)).at("/items/0/name").asText());
        publications.rollback(
                actor,
                second.at("/deployment/id").asText(),
                node(Map.of("releaseId", first.at("/release/id").asText(), "expectedRevision", 2)),
                "rollback");
        assertEquals("Published name", node(api.gallery(actor)).at("/items/0/name").asText());
        assertEquals(2, store.get(actor.principal(), agent, null).path("revision").asInt());
    }

    @Test
    void countsExcludeDeletedResourcesAndNonResourceKinds() throws Exception {
        resources.agentResource(
                actor,
                node(
                        Map.of(
                                "type",
                                "skill",
                                "name",
                                "Instructions",
                                "manifest",
                                Map.of(
                                        "name",
                                        "instructions",
                                        "executionMode",
                                        "instruction_only",
                                        "scriptsDeclared",
                                        false,
                                        "instructions",
                                        "Controlled"))));
        var deleted =
                resources.agentResource(
                        actor,
                        node(
                                Map.of(
                                        "type",
                                        "skill",
                                        "name",
                                        "Deleted",
                                        "manifest",
                                        Map.of(
                                                "name",
                                                "deleted",
                                                "executionMode",
                                                "instruction_only",
                                                "scriptsDeclared",
                                                false,
                                                "instructions",
                                                "Controlled"))));
        resources.delete(actor, "agent-resource", deleted.path("id").asText());
        var view = node(api.overview(actor));
        assertEquals(1, view.at("/resources/skill").asInt());
        assertEquals(0, view.at("/resources/mcp").asInt());
    }

    @Test
    void tenantSpaceAndOwnerFiltersApplyToCountsGalleryAndRunReads() throws Exception {
        publish(1, 0, "first");
        session("own", actor);
        for (var other :
                List.of(
                        new Accounts.Actor(
                                "other",
                                actor.spaceId(),
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                actor.userId(),
                                "other",
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"),
                        new Accounts.Actor(
                                actor.userId(),
                                actor.spaceId(),
                                "other",
                                "admin",
                                "admin",
                                true,
                                "",
                                "Other",
                                "",
                                "Space"))) {
            var view = node(api.overview(other));
            assertEquals(0, view.at("/applications/total").asInt());
            assertTrue(view.path("recentRuns").isEmpty());
            assertTrue(node(api.gallery(other)).path("items").isEmpty());
        }
        assertEquals(0, reads.get());
    }

    @Test
    void actualOfficialRunIdentityInputAndFixedConfigurationNameAreProjected() throws Exception {
        session("test-session", actor);
        api.close();
        api = new StudioDirectoryApi(db, (a, s) -> events("actual-official-run"), 3000);
        store.save(actor.principal(), agent, 1L, "rename", definition("New name", "bot"));
        var view = node(api.overview(actor));
        var run = view.at("/recentRuns/0");
        assertEquals("actual-official-run", run.path("id").asText());
        assertEquals("test-session", run.path("sessionId").asText());
        assertEquals("Published name", run.path("applicationName").asText());
        assertEquals("Controlled input", run.path("input").asText());
        assertEquals("succeeded", run.path("status").asText());
        assertEquals("Controlled answer", run.at("/result/text").asText());
        assertFalse(view.has("recentRunsError"));
    }

    @Test
    void submissionEvidenceAloneDoesNotInventRun() throws Exception {
        session("submitted", actor);
        api.close();
        api =
                new StudioDirectoryApi(
                        db,
                        (a, s) ->
                                ConfigurationStore.JSON.readTree(
                                        "[{\"type\":\"user.message\",\"payload\":{\"text\":\"pending\"}}]"),
                        3000);
        assertTrue(node(api.overview(actor)).path("recentRuns").isEmpty());
    }

    @Test
    void unavailableOfficialHistoryIsExplicitAndDoesNotHideRealCounts() throws Exception {
        session("unavailable", actor);
        api.close();
        api =
                new StudioDirectoryApi(
                        db,
                        (a, s) -> {
                            throw new IllegalStateException("private upstream details");
                        },
                        3000);
        var view = node(api.overview(actor));
        assertEquals(1, view.at("/applications/total").asInt());
        assertTrue(view.has("recentRunsError"));
        assertFalse(view.at("/recentRunsScope/complete").asBoolean());
        assertFalse(json(view).contains("private upstream"));
    }

    @Test
    void oneReadBudgetRetainsFastPeerAndCancelsSlowPeer() throws Exception {
        session("slow", actor);
        session("fast", actor);
        api.close();
        api =
                new StudioDirectoryApi(
                        db,
                        (a, s) -> {
                            if (s.equals("slow")) Thread.sleep(5000);
                            return events(s);
                        },
                        100);
        long start = System.nanoTime();
        var view = node(api.overview(actor));
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2000);
        assertEquals(1, view.path("recentRuns").size());
        assertEquals("fast", view.at("/recentRuns/0/id").asText());
        assertTrue(view.has("recentRunsError"));
    }

    @Test
    void overlappingReadsMergeButDisabledCacheNeverRetainsEvidence() throws Exception {
        session("cached", actor);
        api.close();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        api =
                new StudioDirectoryApi(
                        db,
                        (a, s) -> {
                            reads.incrementAndGet();
                            entered.countDown();
                            release.await(2, java.util.concurrent.TimeUnit.SECONDS);
                            return events("cached-run");
                        },
                        3000);
        var callers = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = callers.submit(() -> api.cachedRuns(actor));
            assertTrue(entered.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var second = new java.util.concurrent.FutureTask<>(() -> api.cachedRuns(actor));
            var follower = new Thread(second);
            follower.start();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
            while (follower.getState() != Thread.State.TIMED_WAITING
                    && !second.isDone() && System.nanoTime() < deadline) Thread.sleep(1);
            release.countDown();
            var leaderValue = first.get();
            assertEquals(leaderValue.path("recentRuns"), second.get().path("recentRuns"));
            assertNotSame(leaderValue, second.get());
            assertEquals(0, leaderValue.path("recentRunsCacheTtlMs").asInt(-1));
            assertEquals(1, reads.get());
            api.cachedRuns(actor);
            assertEquals(2, reads.get());
        } finally {
            callers.shutdownNow();
        }
        api.close();
        api =
                new StudioDirectoryApi(
                        db,
                        (a, s) -> {
                            reads.incrementAndGet();
                            throw new IllegalStateException("unavailable");
                        },
                        3000);
        assertTrue(api.cachedRuns(actor).has("recentRunsError"));
        api.cachedRuns(actor);
        assertEquals(4, reads.get());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "STUDIO_PLATFORM_TEST_REDIS_FILE", matches = ".+")
    void independentDirectoriesShareTheSameActorsOfficialProjection() throws Exception {
        String testFile = System.getenv("STUDIO_PLATFORM_TEST_REDIS_FILE");
        session("redis-read", actor);
        StudioDirectoryApi.EventReader upstream = (a, id) -> {
            reads.incrementAndGet();
            return events("actual-official-run");
        };
        var pools = io.agentstudio.platform.commons.concurrent.StudioExecutors.defaults();
        try (var first = new StudioDirectoryApi(db, upstream, 3000, pools, testFile);
                var peer = new StudioDirectoryApi(db, upstream, 3000, pools, testFile)) {
            var result = first.cachedRuns(actor);
            assertEquals(5000, result.path("recentRunsCacheTtlMs").asInt());
            assertEquals("actual-official-run", result.at("/recentRuns/0/id").asText());
            assertEquals(result, peer.cachedRuns(actor));
            assertEquals(1, reads.get());
        }
    }

    @Test
    void disabledCacheReleasesAllActorScopes() throws Exception {
        for (int i = 0; i < 140; i++) {
            var other =
                    new Accounts.Actor(
                            "owner-" + i,
                            actor.spaceId(),
                            actor.tenantId(),
                            "member",
                            "member",
                            false,
                            "",
                            "Other",
                            "",
                            "Space");
            assertTrue(api.cachedRuns(other).path("recentRuns").isEmpty());
        }
        assertEquals(0, api.reads.size());
        assertEquals(0, reads.get());
    }

    @Test
    void templatesAreReadFromOwnedVersionedResources() throws Exception {
        var template =
                db.tx(
                        c ->
                                resources.save(
                                        c,
                                        actor,
                                        "application-template",
                                        null,
                                        (ObjectNode)
                                                node(
                                                        Map.of(
                                                                "document", Map.of(
                                                                        "kind", "application_template",
                                                                        "name", "Actual template",
                                                                        "description", "Stored configuration"),
                                                                "name",
                                                                "Actual template",
                                                                "description",
                                                                "Stored configuration")),
                                        null));
        var view = node(api.overview(actor));
        assertEquals(1, view.path("templates").size());
        assertEquals(template.path("id"), view.at("/templates/0/id"));
        assertEquals("Actual template", view.at("/templates/0/name").asText());
    }
}
