package io.agentstudio.agent.runtime.support;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ModelPinRouteTest {
    private static final String ENDPOINT = "https://model.invalid/v1";
    private static final String RAW = """
            { "baseUrl": "https://model.invalid/v1", "modelName": "测试", "credentialRef": "platform-version",
              "source":{"tenantId":"t","workspaceId":"w","userId":"u","deploymentId":"d","deploymentRevision":1,
              "providerId":"p","providerRevision":1,"credentialId":"c","credentialRevision":1} }
            """;

    private static String digest(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static ModelPinClient broker(ModelPinClient.Sender sender) {
        var env = Map.of("STUDIO_PLATFORM_RESOURCE_URL", "http://127.0.0.1",
                "STUDIO_PLATFORM_RESOURCE_TOKEN", UUID.randomUUID().toString());
        return new ModelPinClient(env::get, sender);
    }

    @Test void knowledgeRequestsOnlyOneOptionalRetryOnTheOriginalModelRoute() throws Exception {
        String fingerprint = digest(RAW);
        var sizes = new ArrayList<Long>();
        var client = broker((request, maximum) -> {
            assertEquals("/internal/agent-models/" + fingerprint + "/knowledge", request.uri().getPath());
            assertEquals("POST", request.method());
            sizes.add(request.bodyPublisher().orElseThrow().contentLength());
            return switch (sizes.size()) {
                case 1 -> "{\"context\":\"first\"}".getBytes(StandardCharsets.UTF_8);
                case 2 -> "{\"context\":\"empty\",\"retrySuggested\":true}".getBytes(StandardCharsets.UTF_8);
                case 3 -> "{\"context\":\"second\",\"retrySuggested\":true}".getBytes(StandardCharsets.UTF_8);
                default -> throw new AssertionError("Repeated retrieval");
            };
        });
        assertEquals("first", client.knowledge(fingerprint, "a".repeat(64), "b".repeat(64)));
        assertEquals(1, sizes.size());
        assertEquals("second", client.knowledge(fingerprint, "c".repeat(64), "d".repeat(64)));
        assertEquals(3, sizes.size());
        assertEquals(sizes.get(0), sizes.get(1));
        assertTrue(sizes.get(2) > sizes.get(1));
    }

    @Test void registeredCallsFetchOnlyTheCurrentCredentialAndLegacyCallsStillFetchBoth() throws Exception {
        String hash = digest(RAW);
        String route = "/internal/agent-models/" + hash;
        var paths = new ArrayList<String>();
        var resolver = new PinnedModelResolver(Set.of(ENDPOINT), broker((request, maximum) -> {
            assertEquals("GET", request.method());
            assertTrue(request.headers().firstValue("Authorization").isPresent());
            String path = request.uri().getPath();
            paths.add(path);
            if (path.endsWith("/pin")) return RAW.getBytes(StandardCharsets.UTF_8);
            return JsonNodeFactory.instance.objectNode().put("fingerprint", hash)
                    .put("apiKey", UUID.randomUUID().toString()).toString().getBytes(StandardCharsets.UTF_8);
        }));
        var registered = JsonNodeFactory.instance.objectNode().put(hash, RAW);
        for (var kind : RuntimeKind.values()) {
            paths.clear();
            var config = resolver.resolveForSession("studio:" + hash, kind, registered);
            assertEquals("测试", config.modelName());
            assertEquals(List.of(route + "/credential"), paths);
        }
        paths.clear();
        resolver.resolveForSession("studio:" + hash, RuntimeKind.AGENTSCOPE);
        assertEquals(List.of(route + "/pin", route), paths);
    }

    @Test void rejectsUnmatchedAndUnsupportedPinsBeforeCallingTheBrokerAndNeverFallsBack() throws Exception {
        var paths = new ArrayList<String>();
        var resolver = new PinnedModelResolver(Set.of(ENDPOINT), broker((request, maximum) -> {
            paths.add(request.uri().getPath());
            throw new java.io.IOException();
        }));
        String hash = digest(RAW);
        var pins = JsonNodeFactory.instance.objectNode();
        assertThrows(IllegalArgumentException.class, () -> resolver.resolveForSession("studio:" + hash, RuntimeKind.PI, pins));
        pins.put(hash, RAW.strip());
        assertThrows(IllegalArgumentException.class, () -> resolver.resolveForSession("studio:" + hash, RuntimeKind.PI, pins));
        for (var raw : List.of(RAW.replace(ENDPOINT, "http://127.0.0.1/v1"),
                RAW.replace("{ \"baseUrl\"", "{ \"protocol\":\"anthropic\", \"baseUrl\""))) {
            var other = digest(raw);
            pins.put(other, raw);
            assertThrows(IllegalArgumentException.class, () -> resolver.resolveForSession("studio:" + other, RuntimeKind.PI, pins));
        }
        assertTrue(paths.isEmpty());
        pins.put(hash, RAW);
        assertThrows(IllegalArgumentException.class, () -> resolver.resolveForSession("studio:" + hash, RuntimeKind.PI, pins));
        assertEquals(List.of("/internal/agent-models/" + hash + "/credential"), paths);
    }
}
