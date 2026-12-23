package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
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
                if (!"GET".equals(exchange.getRequestMethod())
                        || !"/internal/v1/management/policy".equals(exchange.getRequestURI().toString())
                        || !("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || exchange.getRequestBody().read() != -1) {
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
