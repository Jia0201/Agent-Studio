package io.agentstudio.agent.runtime.support;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec.McpServerSpec;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class StudioMcpToolClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "mcp1.synthetic.signature";
    private static final String ID = "12345678-abcd-1234-abcd-123456789012";

    private static McpServerSpec server(String url) {
        return new McpServerSpec(ID, url, List.of("lookup"),
                Map.of("Authorization", "Bearer " + TOKEN), "PT3S");
    }

    @Test
    void rejectsUntrustedBindingsAndAmbiguousToolsetsBeforeNetwork() {
        String origin = "http://127.0.0.1:18105";
        String path = "/mcp/" + ID + "/5";
        var client = new StudioMcpToolClient(origin);
        for (String url : List.of(origin + path + "?q=1", origin + path + "#other",
                origin + "/mcp/different/5", origin + path + "/../6",
                "http://127.0.0.1:18106" + path, "https://other.invalid" + path)) {
            assertThrows(SecurityException.class, () -> client.discoverTools(List.of(server(url))));
        }
        var valid = server(origin + path);
        assertFalse(valid.toString().contains(TOKEN));
        assertThrows(SecurityException.class, () -> client.discoverTools(List.of(valid, valid)));
        assertThrows(SecurityException.class, () -> client.callTool(valid, "write", JSON.createObjectNode()));
        assertThrows(SecurityException.class, () -> client.discoverTools(List.of(new McpServerSpec(
                ID, valid.url(), List.of("lookup"), Map.of("Authorization", "Bearer mcptest1.fake.signature"), ""))));
        assertThrows(SecurityException.class, () -> client.discoverTools(List.of(new McpServerSpec(
                ID, valid.url(), List.of("lookup"), Map.of("Authorization", "Bearer " + TOKEN, "X-Token", TOKEN), ""))));
    }

    @Test
    void listsIndependentCataloguesConcurrentlyAfterValidatingAllBindings() throws Exception {
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var threads = Executors.newFixedThreadPool(2);
        http.setExecutor(threads);
        var arrived = new CountDownLatch(2);
        http.createContext("/mcp/", exchange -> {
            try (exchange) {
                var input = JSON.readTree(exchange.getRequestBody());
                if (!"tools/list".equals(input.path("method").asText())) return;
                arrived.countDown();
                try {
                    if (!arrived.await(2, TimeUnit.SECONDS)) return;
                } catch (InterruptedException cancelled) {
                    Thread.currentThread().interrupt();
                    return;
                }
                var reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", input.get("id"));
                String name = exchange.getRequestURI().getPath().endsWith("/5") ? "lookup" : "quote";
                reply.putObject("result").putArray("tools").addObject().put("name", name).putObject("inputSchema");
                byte[] bytes = JSON.writeValueAsBytes(reply);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        http.start();
        try {
            var origin = "http://127.0.0.1:" + http.getAddress().getPort();
            var client = new StudioMcpToolClient(origin);
            var first = server(origin + "/mcp/" + ID + "/5");
            var second = new McpServerSpec("other", origin + "/mcp/other/6", List.of("quote"),
                    first.headers(), "PT3S");
            assertThrows(SecurityException.class, () -> client.discoverTools(List.of(first, second, first)));
            assertEquals(2, arrived.getCount());
            assertEquals(List.of("lookup", "quote"), client.discoverTools(List.of(first, second)).stream()
                    .map(StudioMcpToolClient.DiscoveredTool::name).toList());
            var missing = new McpServerSpec("other", second.url(), List.of("unavailable"), first.headers(), "PT3S");
            assertEquals("MCP_CATALOG_DRIFT", assertThrows(IllegalStateException.class,
                    () -> client.discoverTools(List.of(first, missing))).getMessage());
        } finally {
            http.stop(0);
            threads.shutdownNow();
        }
    }

    @Test
    void controlledCatalogAndCallsNeverForwardErrorsOrEchoedHeader() throws Exception {
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mode = new AtomicReference<>("ok");
        var calls = new AtomicInteger();
        String path = "/mcp/" + ID + "/5";
        http.createContext(path, exchange -> {
            try (exchange) {
                if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                calls.incrementAndGet();
                var input = JSON.readTree(exchange.getRequestBody());
                var reply = JSON.createObjectNode().put("jsonrpc", "2.0");
                reply.set("id", input.get("id"));
                if (mode.get().equals("error")) reply.putObject("error").put("message", TOKEN);
                else if ("tools/list".equals(input.path("method").asText())) {
                    var tools = reply.putObject("result").putArray("tools");
                    tools.addObject().put("name", "unapproved");
                    tools.addObject().put("name", "lookup").putObject("inputSchema").put("type", "object");
                } else {
                    reply.putObject("result").put("isError", mode.get().equals("failed"))
                            .putArray("content").addObject()
                            .put("type", "text").put("text", mode.get().equals("echo") ? TOKEN : "sample");
                }
                byte[] bytes = JSON.writeValueAsBytes(reply);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        http.start();
        try {
            String origin = "http://127.0.0.1:" + http.getAddress().getPort();
            var client = new StudioMcpToolClient(origin);
            var server = server(origin + path);
            assertEquals(List.of("lookup"), client.discoverTools(List.of(server)).stream()
                    .map(StudioMcpToolClient.DiscoveredTool::name).toList());
            assertEquals("sample", client.callTool(server, "lookup", JSON.createObjectNode()));
            for (String error : List.of("failed", "echo", "error")) {
                mode.set(error);
                var failure = assertThrows(IllegalStateException.class,
                        () -> client.callTool(server, "lookup", JSON.createObjectNode()));
                assertFalse(failure.toString().contains(TOKEN));
            }
            var failed = assertThrows(IllegalStateException.class,
                    () -> client.discoverTools(List.of(server)));
            assertEquals("MCP_DISCOVERY_FAILED", failed.getMessage());
            assertEquals(6, calls.get());
        } finally {
            http.stop(0);
        }
    }
}
