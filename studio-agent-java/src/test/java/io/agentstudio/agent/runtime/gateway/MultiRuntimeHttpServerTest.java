package io.agentstudio.agent.runtime.gateway;

import io.agentstudio.agent.model.PinBrokerFixture;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.agent.runtime.adk.GoogleAdkRuntimeEngine;
import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.pi.PiRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

class MultiRuntimeHttpServerTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final PinBrokerFixture broker = new PinBrokerFixture();
    private static final String CONTROL = "control-".repeat(6);
    private static final String INTERNAL = "internal-".repeat(6);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void productionAndRemoteListenersRequireDistinctCredentials() {
        assertThrows(IllegalArgumentException.class, () -> RuntimeAccess.load("0.0.0.0", Map.of()));
        assertThrows(IllegalArgumentException.class, () -> RuntimeAccess.load("127.0.0.1", Map.of("STUDIO_ENV", "production")));
        assertThrows(IllegalArgumentException.class, () -> RuntimeAccess.load("127.0.0.1",
                Map.of("STUDIO_AGENT_RUNTIME_TOKEN", CONTROL, "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", CONTROL)));
        assertThrows(IllegalArgumentException.class, () -> RuntimeAccess.load("127.0.0.1",
                Map.of("STUDIO_AGENT_RUNTIME_TOKEN", CONTROL, "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", INTERNAL,
                        "BUILDER_INTERNAL_TOKEN", INTERNAL)));
        var local = RuntimeAccess.load("127.0.0.1", Map.of());
        assertFalse(local.authorized(new com.sun.net.httpserver.Headers(), false));
    }

    private static HttpResponse<String> get(HttpClient client, URI target, String... headers)
            throws Exception {
        var request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(5)).GET();
        for (int i = 0; i < headers.length; i += 2) request.header(headers[i], headers[i + 1]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void servesCoexistingRuntimesOverHttpAndRoutesPiAndGoogleAdkSimultaneously(@TempDir Path tempDir)
            throws Exception {
        String modelId = pinnedModel();
        PinnedModelResolver resolver =
                new PinnedModelResolver(
                        Set.of("http://127.0.0.1:18107/v1"),
                        broker.environment(java.util.Map.of("STUDIO_MODEL_APPROVED_HTTP_TEST_KEY_ENDPOINT", "http://127.0.0.1:18107/v1",
                                "STUDIO_MODEL_UPSTREAM_HTTP_TEST_KEY", "sk-http-test")::get));

        PiRuntimeEngine pi =
                new PiRuntimeEngine(
                        resolver,
                        (model, messages, tools, cancelled, listener) -> {
                            listener.onTextDelta("Pi reply");
                            return new OpenAiCompatibleClient.CompletionResult(
                                    "Pi reply", "", List.of(), "stop");
                        },
                        new StudioMcpToolClient(),
                        List.of(),
                        tempDir.resolve("pi-sessions"));

        GoogleAdkRuntimeEngine adk =
                new GoogleAdkRuntimeEngine(
                        resolver,
                        (model, messages, tools, stream, cancelled, listener) -> {
                            listener.onTextDelta("ADK reply");
                            return new OpenAiCompatibleClient.CompletionResult(
                                    "ADK reply", "", List.of(), "stop");
                        },
                        new StudioMcpToolClient());

        RuntimeRegistry registry =
                new RuntimeRegistry(
                        RuntimeKind.AGENTSCOPE,
                        Set.of(RuntimeKind.AGENTSCOPE, RuntimeKind.PI, RuntimeKind.GOOGLE_ADK),
                        List.of(new AgentScopeProxyEngine(null, null, "", ""), pi, adk));

        try (MultiRuntimeHttpServer server = new MultiRuntimeHttpServer("127.0.0.1", 0, registry,
                RuntimeAccess.load("127.0.0.1", Map.of("STUDIO_AGENT_RUNTIME_TOKEN", CONTROL,
                        "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", INTERNAL)))) {
            server.start();
            URI base = URI.create("http://127.0.0.1:" + server.port());
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            registry.bindAgentRuntime("private-id", RuntimeKind.PI);
            var publicCatalogue = get(http, base.resolve("/api/v1/runtimes"));
            assertEquals(200, publicCatalogue.statusCode());
            assertFalse(publicCatalogue.body().contains("private-id"));
            assertFalse(publicCatalogue.body().contains("Gateway URL"));
            URI privateResource = base.resolve("/api/v1/agents/private-id?tenant=default&namespace=ns-http");
            assertEquals(401, get(http, privateResource).statusCode());
            assertEquals(401, get(http, privateResource, "Authorization", "Bearer " + INTERNAL).statusCode());
            assertEquals(401, get(http, privateResource, "Authorization", "Bearer " + CONTROL,
                    "Authorization", "Bearer " + CONTROL).statusCode());
            assertEquals(401, get(http, privateResource, "Authorization", "Bearer " + CONTROL,
                    "Origin", "https://browser.example.invalid").statusCode());
            assertEquals(403, get(http, base.resolve("/api/v1/agents/private-id"),
                    "Authorization", "Bearer " + CONTROL).statusCode());
            var hook = base.resolve("/internal/isolated/api/v1/hooks/context-compaction");
            assertEquals(401, get(http, hook).statusCode());
            assertEquals(403, get(http, base.resolve("/api/v1/hooks/context-compaction"),
                    "Authorization", "Bearer " + CONTROL).statusCode());
            var unsupported = get(http, hook, "Authorization", "Bearer " + CONTROL,
                    "X-Studio-Owner", "tenant/space/alice");
            assertEquals(503, unsupported.statusCode());
            assertTrue(unsupported.body().contains("HOOK_RUNTIME_UNAVAILABLE"));

            // 1. Discover all 3 coexisting runtimes
            JsonNode runtimes = request(http, "GET", base.resolve("/api/v1/runtimes"), null);
            assertEquals("agentscope", runtimes.path("activeRuntime").asText());
            assertEquals(3, runtimes.path("runtimes").size());

            // 2. Register an agent
            JsonNode agentBody =
                    JSON.valueToTree(
                            Map.of(
                                    "id",
                                    "agent-http-1",
                                    "tenant",
                                    "default",
                                    "namespace",
                                    "ns-http",
                                    "agentKey",
                                    "key-http-1",
                                    "displayName",
                                    "Multi Runtime Demo",
                                    "definition",
                                    Map.of(
                                            "name",
                                            "Multi Runtime Demo",
                                            "model",
                                            modelId,
                                            "system",
                                            "Be concise.",
                                            "maxIters",
                                            4,
                                            "skills",
                                            List.of(),
                                            "tools",
                                            List.of(),
                                            "mcpServers",
                                            List.of())));
            request(
                    http,
                    "POST",
                    base.resolve("/api/v1/agents?tenant=default&namespace=ns-http"),
                    agentBody);

            // 3. Switch active runtime to Pi -> create Pi chat -> run turn
            JsonNode switchedPi =
                    request(
                            http,
                            "PUT",
                            base.resolve("/api/v1/runtimes/active"),
                            JSON.valueToTree(Map.of("runtimeId", "pi")));
            assertEquals("pi", switchedPi.path("activeRuntime").asText());

            JsonNode piChat =
                    request(
                                    http,
                                    "POST",
                                    base.resolve("/api/v1/chats?tenant=default&namespace=ns-http"),
                                    JSON.valueToTree(
                                            Map.of("agentId", "agent-http-1", "title", "Pi Chat")))
                            .path("chat");
            assertEquals("pi", piChat.path("runtime").asText());

            // 4. Switch active runtime to Google ADK -> create ADK chat -> run turn
            JsonNode switchedAdk =
                    request(
                            http,
                            "PUT",
                            base.resolve("/api/v1/runtimes/active"),
                            JSON.valueToTree(Map.of("runtimeId", "google-adk")));
            assertEquals("google-adk", switchedAdk.path("activeRuntime").asText());

            JsonNode adkChat =
                    request(
                                    http,
                                    "POST",
                                    base.resolve("/api/v1/chats?tenant=default&namespace=ns-http"),
                                    JSON.valueToTree(
                                            Map.of("agentId", "agent-http-1", "title", "ADK Chat")))
                            .path("chat");
            assertEquals("google-adk", adkChat.path("runtime").asText());

            // 5. Submit turns to BOTH sessions concurrently — each executes on its pinned engine!
            JsonNode piTurn =
                    request(
                            http,
                            "POST",
                            base.resolve("/api/v1/chats/" + piChat.path("id").asText() + "/turns?tenant=default&namespace=ns-http"),
                            JSON.valueToTree(Map.of("message", "Hello Pi")));
            assertEquals("pi", piTurn.path("runtime").asText());

            JsonNode adkTurn =
                    request(
                            http,
                            "POST",
                            base.resolve("/api/v1/chats/" + adkChat.path("id").asText() + "/turns?tenant=default&namespace=ns-http"),
                            JSON.valueToTree(Map.of("message", "Hello ADK")));
            assertEquals("google-adk", adkTurn.path("runtime").asText());

            JsonNode piEvents = waitForEvents(http, base, piChat.path("sessionId").asText());
            JsonNode adkEvents = waitForEvents(http, base, adkChat.path("sessionId").asText());
            assertTrue(piEvents.toString().contains("Pi reply"));
            assertTrue(adkEvents.toString().contains("ADK reply"));
            String session = piChat.path("sessionId").asText();
            assertEquals(404, get(http, base.resolve("/api/v1/sessions/" + session + "/events?tenant=other&namespace=ns-http"),
                    "Authorization", "Bearer " + CONTROL).statusCode());
            URI events = base.resolve("/api/sessions/" + piChat.path("runtimeSessionId").asText() + "/events");
            assertEquals(401, get(http, events, "Authorization", "Bearer " + CONTROL).statusCode());
            assertEquals(404, get(http, events, "X-Builder-Internal-Token", INTERNAL,
                    "X-Builder-Internal-User", "namespace:default:unrelated").statusCode());
            assertEquals(200, get(http, events, "X-Builder-Internal-Token", INTERNAL,
                    "X-Builder-Internal-User", "namespace:default:ns-http").statusCode());
        }
    }

    private static JsonNode waitForEvents(HttpClient http, URI base, String sessionId)
            throws Exception {
        long deadline = System.currentTimeMillis() + 6000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode res =
                    request(
                            http,
                            "GET",
                            base.resolve("/api/v1/sessions/" + sessionId + "/events?after=0&tenant=default&namespace=ns-http"),
                            null);
            for (JsonNode ev : res.path("events")) {
                if ("session.run_finished".equals(ev.path("type").asText())) {
                    return res;
                }
            }
            Thread.sleep(30);
        }
        fail("Timed out waiting for HTTP runtime events for session " + sessionId);
        return JSON.createObjectNode();
    }

    private static JsonNode request(HttpClient http, String method, URI uri, JsonNode body)
            throws Exception {
        HttpRequest.Builder req =
                HttpRequest.newBuilder(uri)
                        .header("Authorization", "Bearer " + CONTROL)
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofByteArray(
                                                JSON.writeValueAsBytes(body)));
        HttpResponse<byte[]> res = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertTrue(
                res.statusCode() >= 200 && res.statusCode() < 300,
                method + " " + uri + " failed with HTTP " + res.statusCode());
        return JSON.readTree(res.body());
    }

    private String pinnedModel() throws Exception {
        byte[] bytes =
                JSON.writeValueAsBytes(
                        Map.of(
                                "modelName",
                                "http-test-model",
                                "baseUrl",
                                "http://127.0.0.1:18107/v1",
                                "credentialRef",
                                "HTTP_TEST_KEY",
                                "requestTimeoutMs",
                                30000,
                                "parameters",
                                Map.of("temperature", 0.0)));
        return broker.register(bytes);
    }
}
