package io.agentstudio.mcp.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.mcp.protocol.McpFailure;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class GatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journal;

    @Test
    void exactRouteIsRequiredAndASilentUpstreamCannotWaitIndefinitely() throws Exception {
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        upstream.createContext("/mcp", exchange -> {
            calls.incrementAndGet();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        upstream.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp");
            var gateway = new Gateway(Set.of(endpoint), Duration.ofMillis(500), journal);
            assertEquals("ENDPOINT_NOT_ALLOWED", assertThrows(McpFailure.class,
                    () -> gateway.discover(endpoint.resolve("/mcp/other"), null)).code);
            assertEquals(0, calls.get());
            assertTimeoutPreemptively(Duration.ofSeconds(6), () -> {
                var failure = assertThrows(McpFailure.class, () -> gateway.discover(endpoint, null));
                assertEquals("MCP_CONNECT_FAILED", failure.code);
            });
            assertTrue(calls.get() > 0);
        } finally {
            release.countDown();
            upstream.stop(0);
        }
    }

    @Test
    void discoversAuthorizesAndCallsARealControlledMcpEndpoint() throws Exception {
        var calls = new AtomicInteger();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext(
                "/mcp",
                exchange -> {
                    if (!exchange.getRequestMethod().equals("POST")) {
                        exchange.sendResponseHeaders(405, -1);
                        exchange.close();
                        return;
                    }
                    var request = JSON.readTree(exchange.getRequestBody());
                    if (!request.has("id")) {
                        exchange.sendResponseHeaders(202, -1);
                        exchange.close();
                        return;
                    }
                    Object result =
                            switch (request.path("method").asText()) {
                                case "initialize" ->
                                        Map.of(
                                                "protocolVersion",
                                                "2025-11-25",
                                                "capabilities",
                                                Map.of("tools", Map.of()),
                                                "serverInfo",
                                                Map.of(
                                                        "name",
                                                        "controlled-orders",
                                                        "version",
                                                        "1"));
                                case "tools/list" ->
                                        Map.of(
                                                "tools",
                                                java.util.List.of(
                                                        Map.of(
                                                                "name",
                                                                "lookup_order",
                                                                "description",
                                                                "受控只读订单查询",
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
                                                                        "additionalProperties",
                                                                        false))));
                                case "tools/call" -> {
                                    calls.incrementAndGet();
                                    yield Map.of(
                                            "content",
                                            java.util.List.of(
                                                    Map.of(
                                                            "type",
                                                            "text",
                                                            "text",
                                                            "订单已发货／offset="
                                                                    + request.at(
                                                                                    "/params/arguments/offset")
                                                                            .asInt())),
                                            "isError",
                                            false);
                                }
                                default ->
                                        throw new IllegalArgumentException("Unexpected MCP method");
                            };
                    byte[] body =
                            JSON.writeValueAsBytes(
                                    Map.of(
                                            "jsonrpc",
                                            "2.0",
                                            "id",
                                            request.get("id"),
                                            "result",
                                            result));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        upstream.start();
        try {
            URI endpoint =
                    URI.create("http://127.0.0.1:" + upstream.getAddress().getPort() + "/mcp");
            var scope = new Gateway.Scope("tenant-a", "space-a", "app-a");
            var gateway = new Gateway(Set.of(endpoint), Duration.ofSeconds(2), journal);
            var catalog = gateway.discover(endpoint, null);
            assertEquals("lookup_order", catalog.tools().get(0).name());
            var binding =
                    gateway.approve(
                            scope, "orders", "1", endpoint, null, catalog, Set.of("lookup_order"));
            var result = gateway.call(scope, binding, "op-1", "lookup_order", Map.of("offset", 0));
            assertFalse(Boolean.TRUE.equals(result.isError()));
            assertTrue(result.content().toString().contains("订单已发货／offset=0"));
            var restarted = new Gateway(Set.of(endpoint), Duration.ofSeconds(2), journal);
            assertEquals(
                    result,
                    restarted.call(scope, binding, "op-1", "lookup_order", Map.of("offset", 0)));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    McpFailure.class,
                                    () ->
                                            restarted.call(
                                                    scope,
                                                    binding,
                                                    "op-1",
                                                    "lookup_order",
                                                    Map.of("offset", 1)))
                            .code);
            assertEquals(
                    "FORBIDDEN_SCOPE",
                    assertThrows(
                                    McpFailure.class,
                                    () ->
                                            restarted.call(
                                                    new Gateway.Scope(
                                                            "tenant-b", "space-a", "app-a"),
                                                    binding,
                                                    "op-2",
                                                    "lookup_order",
                                                    Map.of()))
                            .code);
            assertEquals(
                    "TOOL_NOT_AUTHORIZED",
                    assertThrows(
                                    McpFailure.class,
                                    () ->
                                            restarted.call(
                                                    scope,
                                                    binding,
                                                    "op-3",
                                                    "delete_order",
                                                    Map.of()))
                            .code);
            assertEquals(1, calls.get());
        } finally {
            upstream.stop(0);
        }
    }
}
