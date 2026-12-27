package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Loopback HTTP and synthetic configuration only. No database, external model or worker. */
class GatewayPolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String HOST = "127.0.0.1";
    private static final String PATH = "/internal/isolated/api/v1/gateway-policy";
    private static final String OWNER = "tenant/space/operator";
    private final String control = UUID.randomUUID().toString();
    private final String data = UUID.randomUUID().toString();
    private final String marker = UUID.randomUUID().toString();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    private ObjectNode fixture(String mode) throws Exception {
        Path file = Path.of("studio-contracts/fixtures/agent-gateway-policy.json");
        if (!Files.exists(file)) file = Path.of("..").resolve(file);
        for (var item : JSON.readTree(file.toFile()).get("valid")) {
            if (mode.equals(item.get("sessionIsolation").asText())) return (ObjectNode) item;
        }
        throw new AssertionError("Missing policy example for " + mode);
    }

    private HttpRequest.Builder authorized(URI uri) {
        return HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + control)
                .header("X-Studio-Owner", OWNER);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        var reply = http.send(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        for (var secret : List.of(control, data, OWNER, marker)) assertFalse(reply.body().contains(secret));
        assertEquals("no-store", reply.headers().firstValue("Cache-Control").orElseThrow());
        if (reply.statusCode() != 200) assertFalse(reply.body().contains("modelEndpointOrigins"));
        return reply;
    }

    @ParameterizedTest
    @ValueSource(strings = {"required", "off"})
    void onlyScopedControlGetsTheEffectiveStartupPolicy(String mode) throws Exception {
        // A shared preview may be using the packaged WebSocket port.
        String socketPort;
        try (var reserved = new java.net.ServerSocket()) {
            reserved.bind(new InetSocketAddress(HOST, 0));
            socketPort = Integer.toString(reserved.getLocalPort());
        }
        var env = Map.of("STUDIO_ENV", "test", "STUDIO_SESSION_SANDBOX_MODE", mode,
                "STUDIO_AGENT_EVENT_WS_PORT", socketPort,
                "STUDIO_AGENT_RUNTIME_TOKEN", control, "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", data,
                "STUDIO_SESSION_SANDBOX_URL", "http://127.0.0.1:1",
                "STUDIO_SESSION_SANDBOX_TOKEN", UUID.randomUUID().toString(),
                "STUDIO_MODEL_ALLOWED_ENDPOINTS", "https://ignored.invalid");
        boolean off = mode.equals("off");
        String runtime = off ? "agentscope" : "pi";
        String endpoints = off ? "" : "https://API.example.com/" + marker
                + ",http://127.0.0.1:18107/v1,http://127.0.0.1:18107/v1";
        var config = RuntimeConfig.load(new String[]{"--port=0", "--runtime=" + runtime,
                "--enabled-runtimes=" + runtime, "--allowed-endpoints=" + endpoints}, env);

        try (var server = AgentRuntimeMain.createServer(config, env)) {
            server.start();
            var uri = URI.create("http://" + HOST + ":" + server.port() + PATH);
            assertEquals(403, send(authorized(uri.resolve("/api/v1/gateway-policy"))).statusCode());
            assertEquals(401, send(HttpRequest.newBuilder(uri)).statusCode());
            assertEquals(403, send(HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + control)).statusCode());
            assertEquals(403, send(authorized(uri).header("X-Studio-Owner", OWNER)).statusCode());
            assertEquals(401, send(authorized(uri).setHeader("Authorization", "Bearer " + data)).statusCode());
            assertEquals(401, send(authorized(uri).header("X-Builder-Internal-Token", data)).statusCode());
            assertEquals(401, send(authorized(uri).header("Origin", "https://browser.invalid")).statusCode());
            assertEquals(401, send(authorized(uri).header("Sec-Fetch-Mode", "cors")).statusCode());
            assertEquals(400, send(authorized(URI.create(uri + "?q=" + marker))).statusCode());
            assertEquals(400, send(authorized(uri).method("GET", HttpRequest.BodyPublishers.ofString(marker))).statusCode());
            assertEquals(405, send(authorized(uri).PUT(HttpRequest.BodyPublishers.ofString(marker))).statusCode());
            var reply = send(authorized(uri));
            assertEquals(200, reply.statusCode());
            var expected = fixture(mode).put("port", server.port());
            expected.putArray("enabledRuntimes").add(runtime);
            assertTrue(expected.equals(JSON.readTree(reply.body())), "Unexpected gateway policy");
        }
    }

    @Test
    void executionSnapshotOmitsUnsafeUrlsAndBoundsDistinctOrigins() throws Exception {
        var node = new SessionNode(Map.of("STUDIO_SESSION_SANDBOX_MODE", "execution"), HOST);
        var permissions = new SessionPermissions(new PinnedModelResolver(Set.of(), ignored -> null),
                new StudioMcpToolClient("http://127.0.0.1:1"), Set.of(), node);
        var engine = new IsolatedRuntimeEngine(RuntimeKind.AGENTSCOPE, node, permissions);
        try (var registry = new RuntimeRegistry(engine.kind(), Set.of(engine.kind()), List.of(engine))) {
            registry.bindAgentRuntime(marker, engine.kind());
            var endpoints = new HashSet<>(List.of("https://API.example.com/" + marker, "https://api.example.com/v2",
                    "http://127.0.0.1:18107/v1", "https://" + marker + "@hidden.invalid",
                    "http://hidden.invalid/?" + marker, "https://hidden.invalid/#" + marker,
                    "http://[fe80::1%25zone]/", "http://hidden.invalid:0", "https://hidden.invalid:65536",
                    "file:///hidden", "malformed url"));
            var policy = new GatewayPolicy(endpoints);
            var expected = fixture("execution").put("modelEndpointAllowlistCount", endpoints.size());
            expected.putArray("enabledRuntimes").add(engine.kind().id());
            var result = policy.snapshot(new InetSocketAddress(HOST, 18108), 64, registry);
            assertTrue(expected.equals(result), "Unexpected execution policy or private data");

            endpoints.clear();
            for (int i = 1100; i >= 1000; --i) endpoints.add("https://host" + i + ".invalid/path");
            endpoints.add("http://[::1]:8080/v1");
            var many = new GatewayPolicy(endpoints).snapshot(new InetSocketAddress(18108), 64, registry);
            assertEquals("any", many.get("bindScope").textValue());
            assertEquals(102, many.get("modelEndpointAllowlistCount").intValue());
            assertEquals(100, many.get("modelEndpointOrigins").size());
            assertEquals("http://[::1]:8080", many.at("/modelEndpointOrigins/0").textValue());
            assertEquals("https://host1098.invalid", many.at("/modelEndpointOrigins/99").textValue());
        }
    }
}
