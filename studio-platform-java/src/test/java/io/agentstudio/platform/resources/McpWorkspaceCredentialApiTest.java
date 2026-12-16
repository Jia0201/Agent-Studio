package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.*;

class McpWorkspaceCredentialApiTest {
    static final String KEY = "controlled-gateway-management-key-123456789",
            SECRET = "controlled-credential-value-1786",
            HASH = "a".repeat(64);
    Jdbc db;
    Resources resources;
    Accounts.Actor actor;
    McpWorkspaceCredentialApi api;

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
        var ids =
                new Accounts(db, true)
                        .bootstrap("19900000852", "Controlled-test-only", "MCP Credential");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "Controlled",
                        "19900000852",
                        "测试空间");
        resources = new Resources(db, new byte[32], Set.of());
        api = new McpWorkspaceCredentialApi(resources);
    }

    JsonNode create() throws Exception {
        return api.save(
                actor,
                null,
                null,
                "credential-one",
                node(Map.of("name", "受控只读凭据", "secret", SECRET)));
    }

    JsonNode ref(JsonNode credential) {
        return node(
                Map.of(
                        "id",
                        credential.path("id").asText(),
                        "revision",
                        credential.path("revision").asText()));
    }

    @Test
    void responseAndDatabaseNeverExposePlaintextAndHistoricalRevisionRemainsPinned()
            throws Exception {
        var first = create();
        assertEquals("1", first.path("revision").asText());
        assertFalse(first.toString().contains(SECRET));
        assertEquals(first, create());
        assertEquals(SECRET, api.resolve(actor, ref(first)));
        var second =
                api.save(
                        actor,
                        first.path("id").asText(),
                        1L,
                        "rotate",
                        node(Map.of("secret", "controlled-second-secret-5423")));
        assertEquals("2", second.path("revision").asText());
        assertEquals(SECRET, api.resolve(actor, ref(first)));
        assertEquals("controlled-second-secret-5423", api.resolve(actor, ref(second)));
        assertFalse(api.list(actor).toString().contains(SECRET));
        db.read(
                c -> {
                    for (var row : rows(c, "SELECT body_json FROM studio_res_version_view"))
                        assertFalse(text(row, "body_json").contains(SECRET));
                    for (var row : rows(c, "SELECT response_json FROM studio_biz_request_view"))
                        assertFalse(text(row, "response_json").contains(SECRET));
                    return null;
                });
        api.revoke(actor, first.path("id").asText());
        assertEquals(
                "MCP_CREDENTIAL_REVOKED",
                assertThrows(ConfigurationStore.Failure.class, () -> api.resolve(actor, ref(first)))
                        .getMessage());
        assertEquals(
                "MCP_CREDENTIAL_REVOKED",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> api.resolve(actor, ref(second)))
                        .getMessage());
    }

    @Test
    void ownerTenantSpaceIsolationAndExactIdempotencyAreEnforced() throws Exception {
        var credential = create();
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
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                actor.userId(),
                                "other",
                                actor.tenantId(),
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""),
                        new Accounts.Actor(
                                actor.userId(),
                                actor.spaceId(),
                                "other",
                                "admin",
                                "admin",
                                true,
                                "",
                                "",
                                "",
                                ""))) {
            assertEquals(0, api.list(other).path("items").size());
            assertThrows(
                    ConfigurationStore.Failure.class, () -> api.resolve(other, ref(credential)));
        }
        assertEquals(
                "IDEMPOTENCY_CONFLICT",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        api.save(
                                                actor,
                                                null,
                                                null,
                                                "credential-one",
                                                node(
                                                        Map.of(
                                                                "name",
                                                                "Different",
                                                                "secret",
                                                                SECRET))))
                        .getMessage());
        var shortSecret =
                api.save(
                        actor,
                        null,
                        null,
                        "short",
                        node(Map.of("name", "Short", "secret", "tiny")));
        assertFalse(shortSecret.toString().contains("tiny"));
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        api.resolve(
                                actor,
                                node(Map.of("id", credential.path("id").asText(), "revision", 1))));
    }

    @Test
    void formalBindingLoadsFixedSourceAndCredentialVersionWithoutReturningServiceSecret()
            throws Exception {
        var credential = create();
        var source =
                node(
                        Map.of(
                                "sourceType",
                                "http",
                                "authentication",
                                Map.of("type", "bearer", "credentialRef", ref(credential)),
                                "tools",
                                List.of(Map.of("name", "lookup", "enabled", true))));
        var manifest =
                node(
                        Map.of(
                                "sourceType",
                                "http",
                                "sourceConfiguration",
                                source,
                                "sourceCatalogHash",
                                HASH,
                                "allowedTools",
                                List.of("lookup"),
                                "readOnly",
                                true,
                                "transport",
                                "streamable-http"));
        var resource =
                db.tx(
                        c ->
                                resources.save(
                                        c,
                                        actor,
                                        "agent-resource",
                                        null,
                                        node(
                                                Map.of(
                                                        "name",
                                                        "Controlled HTTP MCP",
                                                        "type",
                                                        "mcp",
                                                        "manifest",
                                                        manifest)),
                                        null));
        api.save(
                actor,
                credential.path("id").asText(),
                1L,
                "rotate",
                node(Map.of("secret", "controlled-next-credential")));
        var last = new AtomicReference<JsonNode>();
        var count = new AtomicInteger();
        var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext(
                "/internal/v1/bindings",
                x -> {
                    try {
                        assertEquals(
                                "Bearer " + KEY, x.getRequestHeaders().getFirst("Authorization"));
                        var input = ConfigurationStore.JSON.readTree(x.getRequestBody());
                        last.set(input);
                        count.incrementAndGet();
                        byte[] bytes =
                                ConfigurationStore.JSON.writeValueAsBytes(
                                        Map.of(
                                                "path",
                                                "/mcp/" + resource.path("id").asText() + "/1",
                                                "tools",
                                                List.of("lookup"),
                                                "consumerToken",
                                                "mcp1.controlled.credential",
                                                "catalogHash",
                                                HASH));
                        x.sendResponseHeaders(200, bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (Throwable e) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        gateway.start();
        try {
            var bindings =
                    new PlatformMcpBindings(
                            URI.create("http://127.0.0.1:" + gateway.getAddress().getPort()),
                            KEY,
                            resources);
            var result = bindings.resolve(actor.principal(), "app", resource);
            assertFalse(result.toString().contains(SECRET));
            assertFalse(result.toString().contains(KEY));
            assertEquals(
                    SECRET,
                    last.get()
                            .path("credentials")
                            .path(credential.path("id").asText() + "@1")
                            .asText());
            assertEquals(HASH, last.get().path("catalogHash").asText());
            assertEquals("app", last.get().at("/scope/applicationId").asText());
            assertFalse(last.get().has("endpoint"));
            var forged = resource.deepCopy();
            ((ObjectNode) forged.path("manifest")).put("sourceCatalogHash", "b".repeat(64));
            assertEquals(
                    "MCP_RESOURCE_SNAPSHOT_MISMATCH",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> bindings.resolve(actor.principal(), "app", forged))
                            .getMessage());
            api.revoke(actor, credential.path("id").asText());
            assertEquals(
                    "MCP_CREDENTIAL_REVOKED",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> bindings.resolve(actor.principal(), "app", resource))
                            .getMessage());
            assertEquals(1, count.get());
        } finally {
            gateway.stop(0);
        }
    }

    @Test
    void revokeNotifiesGatewayEvenOnRepeatedDeleteAndDoesNotRollbackDatabaseRevocation()
            throws Exception {
        var credential = create();
        var count = new AtomicInteger();
        var reject = new AtomicBoolean(true);
        var gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext(
                "/internal/v1/credentials/revoke",
                x -> {
                    try {
                        assertEquals(
                                "Bearer " + KEY, x.getRequestHeaders().getFirst("Authorization"));
                        var input = ConfigurationStore.JSON.readTree(x.getRequestBody());
                        assertEquals(
                                credential.path("id").asText(),
                                input.path("credentialId").asText());
                        count.incrementAndGet();
                        byte[] bytes =
                                (reject.get()
                                                ? "{\"error\":\"CONTROLLED_FAILURE\"}"
                                                : "{\"revoked\":true}")
                                        .getBytes();
                        x.sendResponseHeaders(reject.get() ? 503 : 200, bytes.length);
                        x.getResponseBody().write(bytes);
                    } finally {
                        x.close();
                    }
                });
        gateway.start();
        try {
            var linked =
                    new McpWorkspaceCredentialApi(
                            resources,
                            new PlatformMcpManagement(
                                    URI.create(
                                            "http://127.0.0.1:" + gateway.getAddress().getPort()),
                                    KEY));
            assertEquals(
                    "MCP_GATEWAY_REVOCATION_PENDING",
                    assertThrows(
                                    ConfigurationStore.Failure.class,
                                    () -> linked.revoke(actor, credential.path("id").asText()))
                            .getMessage());
            assertThrows(
                    ConfigurationStore.Failure.class, () -> api.resolve(actor, ref(credential)));
            reject.set(false);
            assertTrue(
                    linked.revoke(actor, credential.path("id").asText())
                            .path("revoked")
                            .asBoolean());
            assertEquals(2, count.get());
        } finally {
            gateway.stop(0);
        }
    }
}
