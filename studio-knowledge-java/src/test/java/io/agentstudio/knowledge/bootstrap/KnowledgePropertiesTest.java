package io.agentstudio.knowledge.bootstrap;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class KnowledgePropertiesTest {
    private static final String TOKEN = "STUDIO_KNOWLEDGE_SERVICE_TOKEN";
    private static final String PLATFORM = "STUDIO_PLATFORM_RESOURCE_URL";
    private final String token = UUID.randomUUID().toString();

    /** Load the actual application and imported deployment defaults without machine secrets. */
    private static KnowledgeProperties read(Map<String, String> overrides) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        Map<String, Object> values = new HashMap<>(overrides);
        values.put("spring.config.location", "classpath:/application.yaml");
        sources.addFirst(new MapPropertySource("testOverrides", values));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return new KnowledgeProperties(environment);
    }

    @Test
    void loadsPrivateDefaultsAndTheSharedListenerPort() {
        assertEquals(WebApplicationType.NONE, KnowledgeApplication.application().getWebApplicationType());
        var properties = read(Map.of(TOKEN, token));
        assertEquals(18119, properties.port());
        assertEquals("127.0.0.1", properties.bind());
        var values = properties.configuration();
        assertEquals("http://127.0.0.1:18100", values.get(PLATFORM));
        assertEquals("2", values.get("STUDIO_KNOWLEDGE_WORKERS"));
        assertEquals("32", values.get("STUDIO_KNOWLEDGE_QUEUE"));
        assertEquals("125000", values.get("STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS"));
        assertEquals("studio-knowledge", values.get("STUDIO_KNOWLEDGE_ES_INDEX_PREFIX"));
        assertEquals("3000", values.get("STUDIO_KNOWLEDGE_ES_CONNECT_TIMEOUT_MS"));
        assertEquals("15000", values.get("STUDIO_KNOWLEDGE_ES_TIMEOUT_MS"));
        assertEquals("2097152", values.get("STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES"));
    }

    @Test
    void preservesSecretBytesAndExcludesOtherServices() {
        String secret = "  ${unresolved-placeholder} " + UUID.randomUUID() + "  ";
        var properties = read(Map.of(
                TOKEN, token,
                "STUDIO_ENV", "test",
                PLATFORM, "https://platform.invalid:9443/",
                "STUDIO_KNOWLEDGE_PORT", "18123",
                "STUDIO_KNOWLEDGE_ES_PASSWORD", secret,
                "STUDIO_PLATFORM_TOKEN", "unrelated",
                "STUDIO_KNOWLEDGE_PROXY_TIMEOUT_MS", "1234"));
        var values = properties.configuration();
        assertEquals(18123, properties.port());
        assertEquals("https://platform.invalid:9443", values.get(PLATFORM));
        assertTrue(secret.equals(values.get("STUDIO_KNOWLEDGE_ES_PASSWORD")));
        assertTrue(token.equals(properties.token()));
        assertFalse(values.containsKey("STUDIO_PLATFORM_TOKEN"));
        assertFalse(values.containsKey("STUDIO_KNOWLEDGE_PROXY_TIMEOUT_MS"));
        assertFalse(properties.toString().contains(secret));
        assertFalse(properties.toString().contains(token));
        assertThrows(UnsupportedOperationException.class, () -> values.put(TOKEN, "overwrite"));
    }

    @Test
    void rejectsUnboundedQueueAndTimeoutSettings() {
        for (String key : List.of(
                "STUDIO_KNOWLEDGE_PORT", "STUDIO_KNOWLEDGE_WORKERS", "STUDIO_KNOWLEDGE_QUEUE",
                "STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS")) {
            for (String invalid : List.of("0", "999999999"))
                assertThrows(IllegalArgumentException.class, () -> read(Map.of(TOKEN, token, key, invalid)));
        }
    }

    @Test
    void rejectsInvalidCredentialsAndOriginsWithoutEchoingThem() {
        assertThrows(IllegalArgumentException.class, () -> read(Map.of()));
        for (String value : List.of("a".repeat(31), "b".repeat(129), token + "!", " " + token)) {
            var error = assertThrows(IllegalArgumentException.class, () -> read(Map.of(TOKEN, value)));
            assertFalse(error.getMessage().contains(value));
        }
        for (String origin : List.of(
                "http://platform.invalid", "http://localhost:18100", "http://127.0.0.2:18100",
                "https://user@platform.invalid", "https://platform.invalid/scope",
                "https://platform.invalid?key=private", "https://platform.invalid#fragment",
                "https://platform.invalid:70000", "invalid platform URI")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> read(Map.of(TOKEN, token, PLATFORM, origin)));
            assertFalse(error.getMessage().contains(origin));
            assertNull(error.getCause());
        }
    }
}
