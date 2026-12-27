package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.agent.model.PinBrokerFixture;
import io.agentstudio.agent.runtime.spi.*;
import io.agentstudio.agent.runtime.support.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Real execution gateway, controlled model and platform callbacks, no external credentials. */
class CustomToolGatewayTest {
    @RegisterExtension final PinBrokerFixture broker = new PinBrokerFixture();
    private final String version = id(), token = id(), tenant = id(), space = id(), user = id();
    private final String owner = tenant + "/" + space + "/" + user;
    private static String id() { return UUID.randomUUID().toString(); }

    private ObjectNode binding() {
        var tool = JSON.createObjectNode().put("name", "order_lookup").put("description", "Find order")
                .put("memberKey", "sales").put("resourceVersionId", version);
        var args = tool.putObject("parametersSchema").put("type", "object");
        args.putObject("properties").putObject("order").put("type", "integer");
        args.putArray("required").add("order");
        return tool;
    }

    private RuntimeAgentSpec spec(String model, ObjectNode... tools) {
        var def = JSON.createObjectNode().put("system", "Help").put("model", model).put("maxIters", 5);
        def.putArray("customTools").addAll(List.of(tools));
        return RuntimeHttpSupport.pinnedSpec(tenant, space, "agent", "key", "Assistant", def, new HashMap<>());
    }

    private static void send(HttpExchange exchange, JsonNode response) throws IOException {
        var bytes = JSON.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private SessionNode node(String base) {
        return new SessionNode(Map.of("STUDIO_PLATFORM_RESOURCE_URL", base,
                "STUDIO_PLATFORM_RESOURCE_TOKEN", token), "127.0.0.1");
    }

    @Test void refusesMalformedOrUnscopedBindingsBeforeCallingAModel() throws Exception {
        var permissions = new SessionPermissions(null, null, Set.of(), node("http://127.0.0.1:1"));
        for (var invalid : List.of(spec("model", binding(), binding()),
                spec("model", binding().put("url", "http://example.invalid")),
                spec("model", binding().put("name", "studio_python")),
                spec("model", binding().put("resourceVersionId", "latest")),
                spec("model", binding(), binding().put("resourceVersionId", id()).put("name", "other")
                        .put("memberKey", "support"))))
            assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> permissions.catalog(invalid));
        var disabled = new SessionPermissions(null, null, Set.of(), new SessionNode(Map.of(), "127.0.0.1"));
        assertThrows(IsolatedRuntimeEngine.Unavailable.class, () -> disabled.catalog(spec("model", binding())));
    }

    @ParameterizedTest @ValueSource(strings = {"agentscope", "pi", "google-adk"})
    void approvedCallUsesTheFrozenVersionAndReturnsToTheModel(String runtime) throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var callbacks = new CopyOnWriteArrayList<JsonNode>();
        var stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(JSON.readTree(exchange.getRequestBody()));
                var response = JSON.createObjectNode();
                var choice = response.putArray("choices").addObject();
                var message = choice.putObject("message").put("role", "assistant");
                if (requests.size() == 1) {
                    choice.put("finish_reason", "tool_calls");
                    message.putArray("tool_calls").addObject().put("id", "call_1").put("type", "function")
                            .putObject("function").put("name", "order_lookup").put("arguments", "{\"order\":42}");
                } else {
                    choice.put("finish_reason", "stop");
                    message.put("content", "completed");
                }
                send(exchange, response);
            }
        });
        stub.createContext("/internal/agent-tools/execute", exchange -> {
            try (exchange) {
                if (!("Bearer " + token).equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                callbacks.add(JSON.readTree(exchange.getRequestBody()));
                send(exchange, JSON.createObjectNode().put("output", "{\"status\":\"in_transit\"}"));
            }
        });
        stub.start();
        try {
            String base = "http://127.0.0.1:" + stub.getAddress().getPort(), endpoint = base + "/v1";
            var pin = JSON.createObjectNode().put("modelName", "controlled")
                    .put("baseUrl", endpoint).put("credentialRef", "FIXTURE");
            var spec = spec(broker.register(JSON.writeValueAsBytes(pin)), binding());
            var env = Map.of("STUDIO_MODEL_APPROVED_FIXTURE_ENDPOINT", endpoint,
                    "STUDIO_MODEL_UPSTREAM_FIXTURE", id());
            var kind = RuntimeKind.parse(runtime);
            var node = node(base);
            var pins = new PinnedModelResolver(Set.of(endpoint), broker.environment(env::get));
            var grants = new SessionPermissions(pins, new StudioMcpToolClient(base), Set.of(endpoint), node);
            var events = new InMemoryEventStore();
            try (var engine = new IsolatedRuntimeEngine(kind, node, grants)) {
                var chat = engine.open(tenant, space, spec, "test", runtime, owner);
                var result = new CompletableFuture<RuntimeEvent>();
                try (var handle = events.subscribe(chat.sessionId(), 0, event -> {
                    if (Set.of("session.run_failed", "session.run_finished").contains(event.type())) result.complete(event);
                })) {
                    var turn = engine.submitTurn(chat, spec, "lookup", events);
                    assertEquals("session.run_finished", result.get(25, TimeUnit.SECONDS).type());
                    assertEquals(1, callbacks.size());
                    var call = callbacks.get(0);
                    assertEquals(tenant, call.path("tenantId").asText());
                    assertEquals(user, call.path("userId").asText());
                    assertEquals(space, call.path("workspaceId").asText());
                    assertEquals("sales", call.path("memberKey").asText());
                    assertEquals(version, call.path("resourceVersionId").asText());
                    assertEquals("order_lookup", call.path("name").asText());
                    assertEquals(42, call.at("/input/order").asInt());
                    assertEquals(chat.sessionId(), call.path("officialRuntimeSessionId").asText());
                    assertEquals(turn.get("runId"), call.get("runId"));
                    assertDoesNotThrow(() -> UUID.fromString(call.path("operationId").asText()));
                }
            }
            assertEquals(2, requests.size());
            assertTrue(requests.get(0).path("tools").toString().contains("order_lookup"));
            assertFalse(requests.toString().contains(version));
            assertTrue(requests.get(1).path("messages").toString().contains("in_transit"));
        } finally {
            stub.stop(0);
        }
    }
}
