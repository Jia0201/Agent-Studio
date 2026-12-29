package io.agentstudio.eval.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Exercises Spring Config Data and binding only. No context, server or database is opened. */
class EvalYamlConfigurationTest {
    @Test
    void bundledDefaultsHaveNoStorageIdentityAndProfilesControlTelemetry() {
        var defaults = new EvalProperties(Map.of());
        assertEquals(18117, defaults.port());
        assertEquals("127.0.0.1", defaults.bindAddress());
        assertFalse(defaults.emitTelemetry());
        assertTrue(defaults.dbUrl().isEmpty());
        assertTrue(defaults.dbUser().isEmpty());
        assertTrue(defaults.dbPassword().isEmpty());
        assertThrows(IllegalArgumentException.class, defaults::snowflakeNode);
        assertTrue(new EvalProperties(Map.of("STUDIO_ENV", "development")).emitTelemetry());
        assertTrue(new EvalProperties(Map.of("STUDIO_ENV", "production")).emitTelemetry());
        assertFalse(new EvalProperties(Map.of("STUDIO_ENV", "test")).emitTelemetry());
        assertFalse(new EvalProperties(Map.of(
                "STUDIO_ENV", "production", "STUDIO_EVAL_EMIT_TELEMETRY", "false")).emitTelemetry());
    }

    @Test
    void originalNamesOverrideOperationalSettingsAndRawCredentialsAreNeverExpanded() {
        String password = "  literal-" + UUID.randomUUID() + "-${STUDIO_EVAL_PORT}-${unknown}  ";
        var config = new EvalProperties(Map.ofEntries(
                Map.entry("STUDIO_ENV", "test"),
                Map.entry("STUDIO_EVAL_DB_URL", "jdbc:mysql://db.example/studio_eval_test?sslMode=REQUIRED"),
                Map.entry("STUDIO_EVAL_DB_USER", "eval_user"),
                Map.entry("STUDIO_EVAL_DB_PASSWORD", password),
                Map.entry("STUDIO_OBSERVABILITY_TOKEN", password),
                Map.entry("STUDIO_SNOWFLAKE_NODE", "1023"),
                Map.entry("STUDIO_EVAL_DB_POOL_SIZE", "11"),
                Map.entry("STUDIO_EVAL_DB_MIN_IDLE", "2"),
                Map.entry("STUDIO_EVAL_DB_CONNECTION_TIMEOUT_MS", "8500"),
                Map.entry("STUDIO_EVAL_DB_IDLE_TIMEOUT_MS", "45000"),
                Map.entry("STUDIO_EVAL_DB_STATEMENT_TIMEOUT_SECONDS", "21"),
                Map.entry("STUDIO_EVAL_PORT", "18555"),
                Map.entry("STUDIO_EVAL_HTTP_THREADS", "12"),
                Map.entry("STUDIO_EVAL_TRACE_TIMEOUT_MS", "6111"),
                Map.entry("STUDIO_EVAL_TELEMETRY_TIMEOUT_MS", "7111"),
                Map.entry("STUDIO_EVAL_TRACE_MAX_BYTES", "32768"),
                Map.entry("STUDIO_OBSERVABILITY_URL", "https://trace.example/")));
        assertEquals(18555, config.port());
        assertEquals(12, config.http().threads());
        assertEquals(6111, config.clients().traceTimeoutMs());
        assertEquals(7111, config.clients().telemetryTimeoutMs());
        assertEquals(32768, config.clients().traceMaxBytes());
        assertEquals("https://trace.example", config.observabilityUrl());
        assertEquals(21, config.database().statementTimeoutSeconds());
        var pool = config.hikariConfig();
        assertEquals(11, pool.getMaximumPoolSize());
        assertEquals(2, pool.getMinimumIdle());
        assertEquals(8500L, pool.getConnectionTimeout());
        assertEquals(45000L, pool.getIdleTimeout());
        assertTrue(password.equals(pool.getPassword()), "STUDIO_EVAL_DB_PASSWORD");
        assertTrue(password.equals(config.observabilityToken()), "STUDIO_OBSERVABILITY_TOKEN");
        assertFalse(config.toString().contains("literal-"));
    }

