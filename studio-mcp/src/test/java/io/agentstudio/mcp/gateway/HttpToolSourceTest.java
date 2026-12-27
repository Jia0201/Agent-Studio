package io.agentstudio.mcp.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.mcp.http.ManagementCallsTest;
import io.agentstudio.mcp.http.McpService;
import io.agentstudio.mcp.protocol.McpFailure;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;

class HttpToolSourceTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String KEY = ManagementCallsTest.KEY,
            SECRET = "controlled-upstream-secret-938",
            CREDENTIAL = "00000000-0000-4000-8000-000000000001";
    @TempDir Path dir;
    final ManagementCallsTest helpers = new ManagementCallsTest();

    static class HttpUpstream implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();
        volatile JsonNode request;
        volatile String query, path, auth, header;
        volatile String mode = "success";

        HttpUpstream() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext(
                    "/",
                    x -> {
                        try {
                            calls.incrementAndGet();
                            path = x.getRequestURI().getRawPath();
                            query = x.getRequestURI().getRawQuery();
                            auth = x.getRequestHeaders().getFirst("Authorization");
                            header = x.getRequestHeaders().getFirst("X-Value");
                            var bytes = x.getRequestBody().readAllBytes();
                            request =
                                    bytes.length == 0
                                            ? JSON.createObjectNode()
                                            : JSON.readTree(bytes);
                            if (mode.equals("lost")) {
                                x.close();
                                return;
                            }
                            if (mode.equals("redirect")) {
                                x.getResponseHeaders()
                                        .set("Location", "http://127.0.0.1:1/forbidden");
                                x.sendResponseHeaders(302, -1);
                                return;
                            }
                            if (mode.equals("slow")) Thread.sleep(500);
                            JsonNode result =
                                    mode.equals("array")
                                            ? JSON.readTree("[0,false,null,\"\"]")
                                            : JSON.createObjectNode()
                                                    .put("ok", !mode.equals("business-error"))
                                                    .put(
                                                            "value",
                                                            mode.equals("schema-error")
                                                                    ? "not-an-integer"
                                                                    : "0")
                                                    .put(
                                                            "echo",
                                                            auth == null
                                                                    ? ""
                                                                    : auth.replace("Bearer ", ""));
                            if (result.isObject() && !mode.equals("schema-error"))
                                ((ObjectNode) result).put("value", 0);
                            byte[] output = JSON.writeValueAsBytes(result);
                            x.getResponseHeaders().set("Content-Type", "application/json");
                            x.sendResponseHeaders(200, output.length);
                            x.getResponseBody().write(output);
                        } catch (Exception ignored) {
                        } finally {
                            x.close();
                        }
                    });
            server.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        public void close() {
            server.stop(0);
        }
    }

    ObjectNode tool(URI origin) throws Exception {
        return (ObjectNode)
                JSON.readTree(
                        """
{"name":"lookup","enabled":true,"description":"Controlled read-only POST lookup","request":{"method":"POST","url":"URL/orders/{id}","timeoutMs":1000},"inputSchema":{"type":"object","properties":{"id":{"type":"string"},"zero":{"type":"integer"},"flag":{"type":"boolean"},"empty":{"type":"string"},"nil":{"type":"null"}},"required":["id","zero","flag","empty","nil"],"additionalProperties":false},"outputSchema":{"type":"object","properties":{"ok":{"type":"boolean"},"value":{"type":"integer"},"echo":{"type":"string"}},"required":["ok","value"]},"mappings":[{"from":"/id","in":"path","target":"id"},{"from":"/zero","in":"query","target":"offset"},{"from":"/empty","in":"query","target":"filter"},{"from":"/flag","in":"header","target":"X-Value"},{"from":"/zero","in":"body","target":"/nested/zero"},{"from":"/flag","in":"body","target":"/nested/flag"},{"from":"/empty","in":"body","target":"/nested/empty"},{"from":"/nil","in":"body","target":"/nested/nil"}],"response":{"success":{"statusCodes":[200],"assertions":[{"from":"/ok","operator":"equals","value":true}]}}}
"""
                                .replace("URL", origin.toString()));
    }

    ObjectNode source(JsonNode tool) {
        var n = JSON.createObjectNode().put("sourceType", "http");
        n.putArray("tools").add(tool);
        return n;
    }

    ObjectNode request(JsonNode source) {
        var n = JSON.createObjectNode();
        n.set("scope", JSON.valueToTree(helpers.scope()));
        n.set("source", source);
        n.putArray("approvedReadOnlyTools").add("lookup");
        return n;
    }

    Map<String, Object> args() {
        var a = new LinkedHashMap<String, Object>();
        a.put("id", "a b");
        a.put("zero", 0);
        a.put("flag", false);
        a.put("empty", "");
        a.put("nil", null);
        return a;
    }

    JsonNode binding(McpService service, JsonNode request) throws Exception {
        var d = helpers.post(service, "/internal/v1/management/discover", KEY, request);
        assertEquals(200, d.status(), d.body().toString());
        ((ObjectNode) request).put("catalogHash", d.body().path("catalogHash").asText());
        var b = helpers.post(service, "/internal/v1/management/test-bindings", KEY, request);
        assertEquals(200, b.status(), b.body().toString());
        return b.body();
    }

    JsonNode call(String operation) {
        var n = JSON.createObjectNode().put("operationId", operation).put("tool", "lookup");
        n.set("arguments", JSON.valueToTree(args()));
        return n;
    }

    McpService service(URI origin, JsonNode tool, boolean approve) throws Exception {
        return new McpService(
                        0,
                        new Gateway(
                                Set.of(origin), Duration.ofSeconds(1), dir.resolve("operations")),
                        List.of(),
                        dir.resolve("service"))
                .platformIdentity(KEY, Map.of())
                .httpToolPolicies(approve ? Set.of(HttpToolAdapter.digest(tool)) : Set.of());
    }

    @Test
    void oneGlobalBudgetCoversDifferentEndpointsAcrossDebugAndRuntime() throws Exception {
        try (var first = new HttpUpstream(); var second = new HttpUpstream()) {
            var toolA = tool(first.origin());
            var toolB = tool(second.origin());
            var clock = java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC);
            var gateway = new Gateway(Set.of(first.origin(), second.origin()), Duration.ofSeconds(2),
                    Map.of(), dir.resolve("operations"), null, Duration.ofSeconds(2), clock);
            gateway.configureRateLimit(0, 1);
            try (var service = new McpService(0, gateway, List.of(), dir.resolve("service"))
                    .platformIdentity(KEY, Map.of())
                    .httpToolPolicies(Set.of(HttpToolAdapter.digest(toolA), HttpToolAdapter.digest(toolB)))) {
                service.start();
                var debug = binding(service, request(source(toolA)));
                String path = debug.path("path").asText();
                String token = debug.path("consumerToken").asText();
                var q = request(source(toolB));
                var discovered = helpers.post(service, "/internal/v1/management/discover", KEY, q);
                q.set("scope", JSON.valueToTree(new Gateway.Scope("other", "another", "app")));
                q.put("connectionId", "resource").put("revision", "1")
                        .put("catalogHash", discovered.body().path("catalogHash").asText());
                var runtime = helpers.post(service, "/internal/v1/bindings", KEY, q);
                assertEquals(200, runtime.status());
                String agent = runtime.body().path("consumerToken").asText();
                String route = "/v1/bindings/resource/1/calls";
                assertEquals(200, helpers.post(service, path, token, call("first")).status());
                assertEquals(200, helpers.post(service, path, token, call("first")).status());
                assertEquals(429, helpers.post(service, path, token, call("different")).status());
                var blocked = helpers.post(service, route, agent, call("second"));
                assertEquals(429, blocked.status());
                assertEquals("MCP_RATE_LIMITED", blocked.body().path("error").asText());
                assertEquals(1, first.calls.get());
                assertEquals(0, second.calls.get());
                gateway.configureRateLimit(1, 2);
                assertEquals(200, helpers.post(service, route, agent, call("second")).status());
                assertEquals(200, helpers.post(service, route, agent, call("second")).status());
                assertEquals(429, helpers.post(service, path, token, call("third")).status());
                assertEquals(1, second.calls.get());
            }
        }
    }

    @Test
    void mappingPreservesZeroFalseEmptyNullAndCredentialNeverLeaks() throws Exception {
        try (var upstream = new HttpUpstream()) {
            var tool = tool(upstream.origin());
            var source = source(tool);
            source.putObject("authentication")
                    .put("type", "bearer")
                    .putObject("credentialRef")
                    .put("id", CREDENTIAL)
                    .put("revision", "1");
            var request = request(source);
            request.putObject("credentials").put(CREDENTIAL + "@1", SECRET);
            try (var service = service(upstream.origin(), tool, true)) {
                service.httpToolPolicies(Set.of(Gateway.httpToolApprovalDigest(source, "lookup")));
                service.start();
                var b = binding(service, request);
                var r =
                        helpers.post(
                                service,
                                b.path("path").asText(),
                                b.path("consumerToken").asText(),
                                call("first"));
                assertEquals(200, r.status(), r.body().toString());
                assertFalse(r.body().toString().contains(SECRET));
                assertEquals("Bearer " + SECRET, upstream.auth);
                assertEquals("/orders/a%20b", upstream.path);
                assertEquals("offset=0&filter=", upstream.query);
                assertEquals("false", upstream.header);
                assertEquals(0, upstream.request.at("/nested/zero").asInt());
                assertFalse(upstream.request.at("/nested/flag").asBoolean());
                assertEquals("", upstream.request.at("/nested/empty").asText());
                assertTrue(upstream.request.at("/nested/nil").isNull());
                assertEquals(1, upstream.calls.get());
                assertEquals(
                        r.body(),
                        helpers.post(
                                        service,
                                        b.path("path").asText(),
                                        b.path("consumerToken").asText(),
                                        call("first"))
                                .body());
                assertEquals(1, upstream.calls.get());
                var revoked =
                        helpers.post(
                                service,
                                "/internal/v1/credentials/revoke",
                                KEY,
                                Map.of("credentialId", CREDENTIAL));
                assertEquals(200, revoked.status());
                assertEquals(
                        "CREDENTIAL_REVOKED",
                        helpers.post(
                                        service,
                                        b.path("path").asText(),
                                        b.path("consumerToken").asText(),
                                        call("second"))
                                .body()
                                .path("error")
                                .asText());
                assertEquals(1, upstream.calls.get());
                try (var files = Files.walk(dir)) {
                    for (Path p : files.filter(Files::isRegularFile).toList())
                        assertFalse(Files.readString(p).contains(SECRET), p.toString());
                }
            }
        }
    }

    @Test
    void approvalIsFullDefinitionNotMethodOrToolNameAndBusinessErrorsAreNotSuccess()
            throws Exception {
        try (var upstream = new HttpUpstream()) {
            var tool = tool(upstream.origin());
            try (var service = service(upstream.origin(), tool, false)) {
                service.start();
                var q = request(source(tool));
                var d = helpers.post(service, "/internal/v1/management/discover", KEY, q);
                assertFalse(d.body().path("policyApproved").asBoolean());
                q.put("catalogHash", d.body().path("catalogHash").asText());
                assertEquals(
                        "HTTP_TOOL_APPROVAL_REQUIRED",
                        helpers.post(service, "/internal/v1/management/test-bindings", KEY, q)
                                .body()
                                .path("error")
                                .asText());
                assertEquals(0, upstream.calls.get());
            }
            var adapter =
                    new HttpToolAdapter(
                            Set.of(upstream.origin()), Set.of(HttpToolAdapter.digest(tool)));
            upstream.mode = "business-error";
            var business = adapter.call(tool, args(), null);
            assertTrue(business.isError());
            assertTrue(business.content().toString().contains("HTTP_BUSINESS_ERROR"));
            upstream.mode = "schema-error";
            assertTrue(
                    adapter.call(tool, args(), null)
                            .content()
                            .toString()
                            .contains("HTTP_OUTPUT_SCHEMA_MISMATCH"));
            var altered = tool.deepCopy();
            ((ObjectNode) altered.path("request")).put("url", upstream.origin() + "/changed/{id}");
            assertEquals(
                    "HTTP_TOOL_APPROVAL_REQUIRED",
                    assertThrows(McpFailure.class, () -> adapter.call(altered, args(), null)).code);
        }
    }

    @Test
    void unknownTimeoutIsPersistedAndNotReplayed() throws Exception {
        try (var upstream = new HttpUpstream()) {
            var tool = tool(upstream.origin());
            ((ObjectNode) tool.path("request")).put("timeoutMs", 100);
            try (var service = service(upstream.origin(), tool, true)) {
                service.start();
                var b = binding(service, request(source(tool)));
                upstream.mode = "slow";
                var first =
                        helpers.post(
                                service,
                                b.path("path").asText(),
                                b.path("consumerToken").asText(),
                                call("timeout"));
                assertEquals("TOOL_RESULT_UNKNOWN", first.body().path("error").asText());
                Thread.sleep(550);
                upstream.mode = "success";
                assertEquals(
                        "TOOL_RESULT_UNKNOWN",
                        helpers.post(
                                        service,
                                        b.path("path").asText(),
                                        b.path("consumerToken").asText(),
                                        call("timeout"))
                                .body()
                                .path("error")
                                .asText());
                assertEquals(1, upstream.calls.get());
            }
        }
    }

    @Test
    void rootMappingsSupportArraysAndNoRedirects() throws Exception {
        try (var upstream = new HttpUpstream()) {
            var tool = tool(upstream.origin());
            ((ObjectNode) tool.path("request")).put("url", upstream.origin() + "/root");
            tool.putArray("mappings")
                    .addObject()
                    .put("from", "")
                    .put("in", "body")
                    .put("target", "");
            tool.remove("outputSchema");
            var response = (ObjectNode) tool.path("response");
            response.putArray("fields").addObject().put("name", "data").put("from", "");
            ((ObjectNode) response.path("success"))
                    .putArray("assertions")
                    .addObject()
                    .put("from", "")
                    .put("operator", "exists");
            var adapter =
                    new HttpToolAdapter(
                            Set.of(upstream.origin()), Set.of(HttpToolAdapter.digest(tool)));
            upstream.mode = "array";
            var result = adapter.call(tool, args(), null);
            assertFalse(result.isError());
            assertEquals(JSON.valueToTree(args()), upstream.request);
            assertTrue(JSON.valueToTree(result.structuredContent()).path("data").isArray());
            upstream.mode = "redirect";
            assertTrue(adapter.call(tool, args(), null).isError());
            assertEquals(2, upstream.calls.get());
        }
    }

    @Test
    void actualSdkFormalConsumerUsesSameHttpToolAndPinnedOutputSchema() throws Exception {
        try (var upstream = new HttpUpstream()) {
            var tool = tool(upstream.origin());
            try (var service = service(upstream.origin(), tool, true)) {
                service.start();
                var q = request(source(tool));
                var d = helpers.post(service, "/internal/v1/management/discover", KEY, q);
                q.set("scope", JSON.valueToTree(new Gateway.Scope("tenant", "space", "app")));
                q.put("connectionId", "resource")
                        .put("revision", "1")
                        .put("catalogHash", d.body().path("catalogHash").asText());
                var r = helpers.post(service, "/internal/v1/bindings", KEY, q);
                assertEquals(200, r.status(), r.body().toString());
                var transport =
                        HttpClientStreamableHttpTransport.builder(
                                        "http://127.0.0.1:" + service.port())
                                .endpoint(r.body().path("path").asText())
                                .resumableStreams(false)
                                .openConnectionOnStartup(false)
                                .requestBuilder(
                                        HttpRequest.newBuilder()
                                                .header(
                                                        "Authorization",
                                                        "Bearer "
                                                                + r.body()
                                                                        .path("consumerToken")
                                                                        .asText())
                                                .header("X-Operation-ID", "sdk-call"))
                                .build();
                try (var client =
                        McpClient.sync(transport).requestTimeout(Duration.ofSeconds(3)).build()) {
                    client.initialize();
                    var catalog = client.listTools();
                    assertEquals(1, catalog.tools().size());
                    assertNotNull(catalog.tools().get(0).outputSchema());
                    var result =
                            client.callTool(
                                    McpSchema.CallToolRequest.builder("lookup")
                                            .arguments(args())
                                            .build());
                    assertFalse(result.isError());
                    assertEquals(
                            0, JSON.valueToTree(result.structuredContent()).path("value").asInt());
                    assertEquals(1, upstream.calls.get());
                }
                q.put("catalogHash", "a".repeat(64));
                assertEquals(
                        "CATALOG_DRIFT",
                        helpers.post(service, "/internal/v1/bindings", KEY, q)
                                .body()
                                .path("error")
                                .asText());
            }
        }
    }

    @Test
    void scrubHandlesActualSecretEchoAndNestedJsonText() {
        var v =
                JSON.createObjectNode()
                        .put(
                                "text",
                                "{\"authorization\":\"private\",\"message\":\"" + SECRET + "\"}")
                        .put("free", "echo " + SECRET);
        var clean =
                HttpToolAdapter.scrub(
                        v, new HttpToolAdapter.SecretHeader("Authorization", "Bearer " + SECRET));
        assertFalse(clean.toString().contains(SECRET));
        assertFalse(clean.toString().contains("private"));
    }

    @Test
    void inheritedAuthenticationRevisionIsPartOfOperatorApprovalAndRestartCannotInventCredentials()
            throws Exception {
        try (var upstream = new HttpUpstream()) {
            var tool = tool(upstream.origin());
            var config = source(tool);
            config.putObject("authentication")
                    .put("type", "bearer")
                    .putObject("credentialRef")
                    .put("id", CREDENTIAL)
                    .put("revision", "1");
            var gateway =
                    new Gateway(
                            Set.of(upstream.origin()), Duration.ofSeconds(1), dir.resolve("first"));
            gateway.sources.approvals(Set.of(Gateway.httpToolApprovalDigest(config, "lookup")));
            var binding =
                    gateway.sources.register(
                            config, JSON.valueToTree(Map.of(CREDENTIAL + "@1", SECRET)));
            gateway.sources.approved(binding, Set.of("lookup"), Map.of());
            var changed = config.deepCopy();
            ((ObjectNode) changed.at("/authentication/credentialRef")).put("revision", "2");
            var changedSource =
                    gateway.sources.register(
                            changed,
                            JSON.valueToTree(Map.of(CREDENTIAL + "@2", "controlled-new-secret")));
            assertEquals(
                    "HTTP_TOOL_APPROVAL_REQUIRED",
                    assertThrows(
                                    McpFailure.class,
                                    () ->
                                            gateway.sources.approved(
                                                    changedSource, Set.of("lookup"), Map.of()))
                            .code);
            var restarted =
                    new Gateway(
                            Set.of(upstream.origin()),
                            Duration.ofSeconds(1),
                            dir.resolve("second"));
            restarted.sources.approvals(Set.of(Gateway.httpToolApprovalDigest(config, "lookup")));
            assertEquals(
                    "CREDENTIAL_UNAVAILABLE",
                    assertThrows(
                                    McpFailure.class,
                                    () ->
                                            restarted.sources.approved(
                                                    binding, Set.of("lookup"), Map.of()))
                            .code);
            assertEquals(0, upstream.calls.get());
        }
    }

    @Test
    void remoteSdkAuthenticationPreservesUpstreamSchemaAndRejectsCatalogDrift() throws Exception {
        var count = new AtomicInteger();
        var badAuth = new AtomicInteger();
        var drift = new AtomicBoolean();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/mcp",
                x -> {
                    try {
                        if (!("Bearer " + SECRET)
                                .equals(x.getRequestHeaders().getFirst("Authorization"))) {
                            badAuth.incrementAndGet();
                            x.sendResponseHeaders(401, -1);
                            return;
                        }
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
                                                            "controlled-auth-only",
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
                                                                            ? "changed"
                                                                            : "fixed",
                                                                    "inputSchema",
                                                                    Map.of(
                                                                            "type",
                                                                            "object",
                                                                            "properties",
                                                                            Map.of()),
                                                                    "outputSchema",
                                                                    Map.of(
                                                                            "type",
                                                                            "object",
                                                                            "properties",
                                                                            Map.of(
                                                                                    "value",
                                                                                    Map.of(
                                                                                            "type",
                                                                                            "integer"))))));
                                    case "tools/call" -> {
                                        count.incrementAndGet();
                                        yield Map.of(
                                                "content",
                                                List.of(
                                                        Map.of(
                                                                "type",
                                                                "text",
                                                                "text",
                                                                "echo " + SECRET)),
                                                "structuredContent",
                                                Map.of("value", 0),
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
                                                input.path("id"),
                                                "result",
                                                result));
                        x.getResponseHeaders().set("Content-Type", "application/json");
                        x.sendResponseHeaders(200, bytes.length);
                        x.getResponseBody().write(bytes);
                    } catch (Exception ignored) {
                        try {
                            x.sendResponseHeaders(500, -1);
                        } catch (Exception ignoredAgain) {
                        }
                    } finally {
                        x.close();
                    }
                });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
            var gateway =
                    new Gateway(Set.of(endpoint), Duration.ofSeconds(1), dir.resolve("remote"));
            var config =
                    JSON.createObjectNode()
                            .put("sourceType", "remote_mcp")
                            .put("url", endpoint.toString());
            config.putArray("tools").addObject().put("name", "lookup").put("enabled", true);
            config.putObject("authentication")
                    .put("type", "bearer")
                    .putObject("credentialRef")
                    .put("id", CREDENTIAL)
                    .put("revision", "1");
            var source =
                    gateway.sources.register(
                            config, JSON.valueToTree(Map.of(CREDENTIAL + "@1", SECRET)));
            var catalog = gateway.sources.discover(source);
            assertEquals(
                    "integer",
                    JSON.valueToTree(catalog.tools().get(0).outputSchema())
                            .at("/properties/value/type")
                            .asText());
            gateway.sources.approved(source, Set.of("lookup"), Map.of(endpoint, Set.of("lookup")));
            var binding =
                    new Gateway.Binding(
                            new Gateway.Scope("tenant", "space", "app"),
                            "remote",
                            "1",
                            endpoint,
                            null,
                            catalog,
                            Set.of("lookup"),
                            source);
            var result = gateway.call(binding.scope(), binding, "remote-op", "lookup", Map.of());
            assertFalse(JSON.valueToTree(result).toString().contains(SECRET));
            assertEquals(1, count.get());
            assertEquals(0, badAuth.get());
            drift.set(true);
            assertEquals(
                    "CATALOG_DRIFT",
                    assertThrows(
                                    McpFailure.class,
                                    () ->
                                            gateway.call(
                                                    binding.scope(),
                                                    binding,
                                                    "drift",
                                                    "lookup",
                                                    Map.of()))
                            .code);
            assertEquals(1, count.get());
        } finally {
            server.stop(0);
        }
    }
}
