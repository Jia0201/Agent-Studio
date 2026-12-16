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
import io.agentstudio.platform.transport.HttpApi;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;

class McpManagementApiTest {
    static final String TOKEN = "controlled-platform-management-token-123456789",
            CAPABILITY = "mcptest1.controlled.test",
            HASH = "a".repeat(64),
            BINDING = "b".repeat(64);
    Jdbc db;
    Resources resources;
    Accounts.Actor actor, current;
    McpManagementApi api;
    HttpServer gateway, server;
    JsonNode resource;
    AtomicInteger gatewayRequests = new AtomicInteger(), calls = new AtomicInteger();
    volatile JsonNode lastManagement, lastConsumer;
    volatile boolean unknown = false, invalidBinding = false, slow = false, huge = false;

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
                        .bootstrap("19900000431", "Controlled-management-only", "MCP测试");
        actor =
                new Accounts.Actor(
                        ids.get("userId"),
                        ids.get("workspaceId"),
                        ids.get("tenantId"),
                        "admin",
                        "admin",
                        true,
                        "",
                        "MCP测试",
                        "19900000431",
                        "测试空间");
        current = actor;
        resources = new Resources(db, new byte[32], Set.of());
        resource =
                resources.agentResource(
                        actor,
                        node(
                                Map.of(
                                        "type",
                                        "mcp",
                                        "name",
                                        "Controlled MCP",
                                        "manifest",
                                        Map.of(
                                                "url",
                                                "https://controlled.example/mcp",
                                                "transport",
                                                "streamable-http",
                                                "readOnly",
                                                true,
                                                "allowedTools",
                                                List.of("lookup")))));
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext(
                "/",
                x -> {
                    try {
                        gatewayRequests.incrementAndGet();
                        var input = ConfigurationStore.JSON.readTree(x.getRequestBody());
                        String path = x.getRequestURI().getPath(),
                                auth = x.getRequestHeaders().getFirst("Authorization");
                        Object output;
                        int status = 200;
                        if (path.startsWith("/internal/")) {
                            assertEquals("Bearer " + TOKEN, auth);
                            lastManagement = input;
                        }
                        if (path.endsWith("/discover"))
                            output =
                                    Map.of(
                                            "catalogHash",
                                            HASH,
                                            "tools",
                                            List.of(Map.of("name", "lookup")),
                                            "approvedReadOnlyTools",
                                            List.of("lookup"),
                                            "policyApproved",
                                            true,
                                            "consumerToken",
                                            "must-not-leak");
                        else if (path.endsWith("/test-bindings"))
                            output =
                                    Map.of(
                                            "bindingId",
                                            BINDING,
                                            "scope",
                                            input.path("scope"),
                                            "catalogHash",
                                            HASH,
                                            "tools",
                                            List.of("lookup"),
                                            "path",
                                            "/v1/management-tests/" + BINDING + "/calls",
                                            "consumerToken",
                                            invalidBinding ? "mcp1.wrong-purpose" : CAPABILITY);
                        else if (path.endsWith("/calls")) {
                            assertEquals("Bearer " + CAPABILITY, auth);
                            calls.incrementAndGet();
                            lastConsumer = input;
                            output =
                                    Map.of(
                                            "operationId",
                                            input.path("operationId").asText(),
                                            "state",
                                            unknown ? "unknown" : "completed",
                                            "purpose",
                                            "management-test",
                                            "tool",
                                            "lookup",
                                            "catalogHash",
                                            HASH,
                                            "arguments",
                                            input.path("arguments"),
                                            "result",
                                            Map.of(
                                                    "content",
                                                    List.of(
                                                            Map.of(
                                                                    "type",
                                                                    "text",
                                                                    "text",
                                                                    "controlled"))),
                                            "consumerToken",
                                            "must-not-leak");
                            if (unknown) {
                                status = 409;
                                output = Map.of("error", "TOOL_RESULT_UNKNOWN");
                            }
                        } else
                            output =
                                    input.has("operationId")
                                            ? Map.of(
                                                    "operationId",
                                                    input.path("operationId").asText(),
                                                    "state",
                                                    "unknown",
                                                    "purpose",
                                                    "management-test")
                                            : Map.of("items", List.of(), "nextCursor", "");
                        byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(output);
                        x.getResponseHeaders().set("Content-Type", "application/json");
                        if (slow) {
                            x.sendResponseHeaders(200, 0);
                            x.getResponseBody().write('{');
                            x.getResponseBody().flush();
                            Thread.sleep(600);
                        } else if (huge) {
                            x.sendResponseHeaders(200, 0);
                            x.getResponseBody().write(new byte[1_048_577]);
                        } else {
                            x.sendResponseHeaders(status, bytes.length);
                            x.getResponseBody().write(bytes);
                        }
                    } catch (Throwable e) {
                        try {
                            x.sendResponseHeaders(500, -1);
                        } catch (Exception ignored) {
                        }
                    } finally {
                        x.close();
                    }
                });
        gateway.start();
        api = new McpManagementApi(resources, new PlatformMcpManagement(base(), TOKEN));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/api",
                x -> {
                    try {
                        var result = api.handle(x, current);
                        if (result == null)
                            result = new HttpApi.Result(404, Map.of("error", "NOT_FOUND"));
                        byte[] bytes = ConfigurationStore.JSON.writeValueAsBytes(result.body());
                        x.sendResponseHeaders(result.status(), bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (ConfigurationStore.Failure e) {
                        byte[] bytes =
                                ConfigurationStore.JSON.writeValueAsBytes(
                                        Map.of("error", e.getMessage()));
                        x.sendResponseHeaders(e.status, bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (Exception e) {
                        x.sendResponseHeaders(500, -1);
                    } finally {
                        x.close();
                    }
                });
        server.start();
    }

    URI base() {
        return URI.create("http://127.0.0.1:" + gateway.getAddress().getPort());
    }

    String path(String suffix) {
        return "/api/agent-resources/"
                + resource.path("id").asText()
                + "/revisions/1/mcp/"
                + suffix;
    }

    record Response(int status, JsonNode body) {}

    Response request(String method, String path, Object body, String key) throws Exception {
        var b =
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:" + server.getAddress().getPort() + path))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json");
        if (key != null) b.header("Idempotency-Key", key);
        b.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(
                                ConfigurationStore.JSON.writeValueAsString(body)));
        var r = HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(r.statusCode(), ConfigurationStore.JSON.readTree(r.body()));
    }

