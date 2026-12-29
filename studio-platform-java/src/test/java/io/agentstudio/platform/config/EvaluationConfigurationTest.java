package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.evaluation.EvaluationApi;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** No application context, HTTP listener, service call or ambient deployment settings. */
class EvaluationConfigurationTest {
    @Test
    void nonBootConfigurationUsesPackagedDefaultsAndNeverImportsCredentials() {
        var platform = new PlatformConfiguration(Map.of());
        var settings = platform.evaluation();
        assertSame(settings, platform.evaluation());
        assertFalse(settings.proxyEnabled());
        assertNull(platform.value("STUDIO_EVAL_SERVICE_TOKEN"));
        assertEquals("http://127.0.0.1:18117", settings.url());
        assertEquals(3000, settings.connectTimeoutMs());
        assertEquals(115000, settings.proxyTimeoutMs());
        assertEquals(80000, settings.modelTimeoutMs());
        assertEquals(90000, settings.roleTimeoutMs());
        assertEquals(120000, settings.targetTimeoutMs());
        assertTrue(settings.seedPrompt().contains("expand"));
        assertTrue(settings.judgePrompt().contains("needs_review"));
        assertFalse(settings.toString().contains(settings.seedPrompt()));
    }

    @Test
    void enabledProxyRequiresItsOwnTokenEvenWhenUrlIsOmitted() {
        var enabled = Map.of("STUDIO_EVAL_PROXY_ENABLED", "true", "STUDIO_EVAL_PORT", "18321");
        var platform = new PlatformConfiguration(enabled);
        assertEquals("http://127.0.0.1:18321", platform.evaluation().url());
        var failure = assertThrows(IllegalArgumentException.class, () -> new EvaluationApi(platform));
        assertEquals("Missing STUDIO_EVAL_SERVICE_TOKEN", failure.getMessage());
        assertNotNull(new EvaluationApi(new PlatformConfiguration(Map.of(
                "STUDIO_EVAL_PROXY_ENABLED", "true", "STUDIO_EVAL_PORT", "18321",
                "STUDIO_EVAL_URL", "http://127.0.0.1:18321",
                "STUDIO_EVAL_SERVICE_TOKEN", UUID.randomUUID().toString()))));
    }

    @Test
    void permitsAnExplicitTlsOriginButRejectsNonRootAndMetadataDestinations() {
        for (String remote : List.of("https://evaluation.example.org", "https://10.8.0.7:8443"))
            assertEquals(remote, EvaluationConfiguration.from(Map.of("STUDIO_EVAL_URL", remote)).url());
        for (String forbidden : List.of("http://127.0.0.1:18118", "http://localhost:18117",
                "http://evaluation.example.org", "https://name@example.org", "https://example.org/api",
                "https://example.org?next=x", "https://example.org#anchor", "https://example.org:65536",
                "https://metadata.google.internal", "https://169.254.169.254", "https://100.100.100.200",
                "https://[fe80::1]", "https://[fd00:ec2::254]", "https://[::ffff:169.254.169.254]")) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> EvaluationConfiguration.from(Map.of("STUDIO_EVAL_URL", forbidden)), forbidden);
            assertFalse(failure.getMessage().contains(forbidden));
        }
    }

    @Test
    void requestLimitMatchesEvaluationServiceBounds() {
        String key = "STUDIO_EVAL_MAX_REQUEST_BYTES";
        for (int bytes : List.of(4096, 16 << 20)) {
            assertEquals(bytes, EvaluationConfiguration.from(Map.of(key, Integer.toString(bytes))).maxRequestBytes());
        }
        for (int bytes : List.of(1, 4095, (16 << 20) + 1)) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> EvaluationConfiguration.from(Map.of(key, Integer.toString(bytes))));
            assertNull(failure.getCause());
            assertFalse(failure.getMessage().contains(Integer.toString(bytes)));
        }
    }

    @Test
    void validatesLimitsWithoutDisclosingConfiguredValues() {
        for (var invalid : List.of(
                Map.of("STUDIO_EVAL_PROXY_ENABLED", "yes"), Map.of("STUDIO_EVAL_PORT", "65536"),
                Map.of("STUDIO_EVAL_CONNECT_TIMEOUT_MS", "0"), Map.of("STUDIO_EVAL_PROXY_TIMEOUT_MS", "bad-value"),
                Map.of("STUDIO_EVAL_TARGET_TIMEOUT_MS", "0"),
                Map.of("STUDIO_EVAL_ROLE_TIMEOUT_MS", "1000"), Map.of("STUDIO_EVAL_MODEL_TIMEOUT_MS", "999"),
                Map.of("STUDIO_EVAL_REPORT_BATCH_SIZE", "0"), Map.of("STUDIO_EVAL_MAX_RESPONSE_BYTES", "33554433"),
                Map.of("STUDIO_EVAL_JUDGE_PROMPT", "  "), Map.of("STUDIO_EVAL_SEED_PROMPT", "${STUDIO_EVAL_SERVICE_TOKEN}"))) {
            var failure = assertThrows(IllegalArgumentException.class, () -> EvaluationConfiguration.from(invalid));
            assertFalse(failure.getMessage().contains("bad-value"));
            assertFalse(failure.getMessage().contains("STUDIO_EVAL_SERVICE_TOKEN"));
            assertNull(failure.getCause());
        }
    }
}
