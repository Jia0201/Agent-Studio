package io.agentstudio.agent.model;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

class ModelCredentialScopeTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final PinBrokerFixture broker = new PinBrokerFixture();
    private static final String URL = "http://127.0.0.1:18107/v1";
    private static final Set<String> APPROVED = Set.of(URL, URL + "/other");

    private String pin(String alias, String endpoint) throws Exception {
        byte[] json = ("""
                {"baseUrl":"%s","modelName":"controlled","credentialRef":"%s","parameters":{}}
                """).formatted(endpoint, alias).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        return broker.register(json);
    }

    @Test void auxiliaryRuntimesNeverAppendChatPathsToExactPins() throws Exception {
        var resolver = new PinnedModelResolver(APPROVED, broker.environment(k -> null));
        for (var protocol : Set.of("openai-responses", "openai-chat-full", "anthropic")) {
            String id = broker.register(("""
                    {"baseUrl":"%s","modelName":"controlled","protocol":"%s","credentialRef":"platform-version"}
                    """).formatted(URL, protocol).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var failure = assertThrows(IllegalArgumentException.class, () -> resolver.resolve(id));
            assertEquals("MODEL_PROTOCOL_REQUIRES_AGENTSCOPE", failure.getMessage());
        }
    }

    @Test void bothPathsRequireTheApprovedPairWithoutReadingUnrelatedEnvironmentVariables() throws Exception {
        var lookups = new ArrayList<String>();
        var env = Map.of("STUDIO_MODEL_APPROVED_DEMO_ENDPOINT", URL,
                "STUDIO_MODEL_UPSTREAM_DEMO", "synthetic-model-key",
                "STUDIO_ENV", "production");
        java.util.function.Function<String, String> read = key -> {
            lookups.add(key);
            return env.get(key);
        };
        var resolver = new PinnedModelResolver(APPROVED, broker.environment(read));
        var provider = new PinnedModelProvider(APPROVED, broker.environment(read));
        for (String id : java.util.List.of(pin("UNRELATED_VARIABLE", URL), pin("DEMO", URL + "/other"),
                pin("CONTROLLED_MODEL_KEY", URL))) {
            assertThrows(IllegalArgumentException.class, () -> resolver.resolve(id));
            assertThrows(IllegalArgumentException.class, () -> provider.create(id));
        }
        assertFalse(lookups.contains("UNRELATED_VARIABLE"));
        assertFalse(lookups.contains("STUDIO_MODEL_UPSTREAM_DEMO"));
        assertFalse(lookups.contains("CONTROLLED_MODEL_KEY"));
        String permitted = pin("DEMO", URL);
        assertEquals("synthetic-model-key", resolver.resolve(permitted).apiKey());
        assertNotNull(provider.create(permitted));
        assertFalse(lookups.contains("DEMO"));
    }

    @Test void invalidHeadersAreRejectedWithoutEchoingTheValue() throws Exception {
        var env = Map.of("STUDIO_MODEL_APPROVED_DEMO_ENDPOINT", URL,
                "STUDIO_MODEL_UPSTREAM_DEMO", "SYNTHETIC\r\nHeader: injected");
        String pin = pin("DEMO", URL);
        var failure = assertThrows(IllegalArgumentException.class,
                () -> new PinnedModelResolver(APPROVED, broker.environment(env::get)).resolve(pin));
        assertFalse(failure.getMessage().contains("SYNTHETIC"));
        failure = assertThrows(IllegalArgumentException.class,
                () -> new PinnedModelProvider(APPROVED, broker.environment(env::get)).create(pin));
        assertFalse(failure.getMessage().contains("SYNTHETIC"));
    }
}
