package io.agentstudio.mcp.http;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.mcp.audit.OperationJournal;
import io.agentstudio.mcp.gateway.Gateway;
import io.agentstudio.mcp.identity.ResourceTestScope;
import io.agentstudio.mcp.protocol.McpFailure;
import io.agentstudio.mcp.protocol.ToolPayloads;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;

public class ManagementCallsTest {
    static final ObjectMapper JSON = new ObjectMapper();
    public static final String KEY = "controlled-management-service-key-123456789";
    @TempDir Path dir;

    static class Upstream implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger calls = new AtomicInteger(), requests = new AtomicInteger();
        final AtomicBoolean fail = new AtomicBoolean(), drift = new AtomicBoolean();

        Upstream() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/mcp",
                    x -> {
                        try {
                            requests.incrementAndGet();
                            if (!x.getRequestMethod().equals("POST")) {
                                x.sendResponseHeaders(405, -1);
                                return;
                            }
                            var input = JSON.readTree(x.getRequestBody());
                            if (!input.has("id")) {
                                x.sendResponseHeaders(202, -1);
                                return;
                            }
                            Object result =
                                    switch (input.path("method").asText()) {
                                        case "initialize" ->
                                                Map.of(
                                                        "protocolVersion",
                                                        "2025-11-25",
                                                        "capabilities",
                                                        Map.of("tools", Map.of()),
                                                        "serverInfo",
                                                        Map.of(
                                                                "name",
                                                                "controlled-test-only",
                                                                "version",
                                                                "1"));
                                        case "tools/list" ->
                                                Map.of(
                                                        "tools",
                                                        List.of(
                                                                Map.of(
                                                                        "name",
                                                                        "lookup",
                                                                        "description",
                                                                        drift.get()
                                                                                ? "changed catalog"
                                                                                : "Controlled"
                                                                                      + " readonly",
                                                                        "annotations",
                                                                        Map.of(
                                                                                "readOnlyHint",
                                                                                true),
                                                                        "inputSchema",
                                                                        Map.of(
                                                                                "type",
                                                                                "object",
                                                                                "properties",
                                                                                Map.of(
                                                                                        "offset",
                                                                                        Map.of(
                                                                                                "type",
                                                                                                "integer")),
                                                                                "required",
                                                                                List.of("offset"),
                                                                                "additionalProperties",
                                                                                false))));
                                        case "tools/call" -> {
                                            calls.incrementAndGet();
                                            if (fail.get())
                                                throw new java.io.IOException(
                                                        "controlled transport lost after dispatch");
                                            yield Map.of(
                                                    "content",
                                                    List.of(
                                                            Map.of(
                                                                    "type",
                                                                    "text",
                                                                    "text",
                                                                    "offset="
                                                                            + input.at(
                                                                                            "/params/arguments/offset")
                                                                                    .asInt())),
                                                    "isError",
                                                    false);
                                        }
                                        default -> Map.of();
                                    };
                            byte[] bytes =
                                    JSON.writeValueAsBytes(
                                            Map.of(
                                                    "jsonrpc",
                                                    "2.0",
                                                    "id",
                                                    input.get("id"),
                                                    "result",
                                                    result));
                            x.getResponseHeaders().set("Content-Type", "application/json");
                            x.sendResponseHeaders(200, bytes.length);
                            x.getResponseBody().write(bytes);
                        } catch (Exception e) {
                            try {
                                x.sendResponseHeaders(500, -1);
                            } catch (Exception ignored) {
                            }
                        } finally {
                            x.close();
                        }
                    });
            server.start();
        }

        URI endpoint() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
        }

        public void close() {
            server.stop(0);
        }
    }

    public record Response(int status, JsonNode body) {}

    public Response post(McpService service, String path, String key, Object body)
            throws Exception {
        var req =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + service.port() + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + key)
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                        .build();
        var r = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
        return new Response(r.statusCode(), JSON.readTree(r.body()));
    }

    public ResourceTestScope scope() {
        return new ResourceTestScope("tenant", "space", "user", "resource", "1", "management-test");
    }

    ObjectNode request(URI endpoint) {
        var n = JSON.createObjectNode();
        n.set("scope", JSON.valueToTree(scope()));
        n.put("endpoint", endpoint.toString()).putArray("approvedReadOnlyTools").add("lookup");
        return n;
    }

    ObjectNode call(String id, int offset) {
        var n = JSON.createObjectNode().put("operationId", id).put("tool", "lookup");
        n.putObject("arguments").put("offset", offset);
        return n;
    }

    McpService service(URI endpoint, boolean approve) throws Exception {
        return new McpService(
                        0,
                        new Gateway(
                                Set.of(endpoint),
                                Duration.ofSeconds(1),
                                dir.resolve("agent-operations")),
                        List.of(),
                        dir.resolve("service"))
                .platformIdentity(KEY, approve ? Map.of(endpoint, Set.of("lookup")) : Map.of());
    }

    JsonNode bind(McpService service, URI endpoint) throws Exception {
        var input = request(endpoint);
        var discovered = post(service, "/internal/v1/management/discover", KEY, input);
        assertEquals(200, discovered.status());
        input.put("catalogHash", discovered.body().path("catalogHash").asText());
        var bound = post(service, "/internal/v1/management/test-bindings", KEY, input);
        assertEquals(200, bound.status());
        return bound.body();
    }

    ObjectNode query() {
        var n = JSON.createObjectNode();
        n.set("scope", JSON.valueToTree(scope()));
        return n;
    }

    @Test
    void realDiscoveryCannotSelfApproveAndManagementIdentityCannotExecute() throws Exception {
        try (var upstream = new Upstream();
                var service = service(upstream.endpoint(), false)) {
            service.start();
            var d =
                    post(
                            service,
                            "/internal/v1/management/discover",
                            KEY,
                            request(upstream.endpoint()));
            assertEquals(200, d.status());
            assertFalse(d.body().path("policyApproved").asBoolean());
            assertEquals("lookup", d.body().at("/tools/0/name").asText());
            var input =
                    request(upstream.endpoint())
                            .put("catalogHash", d.body().path("catalogHash").asText());
            assertEquals(
                    403,
                    post(service, "/internal/v1/management/test-bindings", KEY, input).status());
            assertEquals(
                    401,
                    post(
                                    service,
                                    "/v1/management-tests/" + "a".repeat(64) + "/calls",
                                    KEY,
                                    call("one", 0))
                            .status());
            assertEquals(0, upstream.calls.get());
        }
    }

    @Test
    void fixedVersionToolCallReplayAuditAndIsolation() throws Exception {
        try (var upstream = new Upstream();
                var service = service(upstream.endpoint(), true)) {
            service.start();
            var binding = bind(service, upstream.endpoint());
            String token = binding.path("consumerToken").asText(),
                    path = binding.path("path").asText();
            assertEquals(
                    401,
                    post(
                                    service,
                                    "/internal/v1/management/discover",
                                    token,
                                    request(upstream.endpoint()))
                            .status());
            assertEquals(401, post(service, "/mcp/resource/1", token, Map.of()).status());
            var first = post(service, path, token, call("first", 0));
            assertEquals(200, first.status());
            assertEquals("completed", first.body().path("state").asText());
            assertTrue(first.body().has("startedAt"));
            assertTrue(first.body().has("completedAt"));
            assertTrue(first.body().path("result").toString().contains("offset=0"));
            assertEquals(200, post(service, path, token, call("second", 1)).status());
            int before = upstream.requests.get();
            assertEquals(first.body(), post(service, path, token, call("first", 0)).body());
            assertEquals(before, upstream.requests.get());
            assertEquals(409, post(service, path, token, call("first", 2)).status());
            assertEquals(2, upstream.calls.get());
            var page = post(service, "/internal/v1/management/audit", KEY, query().put("limit", 1));
            assertEquals(1, page.body().path("items").size());
            assertEquals("1", page.body().path("nextCursor").asText());
            assertFalse(page.body().at("/items/0").has("arguments"));
            assertEquals(
                    "second",
                    post(
                                    service,
                                    "/internal/v1/management/audit",
                                    KEY,
                                    query().put("cursor", "1").put("limit", 1))
                            .body()
                            .at("/items/0/operationId")
                            .asText());
            assertEquals(
                    first.body(),
                    post(
                                    service,
                                    "/internal/v1/management/audit",
                                    KEY,
                                    query().put("operationId", "first"))
                            .body());
            for (String field :
                    List.of("tenantId", "workspaceId", "actorId", "resourceId", "revision")) {
                var q = query().put("operationId", "first");
                ((ObjectNode) q.path("scope"))
                        .put(field, field.equals("revision") ? "2" : "another");
                assertEquals(404, post(service, "/internal/v1/management/audit", KEY, q).status());
            }
        }
    }

    @Test
    void unknownResultSurvivesRestartAndNeverRepeatsTool() throws Exception {
        try (var upstream = new Upstream()) {
            upstream.fail.set(true);
            String token, path;
            try (var service = service(upstream.endpoint(), true)) {
                service.start();
                var b = bind(service, upstream.endpoint());
                token = b.path("consumerToken").asText();
                path = b.path("path").asText();
                var failed = post(service, path, token, call("lost", 0));
                assertEquals(409, failed.status());
                assertEquals("TOOL_RESULT_UNKNOWN", failed.body().path("error").asText());
            }
            upstream.fail.set(false);
            int before = upstream.requests.get();
            try (var restarted = service(upstream.endpoint(), true)) {
                restarted.start();
                assertEquals(409, post(restarted, path, token, call("lost", 0)).status());
                var receipt =
                        post(
                                restarted,
                                "/internal/v1/management/audit",
                                KEY,
                                query().put("operationId", "lost"));
                assertEquals("unknown", receipt.body().path("state").asText());
                assertFalse(receipt.body().has("completedAt"));
                assertEquals(before, upstream.requests.get());
                assertEquals(1, upstream.calls.get());
            }
        }
    }

    @Test
    void schemaAndCatalogDriftRejectBeforeToolDispatchAndRevocationApplies() throws Exception {
        try (var upstream = new Upstream();
                var service = service(upstream.endpoint(), true)) {
            service.start();
            var b = bind(service, upstream.endpoint());
            String token = b.path("consumerToken").asText(), path = b.path("path").asText();
            var bad = call("bad", 0);
            bad.putObject("arguments").put("offset", "zero");
            assertEquals(
                    "INVALID_TOOL_ARGUMENTS",
                    post(service, path, token, bad).body().path("error").asText());
            assertEquals(
                    403,
                    post(service, path, token, call("denied", 0).put("tool", "delete")).status());
            upstream.drift.set(true);
            assertEquals(
                    "CATALOG_DRIFT",
                    post(service, path, token, call("drift", 0)).body().path("error").asText());
            assertEquals(0, upstream.calls.get());
            service.platformIdentity(KEY, Map.of());
            assertEquals(403, post(service, path, token, call("revoked", 0)).status());
        }
    }

    @Test
    void concurrentSameOperationDispatchesOnlyOnceAndBoundedAuditRejectsInvalidQueries()
            throws Exception {
        try (var upstream = new Upstream();
                var service = service(upstream.endpoint(), true)) {
            service.start();
            var binding = bind(service, upstream.endpoint());
            String path = binding.path("path").asText(),
                    token = binding.path("consumerToken").asText();
            var futures = new ArrayList<java.util.concurrent.CompletableFuture<Response>>();
            for (int i = 0; i < 3; i++)
                futures.add(
                        java.util.concurrent.CompletableFuture.supplyAsync(
                                () -> {
                                    try {
                                        return post(service, path, token, call("concurrent", 0));
                                    } catch (Exception e) {
                                        throw new RuntimeException(e);
                                    }
                                }));
            for (var future : futures) {
                var response = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(response.status() == 200 || response.status() == 409);
                if (response.status() == 409)
                    assertEquals("TOOL_RESULT_UNKNOWN", response.body().path("error").asText());
            }
            assertEquals(1, upstream.calls.get());
            var audit = post(service, "/internal/v1/management/audit", KEY, query());
            assertEquals(1, audit.body().path("items").size());
            for (var invalid :
                    List.of(
                            query().put("limit", 51),
                            query().put("cursor", 1),
                            query().put("cursor", "9999999999999999"),
                            query().put("operationId", "concurrent").put("limit", 1)))
                assertEquals(
                        400, post(service, "/internal/v1/management/audit", KEY, invalid).status());
            var wrong = query();
            ((ObjectNode) wrong.path("scope")).put("actorId", 4);
            assertEquals(400, post(service, "/internal/v1/management/audit", KEY, wrong).status());
        }
    }

    @Test
    void damagedStartRecordIsNotMistakenForPermissionToReplay() throws Exception {
        Path operations = dir.resolve("damaged");
        Files.createDirectories(operations);
        Files.writeString(operations.resolve("operation.json"), "");
        var count = new AtomicInteger();
        var journal = new OperationJournal(operations);
        assertEquals(
                "JOURNAL_UNAVAILABLE",
                assertThrows(
                                McpFailure.class,
                                () ->
                                        journal.execute(
                                                "operation",
                                                "fingerprint",
                                                () -> {
                                                    count.incrementAndGet();
                                                    return null;
                                                }))
                        .code);
        assertEquals(0, count.get());
        assertEquals(0, Files.size(operations.resolve("operation.json")));
    }

    @Test
    void purposeTokensCannotCrossBetweenManagementAndAgentAndAuditRedacts() {
        var issuer = new ServiceCapabilities(KEY);
        try {
            var scope = scope();
            String test = issuer.issueTest(scope, Gateway.hash(scope));
            assertNull(issuer.verify("Bearer " + test));
            assertNotNull(issuer.verifyTest("Bearer " + test));
            String agent =
                    issuer.issue(new Gateway.Scope("tenant", "space", "app"), "resource", "1");
            assertNull(issuer.verifyTest("Bearer " + agent));
            var redacted =
                    ToolPayloads.redact(
                            JSON.valueToTree(
                                    Map.of(
                                            "api_key",
                                            "private",
                                            "nested",
                                            Map.of("authorization", "private"),
                                            "text",
                                            "Bearer secret-token")));
            assertFalse(redacted.toString().contains("private"));
            assertFalse(redacted.toString().contains("secret-token"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
