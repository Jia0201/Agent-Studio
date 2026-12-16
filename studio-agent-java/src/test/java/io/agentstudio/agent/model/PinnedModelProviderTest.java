package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.security.MessageDigest;
import java.util.*;

class PinnedModelProviderTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final PinBrokerFixture broker = new PinBrokerFixture();

    @Test
    void platformResolverRequiresASeparatePinOutsideLoopback() {
        String origin = "http://platform:18100";
        assertEquals(origin, PinnedModelProvider.resolverOrigin(origin, origin).toString());
        assertThrows(
                IllegalArgumentException.class,
                () -> PinnedModelProvider.resolverOrigin(origin, null));
        for (String invalid :
                List.of(
                        "http://platform:18101",
                        "http://user@localhost",
                        "http://localhost:18100/path",
                        "http://localhost:18100?q",
                        "http://localhost:18100#fragment"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> PinnedModelProvider.resolverOrigin(invalid, origin));
    }

    @Test
    void loadsOnlyFingerprintedModelAndPreservesZeroParameters() throws Exception {
        byte[] json =
                """
{"baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled","credentialRef":"CONTROLLED_MODEL_KEY","parameters":{"temperature":0,"top_p":0,"max_tokens":0}}
"""
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        broker.register(json);
        var provider =
                new PinnedModelProvider(
                        Set.of("http://127.0.0.1:18107/v1"),
                        broker.environment(Map.of("CONTROLLED_MODEL_KEY", "controlled-test-only")::get));
        assertNotNull(provider.create("studio:" + hash));
        assertFalse(provider.supports("studio:../secret"));
        broker.corrupt(hash);
        assertThrows(IllegalArgumentException.class, () -> provider.create("studio:" + hash));
    }

    @Test
    void platformPinNeedsAuthenticatedBrokerAndNeverUsesAnEnvironmentCredentialFallback()
            throws Exception {
        byte[] json =
                """
{"baseUrl":"http://127.0.0.1:18107/v1","modelName":"controlled","credentialRef":"platform-version","parameters":{"temperature":0},"source":{"deploymentId":"fixture"}}
"""
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        String token = "controlled-internal-resource-token-12345";
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext(
                "/internal/agent-models/",
                exchange -> {
                    calls.incrementAndGet();
                    boolean valid =
                            ("Bearer " + token)
                                    .equals(exchange.getRequestHeaders().getFirst("Authorization"));
                    byte[] body =
                            (valid
                                            ? "{\"apiKey\":\"controlled-key\",\"fingerprint\":\""
                                                    + hash
                                                    + "\"}"
                                            : "{}")
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if (valid && exchange.getRequestURI().getPath().endsWith("/pin")) body = json;
                    exchange.sendResponseHeaders(valid ? 200 : 401, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            var values =
                    Map.of(
                            "STUDIO_PLATFORM_RESOURCE_URL",
                            "http://127.0.0.1:" + server.getAddress().getPort(),
                            "STUDIO_PLATFORM_RESOURCE_TOKEN",
                            token);
            var provider =
                    new PinnedModelProvider(
                            Set.of("http://127.0.0.1:18107/v1"), values::get);
            assertNotNull(provider.create("studio:" + hash));
            assertEquals(2, calls.get());
            var denied =
                    new PinnedModelProvider(
                                Set.of("http://127.0.0.1:18107/v1"),
                            name ->
                                    name.equals("STUDIO_PLATFORM_RESOURCE_URL")
                                            ? values.get(name)
                                            : "wrong-internal-resource-token-123456");
            assertThrows(IllegalArgumentException.class, () -> denied.create("studio:" + hash));
            assertEquals(3, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
