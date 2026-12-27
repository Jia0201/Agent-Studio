package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

class McpGatewayPolicyApiTest {
    private final String token = "T" + UUID.randomUUID();
    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer gateway;
    private McpGatewayPolicyApi api;
    private JsonNode fixtures;
    private ObjectNode valid;
    private volatile String body;
    private volatile int status = 200;

    @BeforeEach
    void setup() throws Exception {
        fixtures = JSON.readTree(Files.readString(Path.of("../studio-contracts/fixtures/mcp-gateway-policy.json")));
        valid = (ObjectNode) fixtures.get("valid");
        body = valid.toString();
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/", exchange -> {
            try {
                requests.incrementAndGet();
                var path = exchange.getRequestURI().toString();
                boolean get = "GET".equals(exchange.getRequestMethod())
                        && "/internal/v1/management/policy".equals(path)
                        && exchange.getRequestBody().read() == -1;
                boolean put = "PUT".equals(exchange.getRequestMethod())
                        && "/internal/v1/management/rate-limit".equals(path)
                        && JSON.readTree(exchange.getRequestBody()).equals(fixtures.at("/updates/0"));
                if ((!get && !put) || !("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                if (status == 302) exchange.getResponseHeaders().set("Location", "/other");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        gateway.start();
        var origin = URI.create("http://127.0.0.1:" + gateway.getAddress().getPort());
        api = new McpGatewayPolicyApi(new PlatformMcpManagement(origin, token));
    }

    @AfterEach
    void close() {
        if (gateway != null) gateway.stop(0);
    }

    @Test
    void onlyPlatformAdminsCanConfigureTheSharedRate() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean admin = "yes".equals(exchange.getRequestHeaders().getFirst("Test-Admin"));
                var actor = new Accounts.Actor("user", "space", "tenant", "admin", "admin",
                        admin, "session", "admin", null, "workspace");
                try {
                    var response = api.handle(exchange, actor);
                    byte[] result = JSON.writeValueAsBytes(response.body());
                    exchange.sendResponseHeaders(response.status(), result.length);
                    exchange.getResponseBody().write(result);
                } catch (Failure error) {
                    exchange.sendResponseHeaders(error.status, -1);
                } catch (Exception failure) {
                    exchange.sendResponseHeaders(500, -1);
                }
            }
        });
        server.start();
        try {
            var url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/api/studio/mcp-gateway/rate-limit");
            var client = HttpClient.newHttpClient();
            var req = HttpRequest.newBuilder(url).header("Content-Type", "application/json");
            var update = HttpRequest.BodyPublishers.ofString(fixtures.at("/updates/0").toString());
            var read = HttpResponse.BodyHandlers.ofString();
            assertEquals(403, client.send(req.PUT(update).build(), read).statusCode());
            req.header("Test-Admin", "yes");
            for (var invalid : fixtures.path("invalidUpdates")) {
                assertEquals(400, client.send(req.PUT(HttpRequest.BodyPublishers.ofString(invalid.toString()))
                        .build(), read).statusCode());
            }
            assertEquals(0, requests.get());
            body = JSON.createObjectNode().put("enabled", true).put("revision", 1)
                    .put("requestsPerSecond", 50).toString();
            var response = client.send(req.PUT(update).build(), read);
            assertEquals(200, response.statusCode());
            assertEquals(JSON.readTree(body), JSON.readTree(response.body()));
            valid.set("rateLimit", JSON.readTree(body));
            body = valid.toString();
            assertEquals(valid, api.policy());
            assertEquals(503, client.send(req.PUT(update).build(), read).statusCode());
            status = 409;
            assertEquals(409, client.send(req.PUT(update).build(), read).statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readsCurrentGatewayPolicyAndKeepsMaskedEndpointsDistinct() {
        assertEquals(valid, api.policy());
        var endpoints = (ArrayNode) valid.get("endpoints");
        endpoints.addObject().put("endpoint", endpoints.get(1).get("endpoint").textValue())
                .putArray("tools").add("lookup");
        valid.put("approvedHttpToolCount", 2);
        body = valid.toString();
        assertEquals(valid, api.policy());
        assertEquals(2, requests.get());
    }

    @Test
    void invalidContractExamplesAndInvalidPortsNeverReachTheBrowser() {
        for (var example : fixtures.path("invalid")) {
            var source = valid.deepCopy();
            var field = example.get(0).textValue();
            int separator = field.lastIndexOf('.');
            var parent = separator < 0 ? source : (ObjectNode) source.at(
                    "/" + field.substring(0, separator).replace('.', '/'));
            parent.set(field.substring(separator + 1), example.get(1));
            body = source.toString();
            unavailable();
        }
        body = valid.toString().replace("example.org", "example.org:99999");
        unavailable();
    }

    @Test
    void rejectsRedirectsOldGatewaysAndPrivateDiagnostics() {
        status = 302;
        unavailable();
        assertEquals(1, requests.get());
        status = 404;
        body = JSON.createObjectNode().put("error", token).toString();
        unavailable();
        status = 200;
        body = "{}";
        unavailable();
        body = valid + " {}";
        unavailable();
        body = valid.toString().replace("\"enabled\":false", "\"enabled\":true,\"enabled\":false");
        unavailable();
        body = valid.toString().replace("search", token);
        unavailable();
    }

    private void unavailable() {
        var error = assertThrows(Failure.class, api::policy);
        assertEquals(503, error.status);
        assertEquals("MCP_GATEWAY_UNAVAILABLE", error.getMessage());
        assertNull(error.getCause());
    }
}
