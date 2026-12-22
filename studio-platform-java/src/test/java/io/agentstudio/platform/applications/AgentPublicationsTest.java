package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationApiTest;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class AgentPublicationsTest {
    Jdbc db;
    Resources resources;
    ConfigurationStore store;
    Accounts.Actor actor;
    AgentPublications publications;
    PublicationApi api;
    String agent;
    AtomicInteger loads = new AtomicInteger();

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new Jdbc(ds);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    return null;
                });
        var accounts = new Accounts(db, true);
        var ids = accounts.bootstrap("19900000305", "Controlled-publication-only", "发布测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "发布测试",
                        "19900000305",
                        "测试空间");
        resources = new Resources(db, new byte[32], Set.of());
        store = new ConfigurationStore(ds);
        api =
                new PublicationApi(
                        store,
                        resources,
                        (p, s) -> {
                            loads.incrementAndGet();
                            return receipt(s);
                        });
        publications = api.publications;
        agent =
                store.save(actor.principal(), null, null, "create", definition("First"))
                        .path("id")
                        .asText();
    }

    public static JsonNode definition(String name) throws Exception {
        var d = ConfigurationStore.JSON.readTree(ConfigurationApiTest.DEFINITION);
        ((com.fasterxml.jackson.databind.node.ObjectNode) d).put("name", name);
        return d;
    }

    public static JsonNode receipt(JsonNode saved) {
        return node(
                Map.of(
                        "officialAgentId",
                        "official-fixed",
                        "officialDefinitionVersion",
                        "1",
                        "agentId",
                        saved.path("id").asText(),
                        "configurationRevision",
                        saved.path("revision").asLong(),
                        "contentSha256",
                        saved.path("contentSha256").asText(),
                        "loadStatus",
                        "registered"));
    }

    // Database numeric columns create LongNode, persisted JSON replay parses small integers as
    // IntNode.
    // Compare the complete actual HTTP serialization: IDs, timestamps, pointers and all fields must
    // match.
    static void assertSameHttpJson(JsonNode expected, JsonNode actual) throws Exception {
        assertEquals(json(expected), json(actual));
    }

    JsonNode publish(int config, int pointer, String key) throws Exception {
        return publications.publish(
                actor,
                agent,
                node(Map.of("expectedRevision", config, "expectedDeploymentRevision", pointer)),
                key);
    }

    JsonNode releases() throws Exception {
        return node(publications.releases(actor, agent));
    }

    @Test
    void piRequiresItsOwnRegistrationAndCannotMigrateEnginesOnRollback() throws Exception {
        store.save(actor.principal(), agent, 1L, "save-pi",
                ((ObjectNode) definition("Pi")).put("runtime", "pi"));
        assertEquals("PUBLICATION_LOAD_RECEIPT_INVALID",
                assertThrows(ConfigurationStore.Failure.class, () -> publish(2, 0, "missing")).getMessage());
        var engine = new AtomicReference<>("agentscope-service-java-2.0.5");
        publications = new AgentPublications(store, resources,
                (p, s) -> ((ObjectNode) receipt(s)).put("engine", engine.get()));
        assertEquals("PUBLICATION_LOAD_RECEIPT_INVALID",
                assertThrows(ConfigurationStore.Failure.class, () -> publish(2, 0, "wrong")).getMessage());
        assertTrue(releases().path("items").isEmpty());
        engine.set("pi-coding-agent-1.10.0");
        var first = publish(2, 0, "first");
        engine.set("pi-agent-java-0.1.0");
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH",
                assertThrows(ConfigurationStore.Failure.class, () -> publish(2, 1, "changed")).getMessage());
        store.save(actor.principal(), agent, 2L, "save-adk",
                ((ObjectNode) definition("ADK")).put("runtime", "google-adk"));
        engine.set("google-adk-java-1.16.0");
        var second = publish(3, 1, "second");
        engine.set("pi-agent-java-0.1.0");
        assertEquals("PUBLICATION_CONFIGURATION_MISMATCH", assertThrows(ConfigurationStore.Failure.class,
                () -> publications.rollback(actor, first.at("/deployment/id").asText(),
                        node(Map.of("releaseId", first.at("/release/id").asText(), "expectedRevision", 2)),
                        "rollback")).getMessage());
        assertEquals(second.at("/deployment"), releases().path("deployment"));
    }

    @Test
    void externalAddressIsStableBeforePublicationAndHiddenWhenChannelIsDisabled() throws Exception {
        assertFalse(releases().has("streamPath"));
        publications.channels(true, false, true);
        var draft = releases();
        String path = "/agent/chat_stream/" + actor.spaceId() + "/" + agent;
        assertEquals(path, draft.path("streamPath").asText());
        assertTrue(draft.at("/channels/external").asBoolean());
        assertTrue(draft.path("deployment").isNull());
        assertTrue(draft.path("items").isEmpty());
        assertEquals(0, loads.get());

        publish(1, 0, "first");
        var live = releases();
        assertEquals(path, live.path("streamPath").asText());
        assertEquals(1, live.at("/deployment/publishedVersion").asInt());
        publications.channels(true, true, false);
        assertFalse(releases().has("streamPath"));
    }

    @Test
    void savesDoNotMakeFormalVersionsPublishAndRollbackPreserveSavedConfiguration()
            throws Exception {
        assertTrue(node(publications.versions(actor, agent)).path("items").isEmpty());
        assertTrue(releases().path("deployment").isNull());
        var first = publish(1, 0, "p1");
        assertEquals(1, first.at("/release/version").asInt());
        assertFalse(first.at("/channels/mobile").asBoolean());
        assertFalse(first.has("streamPath"));
        var saved = store.save(actor.principal(), agent, 1L, "edit", definition("Second"));
        assertEquals(1, node(publications.versions(actor, agent)).path("items").size());
        var second = publish(2, 1, "p2");
        assertEquals(2, second.at("/release/version").asInt());
        assertEquals(first.at("/release/id"), second.at("/deployment/previousReleaseId"));
        var rollback =
                publications.rollback(
                        actor,
                        second.at("/deployment/id").asText(),
                        node(
                                Map.of(
                                        "releaseId",
                                        first.at("/release/id").asText(),
                                        "expectedRevision",
                                        2)),
                        "rollback");
        assertEquals(1, rollback.at("/release/version").asInt());
        assertEquals(3, rollback.at("/deployment/revision").asInt());
        assertEquals(2, store.get(actor.principal(), agent, null).path("revision").asInt());
        assertEquals(
                saved.path("contentSha256"),
                store.get(actor.principal(), agent, null).path("contentSha256"));
        assertEquals(2, node(publications.versions(actor, agent)).path("items").size());
        var summary = AgentApplicationsApi.summary(saved);
        var decorated = node(api.decorate(actor, Map.of("items", List.of(summary))));
        assertEquals(2, decorated.at("/items/0/latestVersion").asInt());
        assertEquals(1, decorated.at("/items/0/publishedVersion").asInt());
        assertEquals("pending_publish", decorated.at("/items/0/status").asText());
    }

    @Test
    void idempotentPublishDoesNotReloadOrCreateVersionAndConflictsAreRejected() throws Exception {
        var first = publish(1, 0, "stable");
        assertSameHttpJson(first, publish(1, 0, "stable"));
        assertEquals(1, loads.get());
        assertEquals(
                409,
                assertThrows(ConfigurationStore.Failure.class, () -> publish(1, 1, "stable"))
                        .status);
        var same = publish(1, 1, "same-config");
        assertEquals(first.at("/release/id"), same.at("/release/id"));
        assertEquals(1, same.at("/deployment/revision").asInt());
        assertEquals(1, node(publications.versions(actor, agent)).path("items").size());
    }

    @Test
    void officialLoadFailureLeavesPreviousPointerAndNoPhantomVersion() throws Exception {
        var first = publish(1, 0, "first");
        store.save(actor.principal(), agent, 1L, "edit", definition("Second"));
        var failing =
                new AgentPublications(
                        store,
                        resources,
                        (p, s) -> {
                            throw fail(502, "OFFICIAL_LOAD_UNAVAILABLE");
                        });
        var error =
                assertThrows(
                        ConfigurationStore.Failure.class,
                        () ->
                                failing.publish(
                                        actor,
                                        agent,
                                        node(
                                                Map.of(
                                                        "expectedRevision",
                                                        2,
                                                        "expectedDeploymentRevision",
                                                        1)),
                                        "failed-publish"));
        assertEquals("PUBLICATION_LOAD_FAILED_OFFICIAL_LOAD_UNAVAILABLE", error.getMessage());
        assertEquals(first.at("/deployment"), releases().path("deployment"));
        assertEquals(1, node(publications.versions(actor, agent)).path("items").size());
    }

    @Test
    void concurrentEditDuringOfficialPrepareDoesNotPublishStaleDraft() throws Exception {
        var racing =
                new AgentPublications(
                        store,
                        resources,
                        (p, s) -> {
                            store.save(
                                    actor.principal(),
                                    agent,
                                    1L,
                                    "concurrent-edit",
                                    definition("Concurrent"));
                            return receipt(s);
                        });
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        racing.publish(
                                                actor,
                                                agent,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                1,
                                                                "expectedDeploymentRevision",
                                                                0)),
                                                "racing-publish"))
                        .status);
        assertTrue(releases().path("deployment").isNull());
        assertTrue(node(publications.versions(actor, agent)).path("items").isEmpty());
    }

    @Test
    void stalePointerRollbackAndForeignReleaseAreRejected() throws Exception {
        var first = publish(1, 0, "first");
        store.save(actor.principal(), agent, 1L, "edit", definition("Second"));
        var second = publish(2, 1, "second");
        assertEquals(
                409,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        publications.rollback(
                                                actor,
                                                second.at("/deployment/id").asText(),
                                                node(
                                                        Map.of(
                                                                "releaseId",
                                                                first.at("/release/id").asText(),
                                                                "expectedRevision",
                                                                1)),
                                                "stale-rollback"))
                        .status);
        var foreign =
                new Accounts.Actor(
                        "foreign",
                        actor.spaceId(),
                        actor.tenantId(),
                        "member",
                        "member",
                        false,
                        "",
                        "Foreign",
                        "",
                        "Space");
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> publications.versions(foreign, agent))
                        .status);
        assertEquals(
                404,
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        publications.rollback(
                                                foreign,
                                                second.at("/deployment/id").asText(),
                                                node(
                                                        Map.of(
                                                                "releaseId",
                                                                first.at("/release/id").asText(),
                                                                "expectedRevision",
                                                                2)),
                                                "foreign"))
                        .status);
        assertEquals(second.at("/deployment"), releases().path("deployment"));
    }

    @Test
    void concurrentIdenticalPublishCommitsOnce() throws Exception {
        var barrier = new CyclicBarrier(2);
        var concurrent =
                new AgentPublications(
                        store,
                        resources,
                        (p, s) -> {
                            barrier.await(3, TimeUnit.SECONDS);
                            return receipt(s);
                        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            Callable<JsonNode> action =
                    () ->
                            concurrent.publish(
                                    actor,
                                    agent,
                                    node(
                                            Map.of(
                                                    "expectedRevision",
                                                    1,
                                                    "expectedDeploymentRevision",
                                                    0)),
                                    "same-request");
            var a = pool.submit(action);
            var b = pool.submit(action);
            assertSameHttpJson(a.get(6, TimeUnit.SECONDS), b.get(6, TimeUnit.SECONDS));
            assertEquals(1, node(publications.versions(actor, agent)).path("items").size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void mismatchedOfficialReceiptCannotBePublished() throws Exception {
        var bad =
                new AgentPublications(
                        store,
                        resources,
                        (p, s) -> {
                            var receipt =
                                    (com.fasterxml.jackson.databind.node.ObjectNode) receipt(s);
                            receipt.put("configurationRevision", 99);
                            return receipt;
                        });
        assertEquals(
                "PUBLICATION_LOAD_RECEIPT_INVALID",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        bad.publish(
                                                actor,
                                                agent,
                                                node(
                                                        Map.of(
                                                                "expectedRevision",
                                                                1,
                                                                "expectedDeploymentRevision",
                                                                0)),
                                                "bad-receipt"))
                        .getMessage());
        assertTrue(releases().path("deployment").isNull());
    }
}