    @Test
    void legacyModelSettingsAreNoLongerConsumed() {
        String marker = UUID.randomUUID().toString();
        var config = new EvalProperties(Map.of("STUDIO_EVAL_JUDGE_BASE_URL", "https://judge.invalid",
                "STUDIO_EVAL_JUDGE_API_KEY", marker));
        assertFalse(config.redactionSecrets().contains(marker));
        assertFalse(config.toString().contains("judgeConfigured"));
    }

    @Test
    void externalSpringPropertiesRespectSourcePrecedence() {
        var environment = EvalConfigurationSources.isolated(Map.of("STUDIO_ENV", "test"));
        String token = " " + UUID.randomUUID() + "${unchanged} ";
        environment.getPropertySources().addFirst(new MapPropertySource("external", Map.of(
                "studio.eval.http.queue-capacity", 72,
                "studio.eval.db.read-batch", 12,
                "studio.eval.clients.trace-timeout-ms", 6201,
                "STUDIO_PLATFORM_TOKEN", token)));
        var config = new EvalProperties(environment);
        assertEquals(72, config.http().queueCapacity());
        assertEquals(12, config.database().readBatch());
        assertEquals(6201, config.clients().traceTimeoutMs());
        assertTrue(token.equals(config.platformToken()), "STUDIO_PLATFORM_TOKEN");
    }

    @Test
    void requestLimitMatchesPlatformProxyBounds() {
        String key = "STUDIO_EVAL_MAX_REQUEST_BYTES";
        for (int bytes : List.of(4096, 16 << 20)) {
            assertEquals(bytes, new EvalProperties(Map.of(key, Integer.toString(bytes))).maxRequestBytes());
        }
        for (int bytes : List.of(1, 4095, (16 << 20) + 1)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new EvalProperties(Map.of(key, Integer.toString(bytes))));
        }
    }

    @Test
    void invalidConfigurationCannotSilentlyFallBackToDefaults() {
        for (var entry : Map.ofEntries(
                Map.entry("STUDIO_ENV", "staging"),
                Map.entry("STUDIO_EVAL_EMIT_TELEMETRY", "maybe"),
                Map.entry("STUDIO_EVAL_DB_AUTO_INIT", "true"),
                Map.entry("STUDIO_EVAL_PORT", "65536"),
                Map.entry("STUDIO_EVAL_BIND", " "),
                Map.entry("STUDIO_EVAL_HTTP_THREADS", "0"),
                Map.entry("STUDIO_EVAL_HTTP_QUEUE_CAPACITY", "-2"),
                Map.entry("STUDIO_EVAL_DB_CONNECTION_TIMEOUT_MS", "249"),
                Map.entry("STUDIO_EVAL_DB_IDLE_TIMEOUT_MS", "1000"),
                Map.entry("STUDIO_EVAL_DB_MIN_IDLE", "9"),
                Map.entry("STUDIO_EVAL_TRACE_TIMEOUT_MS", "zero"),
                Map.entry("STUDIO_EVAL_TELEMETRY_TIMEOUT_MS", "0"),
                Map.entry("STUDIO_OBSERVABILITY_URL", "http://obs.example"),
                Map.entry("STUDIO_PLATFORM_URL", "https://platform.example:65536")).entrySet()) {
            assertThrows(IllegalArgumentException.class,
                    () -> new EvalProperties(Map.of(entry.getKey(), entry.getValue())), entry.getKey());
        }
        assertThrows(IllegalArgumentException.class, () -> new EvalProperties(Map.of("STUDIO_EVAL_PORT", "")));
        var environment = EvalConfigurationSources.isolated(Map.of("STUDIO_ENV", "production"));
        environment.setActiveProfiles("test");
        assertThrows(IllegalArgumentException.class, () -> new EvalProperties(environment));
    }

    @Test
    void implicitProfileCannotAuthorizeOfflineSchemaInitialization() {
        var values = new HashMap<>(Map.of(
                "STUDIO_EVAL_DB_URL", "jdbc:mysql://db.example/studio_eval_dev?sslMode=REQUIRED",
                "STUDIO_EVAL_DB_USER", "eval_user",
                "STUDIO_EVAL_DB_PASSWORD", UUID.randomUUID().toString(),
                "STUDIO_SNOWFLAKE_NODE", "1"));
        assertThrows(IllegalArgumentException.class, () -> new EvalProperties(values).validateInitialization());
        values.put("STUDIO_ENV", "development");
        new EvalProperties(values).validateInitialization();
    }
}