    ObjectNode call() {
        return (ObjectNode)
                node(
                        Map.of(
                                "tool",
                                "lookup",
                                "arguments",
                                Map.of("offset", 0),
                                "catalogHash",
                                HASH));
    }

    @AfterEach
    void close() {
        if (server != null) server.stop(0);
        if (gateway != null) gateway.stop(0);
    }

    @Test
    void managementUsesActorAndPinnedResourceRevisionWithoutLeakingCapabilities() throws Exception {
        var changed = (ObjectNode) resource.deepCopy();
        Resources.strip(changed);
        ((ObjectNode) changed.path("manifest")).put("url", "https://changed.example/mcp");
        db.tx(
                c ->
                        resources.save(
                                c,
                                actor,
                                "agent-resource",
                                resource.path("id").asText(),
                                changed,
                                1L));
        var found = request("POST", path("discover"), Map.of(), null);
        assertEquals(200, found.status());
        assertFalse(found.body().has("consumerToken"));
        assertEquals("https://controlled.example/mcp", lastManagement.path("endpoint").asText());
        assertEquals("1", lastManagement.at("/scope/revision").asText());
        assertEquals(actor.userId(), lastManagement.at("/scope/actorId").asText());
        assertFalse(lastManagement.path("scope").has("applicationId"));
        var called = request("POST", path("test-calls"), call(), "first");
        assertEquals(200, called.status());
        assertEquals(0, called.body().at("/arguments/offset").asInt());
        assertFalse(called.body().has("consumerToken"));
        assertFalse(lastConsumer.has("scope"));
        assertEquals(1, calls.get());
    }

    @Test
    void tenantWorkspaceAndOwnerCannotReadOrCallAnotherResource() throws Exception {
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
            current = other;
            assertEquals(404, request("POST", path("discover"), Map.of(), null).status());
            assertEquals(404, request("POST", path("test-calls"), call(), "one").status());
            assertEquals(404, request("GET", path("test-calls"), null, null).status());
        }
        assertEquals(0, gatewayRequests.get());
    }

    @Test
    void unknownResultExposesStableOperationForReadOnlyLookupWithoutRetry() throws Exception {
        unknown = true;
        var failed = request("POST", path("test-calls"), call(), "lost");
        assertEquals(409, failed.status());
        String operation = failed.body().path("operationId").asText();
        assertTrue(operation.matches("[a-f0-9]{64}"));
        assertEquals("unknown", failed.body().path("state").asText());
        var read = request("GET", path("test-calls/" + operation), null, null);
        assertEquals(200, read.status());
        assertEquals("unknown", read.body().path("state").asText());
        assertEquals(1, calls.get());
        assertEquals(200, request("GET", path("test-calls?limit=1&cursor=0"), null, null).status());
        assertEquals(1, calls.get());
    }

    @Test
    void rejectsBrowserIdentityEndpointAndAuthorizationOverridesBeforeGateway() throws Exception {
        assertEquals(400, request("POST", path("test-calls"), call(), null).status());
        assertEquals(400, request("POST", path("discover?cursor=1"), Map.of(), null).status());
        assertEquals(400, request("POST", path("test-calls?limit=1"), call(), "one").status());
        var injected = call().put("endpoint", "https://other.example/mcp");
        assertEquals(400, request("POST", path("test-calls"), injected, "one").status());
        assertEquals(
                403,
                request("POST", path("test-calls"), call().put("tool", "delete"), "two").status());
        assertEquals(400, request("GET", path("test-calls?limit=9999"), null, null).status());
        assertEquals(0, gatewayRequests.get());
    }

    @Test
    void wrongPurposeCapabilityCannotReachConsumerCall() throws Exception {
        invalidBinding = true;
        assertEquals(502, request("POST", path("test-calls"), call(), "bad").status());
        assertEquals(0, calls.get());
    }

    @Test
    void entireResponseBodyHasTimeAndSizeBound() throws Exception {
        var client = new PlatformMcpManagement(base(), TOKEN, Duration.ofMillis(150));
        slow = true;
        long start = System.nanoTime();
        assertEquals(
                "MCP_GATEWAY_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () -> client.discover(actor, resource))
                        .getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toMillis() < 1500);
        slow = false;
        Thread.sleep(650);
        huge = true;
        assertEquals(
                "MCP_GATEWAY_UNAVAILABLE",
                assertThrows(
                                ConfigurationStore.Failure.class,
                                () ->
                                        new PlatformMcpManagement(base(), TOKEN)
                                                .discover(actor, resource))
                        .getMessage());
    }
}
