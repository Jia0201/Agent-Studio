package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class BuilderPreviewGatewayTest {
    private static final String CONTROL = "control-".repeat(6);
    private static final String INTERNAL = "internal-".repeat(6);
    private static final String OWNER = "namespace:default:scope";
    private static final String PATH = "/api/sessions/dp/events/stream?after=0&event_deltas=agent.message";

    @Test
    void isolatedModelCallsAreSeparatedWithinOneRootRun() throws Exception {
        var session = new RuntimeChatSession("chat", "dp", "dp", "builder", "tenant", "ns", "title",
                RuntimeKind.AGENTSCOPE, Instant.now());
        var store = new InMemoryEventStore();
        var mapper = new ObjectMapper();
        var hidden = mapper.createObjectNode().put("delta", "private");
        store.emit("dp", "span.model_request_start", "r", "reply", null, hidden);
        store.emit("dp", "agent.output.delta", "r", "reply", null, mapper.createObjectNode().put("delta", "开头"));
        store.emit("dp", "tool.call", "r", "reply", null, hidden);
        store.emit("dp", "tool.result", "r", "reply", null, hidden);
        store.emit("dp", "span.model_request_start", "r", "reply", null, hidden);
        store.emit("dp", "agent.output.delta", "r", "reply", "child", hidden);
        store.emit("dp", "agent.output.delta", "r", "reply", null, mapper.createObjectNode().put("delta", "回答"));
        store.emit("dp", "agent.output.delta", "r", "reply", null, mapper.createObjectNode().put("delta", "结束"));
        store.emit("dp", "agent.output.delta", "foreign", "reply", null, hidden);
        store.emit("dp", "session.status_idle", "r", "reply", null, hidden);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                BuilderPreviewRelay.isolated(exchange, session, store);
            } catch (Exception failed) {
                throw new java.io.IOException(failed);
            }
        });
        server.start();
        try {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + PATH);
            var response = get(HttpClient.newHttpClient(), uri, null, false);
            assertEquals(200, response.statusCode());
            assertFalse(response.body().contains("private"));
            var frames = response.body().lines().filter(s -> s.startsWith("data:"))
                    .map(s -> s.substring(5)).toList();
            assertEquals(5, frames.size());
            var first = mapper.readTree(frames.get(0));
            var next = mapper.readTree(frames.get(2));
            assertEquals("event_start", first.path("type").asText());
            assertEquals("event_start", next.path("type").asText());
            assertNotEquals(first.at("/payload/event_id"), next.at("/payload/event_id"));
            for (int i : List.of(3, 4)) {
                var frame = mapper.readTree(frames.get(i));
                assertEquals(next.at("/payload/event_id"), frame.at("/payload/event_id"));
                assertEquals(i == 3 ? "回答" : "结束", frame.at("/payload/delta").asText());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void controlStreamRelaysSmallNativeFramesBeforeUpstreamCloses() throws Exception {
        var origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var received = List.of(new CountDownLatch(1), new CountDownLatch(1));
        var live = new AtomicInteger();
        origin.createContext("/", exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath();
                if (path.equals("/api/v1/sessions/session/events/stream")) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    var output = exchange.getResponseBody();
                    for (int i = 0; i < received.size(); i++) {
                        output.write(("data: {\"seq\":" + i + "}\n\n").getBytes(StandardCharsets.UTF_8));
                        output.flush();
                        if (!received.get(i).await(3, TimeUnit.SECONDS)) return;
                        live.incrementAndGet();
                    }
                } else {
                    String body = path.equals("/api/v1/chats")
                            ? "{\"chat\":{\"id\":\"chat\",\"sessionId\":\"session\",\"runtimeSessionId\":\"dp\"}}" : "{}";
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        origin.start();
        URI base = URI.create("http://127.0.0.1:" + origin.getAddress().getPort());
        var proxy = new AgentScopeProxyEngine(base, base, "synthetic-control", "synthetic-upstream");
        var registry = new RuntimeRegistry(
                RuntimeKind.AGENTSCOPE, Set.of(RuntimeKind.AGENTSCOPE), List.of(proxy));
        var access = RuntimeAccess.load("127.0.0.1", Map.of(
                "STUDIO_AGENT_RUNTIME_TOKEN", CONTROL, "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", INTERNAL));
        try (var gateway = new MultiRuntimeHttpServer("127.0.0.1", 0, registry, access)) {
            gateway.start();
            register(registry, "ordinary", "ordinary");
            var uri = URI.create("http://127.0.0.1:" + gateway.port()
                    + "/api/v1/sessions/session/events/stream?tenant=default&namespace=scope&after=0");
            var connection = (java.net.HttpURLConnection) uri.toURL().openConnection(java.net.Proxy.NO_PROXY);
            connection.setRequestProperty("Authorization", "Bearer " + CONTROL);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                for (int i = 0; i < received.size(); i++) {
                    assertEquals("data: {\"seq\":" + i + "}", reader.readLine());
                    assertEquals("", reader.readLine());
                    received.get(i).countDown();
                }
                assertNull(reader.readLine());
            } finally {
                connection.disconnect();
            }
            assertEquals(2, live.get());
        } finally {
            received.forEach(CountDownLatch::countDown);
            origin.stop(0);
        }
    }

    @Test
    void onlyScopedBuilderAgentScopePreviewsCrossTheServiceBoundary() throws Exception {
        var origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var session = new AtomicReference<>("dp");
        var subscriptions = new AtomicInteger();
        origin.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().toString();
                String body = "{}";
                if (path.startsWith("/api/v1/chats?")) {
                    var mapper = new ObjectMapper();
                    var chat = (com.fasterxml.jackson.databind.node.ObjectNode)
                            mapper.readTree(exchange.getRequestBody());
                    chat.put("id", "chat").put("sessionId", "session").put("runtimeSessionId", session.get());
                    body = mapper.createObjectNode().set("chat", chat).toString();
                } else if (PATH.equals(path)) {
                    var headers = exchange.getRequestHeaders();
                    if (!OWNER.equals(headers.getFirst("X-Builder-Internal-User"))
                            || !"synthetic-upstream".equals(headers.getFirst("X-Builder-Internal-Token"))
                            || headers.containsKey("Authorization")) {
                        exchange.sendResponseHeaders(403, -1);
                        return;
                    }
                    subscriptions.incrementAndGet();
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    body = """
                            data: {"sessionId":"dp","seq":1,"type":"user.message","payload":{"text":"private"}}

                            data: {"sessionId":"dp","seq":-1,"type":"event_delta","payload":{"type":"agent.thinking","delta":"private"}}

                            data: {"sessionId":"dp","seq":-1,"type":"event_start","payload":{"type":"agent.message","event_id":"A"}}

                            data: {"sessionId":"dp","seq":-1,"type":"event_delta","payload":{"type":"agent.message","event_id":"A","delta":"可见","extra":"private"}}

                            data: {"sessionId":"dp","seq":3,"type":"session.status_idle","payload":{}}

                            """;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        origin.start();
        URI base = URI.create("http://127.0.0.1:" + origin.getAddress().getPort());
        var proxy = new AgentScopeProxyEngine(base, base, "synthetic-control", "synthetic-upstream");
        var registry = new RuntimeRegistry(
                RuntimeKind.AGENTSCOPE, Set.of(RuntimeKind.AGENTSCOPE), List.of(proxy));
        var access = RuntimeAccess.load("127.0.0.1", Map.of(
                "STUDIO_AGENT_RUNTIME_TOKEN", CONTROL, "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", INTERNAL));
        try (var gateway = new MultiRuntimeHttpServer("127.0.0.1", 0, registry, access)) {
            gateway.start();
            register(registry, "builder", "studio-builder-" + "a".repeat(64));
            session.set("other");
            register(registry, "ordinary", "ordinary");
            var client = HttpClient.newHttpClient();
            URI uri = URI.create("http://127.0.0.1:" + gateway.port() + PATH);
            assertEquals(401, get(client, uri, null, false).statusCode());
            assertEquals(401, get(client, uri, OWNER, true).statusCode());
            assertEquals(404, get(client, uri, OWNER + "2", false).statusCode());
            assertEquals(404, get(client, uri.resolve(PATH.replace("/dp/", "/other/")), OWNER, false).statusCode());
            assertEquals(400, get(client, uri.resolve(PATH.replace("message", "thinking")), OWNER, false).statusCode());
            assertEquals(0, subscriptions.get());
            var response = get(client, uri, OWNER, false);
            assertEquals(200, response.statusCode());
            assertEquals(1, subscriptions.get());
            assertEquals(2L, response.body().lines().filter(line -> line.startsWith("data:")).count());
            assertTrue(response.body().contains("可见"));
            assertFalse(response.body().contains("private"));
            assertFalse(response.body().contains("agent.thinking"));
        } finally {
            origin.stop(0);
        }
    }

    private static void register(RuntimeRegistry registry, String id, String key) throws Exception {
        var spec = new RuntimeAgentSpec(id, "default", "scope", key, "test", "model",
                "prompt", 1, "", List.of(), List.of(), Map.of(), new ObjectMapper().createObjectNode());
        registry.registerAgent("default", "scope", spec, "agentscope");
        registry.createChat("default", "scope", id, "test", "agentscope");
    }

    private static HttpResponse<String> get(HttpClient client, URI uri, String owner, boolean browser)
            throws Exception {
        var req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET();
        if (owner == null) req.header("Authorization", "Bearer " + CONTROL);
        else req.header("X-Builder-Internal-User", owner).header("X-Builder-Internal-Token", INTERNAL);
        if (browser) req.header("Origin", "https://browser.example.invalid");
        return client.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }
}
