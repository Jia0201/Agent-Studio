package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.sql.Connection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class ExternalAgentConnectionsApiTest {
    private Connection keeper;
    private Resources resources;
    private Actor actor;
    private ExternalAgentConnectionsApi api;

    @BeforeEach
    void setup() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        keeper = ds.getConnection();
        ProjectionFixture.install(keeper);
        var db = new Jdbc(ds);
        var ids = new Accounts(db, true).bootstrap("19900000701", "Controlled-registration-only", "Registration");
        actor = principal(ids.get("userId"), ids.get("workspaceId"), ids.get("tenantId"));
        resources = new Resources(db, new byte[32], Set.of());
        api = new ExternalAgentConnectionsApi(resources);
    }

    @AfterEach
    void close() throws Exception {
        keeper.close();
    }

    private Actor principal(String user, String space, String tenant) {
        return new Actor(user, space, tenant, "admin", "admin", true, "", "Test", "", "Test");
    }

    private ObjectNode config() {
        return ConfigurationStore.JSON.createObjectNode()
                .put("name", "Orders").put("url", "https://orders.example.invalid/agent")
                .put("goal", "Read orders").put("observationMode", "basic")
                .put("credentialAlias", "").put("timeoutSeconds", 30);
    }

    private JsonNode create() throws Exception {
        return api.save(actor, null, null, "create", config());
    }

    @Test
    void pagesOnlyCurrentDraftsAndSearchesNameOrGoalBeforeCounting() throws Exception {
        var first = create();
        var second = api.save(actor, null, null, "second",
                config().put("name", "Bravo").put("goal", "Track 50%_delivered"));
        var third = api.save(actor, null, null, "third",
                config().put("name", "alpha").put("goal", "Check shipping"));
        var changed = api.save(actor, first.get("id").asText(), 1L, "changed",
                config().put("name", "Shipping").put("goal", "Review invoices"));
        var byName = api.page(actor, "pageSize=2&sort=name");
        assertTrue(new ContractValidator("external-agent-connection.v1.schema.json", "connectionPage")
                .valid(node(byName)));
        assertEquals(1, byName.page());
        assertEquals(2, byName.pageSize());
        assertEquals(3, byName.total());
        assertEquals(List.of(third, second), byName.items());
        assertEquals(List.of(changed), api.page(actor, "page=2&pageSize=2&sort=name").items());
        var updated = api.page(actor, "page=1");
        assertEquals(12, updated.pageSize());
        assertEquals(changed, updated.items().get(0));
        assertEquals(0, api.page(actor, "page=1&search=orders").total());
        assertEquals(List.of(second), api.page(actor, "page=1&search=%25_").items());
        var filtered = api.page(actor, "page=2&pageSize=1&search=SHIPPING&sort=name");
        assertEquals(2, filtered.total());
        assertEquals(List.of(changed), filtered.items());
        var pastEnd = api.page(actor, "page=100000&pageSize=100&search=shipping");
        assertEquals(2, pastEnd.total());
        assertTrue(pastEnd.items().isEmpty());
    }

    @Test
    void pageRejectsUnscopedFiltersAndInvalidNumbers() {
        for (String raw : List.of("sort=name", "search=orders", "page=1&sort=time",
                "page=1&source=external", "page=1&status=draft", "page=1&userId=other",
                "page=1&page=2", "page=1&search=" + "测".repeat(121))) {
            var error = assertThrows(Failure.class, () -> api.page(actor, raw));
            assertEquals(400, error.status);
            assertEquals("INVALID_CONNECTION_QUERY", error.getMessage());
        }
        for (String raw : List.of("page=0", "page=-1", "page=100001", "pageSize=0",
                "pageSize=101", "pageSize=1.5", "page=", "page=9999999999999999999")) {
            var error = assertThrows(Failure.class, () -> api.page(actor, raw));
            assertEquals(400, error.status);
            assertEquals("INVALID_CONNECTION_PAGE", error.getMessage());
        }
    }

    @Test
    void privateImmutableRevisionsAndStableIdempotentReceipt() throws Exception {
        var first = create();
        var id = first.get("id").asText();
        var schema = new ContractValidator("external-agent-connection.v1.schema.json", "record");
        assertTrue(schema.valid(first));
        assertEquals(first, api.get(actor, id, null));
        assertEquals(first, api.list(actor, null).get("items").get(0));
        var changed = config().put("goal", "Read delivery estimates");
        var second = api.save(actor, id, 1L, "edit", changed);
        assertTrue(schema.valid(second));
        assertNotEquals(first.get("versionId"), second.get("versionId"));
        assertNotEquals(first.get("contentSha256"), second.get("contentSha256"));
        assertEquals(second, api.get(actor, id, null));
        assertEquals(first, api.get(actor, id, 1L));
        assertEquals(List.of(second, first), api.list(actor, id).get("items"));
        var retry = config();
        retry.remove("name");
        retry.put("name", " Orders ");
        assertEquals(json(first), json(api.save(actor, null, null, "create", retry)));
        assertEquals(json(second), json(api.save(actor, id, 1L, "edit", changed)));
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Failure.class,
                () -> api.save(actor, null, null, "create", changed)).getMessage());
        assertEquals("RESOURCE_VERSION_CONFLICT", assertThrows(Failure.class,
                () -> api.save(actor, id, 1L, "other", changed)).getMessage());
        assertEquals(2, api.list(actor, id).get("items").size());
        assertThrows(Failure.class, () -> api.save(actor, id, null, "edit", config()));
        assertThrows(Failure.class, () -> api.save(actor, null, null, null, config()));
    }

    @Test
    void concurrentUpdatesOnlyPublishOneDraftRevision() throws Exception {
        var id = create().get("id").asText();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var tasks = List.of("a", "b").stream().map(key -> pool.submit(() -> {
                ready.countDown();
                assertTrue(start.await(10, TimeUnit.SECONDS));
                try {
                    api.save(actor, id, 1L, key, config().put("goal", key));
                    return "saved";
                } catch (Failure failure) {
                    return failure.getMessage();
                }
            })).toList();
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(Set.of("saved", "RESOURCE_VERSION_CONFLICT"),
                    Set.of(tasks.get(0).get(10, TimeUnit.SECONDS), tasks.get(1).get(10, TimeUnit.SECONDS)));
            assertEquals(2, api.list(actor, id).get("items").size());
        } finally {
            start.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void tenantSpaceOwnerAndKindAreCheckedEvenForAdministrators() throws Exception {
        var id = create().get("id").asText();
        for (var other : List.of(
                principal("other", actor.spaceId(), actor.tenantId()),
                principal(actor.userId(), "other", actor.tenantId()),
                principal(actor.userId(), actor.spaceId(), "other"))) {
            assertTrue(api.list(other, null).get("items").isEmpty());
            assertEquals(0, api.page(other, "page=1&search=orders").total());
            assertEquals(404, assertThrows(Failure.class, () -> api.get(other, id, 1L)).status);
            assertEquals(404, assertThrows(Failure.class, () -> api.list(other, id)).status);
            assertEquals(403, assertThrows(Failure.class,
                    () -> api.save(other, id, 1L, "edit", config())).status);
        }
        var unrelated = resources.db.tx(c -> resources.save(c, actor, "prompt", null, config(), null));
        assertEquals(1, api.page(actor, "page=1").total());
        assertEquals(404, assertThrows(Failure.class,
                () -> api.get(actor, unrelated.get("id").asText(), null)).status);
    }

    @Test
    void aSecondOwnerInTheSameWorkspaceCannotOverwriteTheDraft() throws Exception {
        var first = create();
        var id = first.get("id").asText();
        String otherId = id();
        resources.db.tx(c -> {
            resources.db.schema.createAccount(c, otherId, "+8619900000702", "unused", "Member",
                    false, System.currentTimeMillis());
            update(c, "INSERT INTO studio_org_tenant_member_view"
                    + " (tenant_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                    actor.tenantId(), otherId);
            update(c, "INSERT INTO studio_org_space_member_view"
                    + " (space_id,user_id,role,enabled) VALUES (?,?,'admin',TRUE)",
                    actor.spaceId(), otherId);
            return null;
        });
        var other = principal(otherId, actor.spaceId(), actor.tenantId());
        var theirs = api.save(other, null, null, "create", config());
        assertNotEquals(id, theirs.get("id").asText());
        assertEquals(List.of(theirs), api.list(other, null).get("items"));
        assertEquals(List.of(theirs), api.page(other, "page=1&sort=name").items());
        assertEquals(List.of(first), api.page(actor, "pageSize=1&search=orders").items());
        assertEquals(404, assertThrows(Failure.class,
                () -> api.save(other, id, 1L, "edit", config())).status);
        assertEquals(first, api.get(actor, id, null));
    }

    @Test
    void rejectsInvalidConfigurationAndUntrustedClaims() {
        for (var key : List.of("secret", "headers", "apiKey", "connectionStatus", "executionEnabled"))
            assertThrows(Failure.class, () -> api.validate(config().put(key, "invalid")));
        for (var url : List.of("file:///invalid", "https://user@example.invalid/agent",
                "https://example.invalid/?q=a", "http://orders.example.invalid/agent",
                "https://example.invalid:0/", "https://example.invalid:65536/",
                "https://127.0.0.1/", "https://localhost/", "https://example.invalid/#fragment"))
            assertThrows(Failure.class, () -> api.validate(config().put("url", url)));
        assertThrows(Failure.class, () -> api.validate(config().put("goal", " ")));
        assertThrows(Failure.class, () -> api.validate(config().put("timeoutSeconds", 3601)));
        assertThrows(Failure.class, () -> api.validate(config().put("timeoutSeconds", 0)));
    }

    @Test
    void authorizedEndpointReceivesNoTrafficDuringValidationAndSave() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/agent";
            var local = new ExternalAgentConnectionsApi(new Resources(resources.db, new byte[32], Set.of(url)));
            var input = config().put("url", url).put("observationMode", "enhanced");
            local.validate(input);
            var saved = local.save(actor, null, null, "local", input);
            assertEquals("not_tested", saved.get("connectionStatus").asText());
            assertFalse(saved.get("executionEnabled").asBoolean());
            assertEquals(0, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
