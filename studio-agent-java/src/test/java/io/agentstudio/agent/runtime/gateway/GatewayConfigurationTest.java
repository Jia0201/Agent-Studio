package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.gateway.storage.RunLeases;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Configuration only. No DataSource, HTTP server, worker or Spring context is started. */
class GatewayConfigurationTest {
    @Test void turnLimitsUseOneValidatedSnapshot(@TempDir Path dir) throws Exception {
        var file = Files.writeString(dir.resolve("runtime.yaml"), """
                STUDIO_RUNTIME_PREPARE_THREADS: 3
                STUDIO_RUNTIME_TURN_THREADS: 6
                STUDIO_RUNTIME_CUSTOM_TOOL_TIMEOUT_MS: 5050
                """);
        var limits = TurnLimits.from(GatewayConfiguration.load(Map.of(
                "SPRING_CONFIG_ADDITIONAL_LOCATION", file.toString(),
                "STUDIO_RUNTIME_TURN_THREADS", "7")).environment);
        assertEquals(3, limits.prepareThreads());
        assertEquals(7, limits.turnThreads());
        assertEquals(5050, limits.customToolMs());
        assertThrows(IllegalArgumentException.class, () -> TurnLimits.from(Map.of("STUDIO_RUNTIME_TURN_THREADS","0")));
        assertThrows(IllegalArgumentException.class, () -> TurnLimits.from(Map.of("STUDIO_RUNTIME_APPROVAL_TIMEOUT_MS","180001")));
    }

    @Test
    void leaseTimingAndSchedulerUseOneBoundedPolicy(@TempDir Path dir) throws Exception {
        var defaults = GatewayConfiguration.load(Map.of()).runLeases();
        assertEquals(new RunLeases(90, 20, 20, 2), defaults);
        var file = Files.writeString(dir.resolve("runtime.yaml"), """
                STUDIO_RUNTIME_LEASE_SECONDS: 120
                STUDIO_RUNTIME_LEASE_HEARTBEAT_SECONDS: 45
                STUDIO_RUNTIME_LEASE_SCAN_SECONDS: 17
                STUDIO_RUNTIME_LEASE_THREADS: 3
                """);
        var config = GatewayConfiguration.load(Map.of("SPRING_CONFIG_ADDITIONAL_LOCATION", file.toString(),
                "STUDIO_RUNTIME_LEASE_SECONDS", "150"));
        assertEquals(new RunLeases(150, 45, 17, 3), config.runLeases());
        for (var invalid : Map.of("SECONDS", "9", "HEARTBEAT_SECONDS", "90",
                "SCAN_SECONDS", "0", "THREADS", "33").entrySet()) {
            String key = "STUDIO_RUNTIME_LEASE_" + invalid.getKey();
            var error = assertThrows(IllegalArgumentException.class, () ->
                    GatewayConfiguration.load(Map.of(key, invalid.getValue())).runLeases());
            assertEquals("Invalid " + key, error.getMessage());
        }
    }

    @Test
    void sessionNodeBindsTheGatewayModelPolicy() {
        var config = GatewayConfiguration.load(Map.of("STUDIO_MODEL_FIRST_RESPONSE_TIMEOUT_MS", "1234",
                "STUDIO_MODEL_MAX_ATTEMPTS", "1", "STUDIO_MODEL_RETRY_JITTER_MS", "0"));
        var node = new SessionNode(config.environment, "127.0.0.1");
        assertEquals(1234, node.modelPolicy.firstResponseMs());
        assertEquals(1, node.modelPolicy.maxAttempts());
        assertEquals(0, node.modelPolicy.jitterMs());
        assertEquals(30000, node.modelPolicy.idleMs());
    }

    @Test
    void debugMaskingHasAnExplicitBooleanPolicy() {
        String flag = "STUDIO_OBS_DEBUG_REDACT_PII";
        assertFalse(GatewayConfiguration.load(Map.of()).debugRedactPii());
        assertTrue(GatewayConfiguration.load(Map.of(flag, "true")).debugRedactPii());
        assertThrows(IllegalArgumentException.class, () -> GatewayConfiguration.load(Map.of(flag, "typo")).debugRedactPii());
    }

    @Test
    void webSocketSettingsUseBoundedOverrides() {
        var config = GatewayConfiguration.load(Map.of("STUDIO_AGENT_EVENT_WS_HANDSHAKE_SECONDS", "7"));
        assertEquals(7, config.eventSettings().handshakeSeconds());
        assertEquals(2, config.eventSettings().ioThreads());
        assertThrows(IllegalArgumentException.class, () -> GatewayConfiguration.load(
                Map.of("STUDIO_AGENT_EVENT_WS_IO_THREADS", "129")).eventSettings());
        assertThrows(IllegalArgumentException.class, () -> GatewayConfiguration.load(
                Map.of("STUDIO_AGENT_EVENT_WS_LIMIT", "0")).eventSettings());
    }

    @Test
    void readsPackagedDefaultsWithoutDiscoveringOtherServices() {
        var settings = GatewayConfiguration.load(Map.of(
                "SPRING_CONFIG_LOCATION", "file:/nonexistent/another-service.yaml",
                "SPRING_PROFILES_ACTIVE", "production"));
        var config = RuntimeConfig.from(null, settings);
        assertEquals("127.0.0.1", config.host());
        assertEquals(18108, config.port());
        assertEquals(RuntimeKind.AGENTSCOPE, config.defaultRuntime());
        assertEquals("http://127.0.0.1:18104", config.agentScopeGatewayUrl().toString());
        assertEquals("http://127.0.0.1:18102", config.agentScopeDataplaneUrl().toString());
        var pool = settings.pool();
        assertEquals(8, pool.getMaximumPoolSize());
        assertEquals(1, pool.getMinimumIdle());
        assertEquals(5000, pool.getConnectionTimeout());
        assertEquals(2000, pool.getValidationTimeout());
        assertEquals("5000", pool.getDataSourceProperties().getProperty("connectTimeout"));
        assertEquals("15000", pool.getDataSourceProperties().getProperty("socketTimeout"));
        assertEquals("false", pool.getDataSourceProperties().getProperty("autoReconnect"));
        assertNull(pool.getJdbcUrl());
        assertNull(pool.getPassword());
    }

    @Test
    void fileThenProcessThenCommandLineWithLiteralCredentials(@TempDir Path dir) throws Exception {
        var yaml = Files.writeString(dir.resolve("runtime.yaml"), """
                STUDIO_AGENT_RUNTIME_PORT: 19108
                STUDIO_AGENT_RUNTIME_HOST: 0.0.0.0
                STUDIO_RUNTIME_DB_POOL_SIZE: 4
                STUDIO_RUNTIME_DB_SOCKET_TIMEOUT_MS: 23000
                """);
        Files.writeString(dir.resolve("runtime-production.yaml"), "STUDIO_RUNTIME_DB_POOL_SIZE: 99");
        var settings = GatewayConfiguration.load(Map.of(
                "SPRING_CONFIG_ADDITIONAL_LOCATION", yaml.toUri().toString(),
                "STUDIO_ENV", "production",
                "STUDIO_AGENT_AGENTSCOPE_TOKEN", "${raw}=value",
                "STUDIO_AGENT_RUNTIME_PORT", "19208",
                "STUDIO_RUNTIME_DB_SOCKET_TIMEOUT_MS", "22000",
                "STUDIO_RUNTIME_STORAGE_FILE", "/private/mount/runtime"));
        Files.delete(yaml);
        var config = RuntimeConfig.from(null, settings);
        assertEquals("0.0.0.0", config.host());
        assertEquals(19208, config.port());
        assertEquals("${raw}=value", config.agentScopeGatewayToken());
        assertFalse(config.toString().contains("raw"));
        assertEquals("/private/mount/runtime", settings.environment.get("STUDIO_RUNTIME_STORAGE_FILE"));
        assertEquals(4, settings.pool().getMaximumPoolSize());
        assertEquals("22000", settings.pool().getDataSourceProperties().getProperty("socketTimeout"));
        var command = RuntimeConfig.from(new String[]{"--port", "0", "--runtime=pi"}, settings);
        assertEquals(0, command.port());
        assertEquals(RuntimeKind.PI, command.defaultRuntime());
    }

    @Test
    void rejectsUnboundedOrInconsistentSettings() {
        for (var value : Map.of(
                "POOL_SIZE", "0", "MIN_IDLE", "9", "CONNECTION_TIMEOUT_MS", "2000",
                "VALIDATION_TIMEOUT_MS", "249", "SOCKET_TIMEOUT_MS", "0",
                "CONNECT_TIMEOUT_MS", "invalid").entrySet()) {
            String key = "STUDIO_RUNTIME_DB_" + value.getKey();
            var settings = GatewayConfiguration.load(Map.of(key, value.getValue()));
            var failure = assertThrows(IllegalArgumentException.class, settings::pool);
            assertTrue(failure.getMessage().startsWith("Invalid STUDIO_RUNTIME_DB_"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> RuntimeConfig.load(null, Map.of("STUDIO_AGENT_RUNTIME_PORT", "65536")));
    }

    @Test
    void rejectsForeignKeysImportsAndSecretsWithoutEchoingValues(@TempDir Path dir) throws Exception {
        String location = "SPRING_CONFIG_ADDITIONAL_LOCATION";
        for (String key : new String[]{"STUDIO_EVAL_PORT", "spring.config.import",
                "STUDIO_AGENT_AGENTSCOPE_TOKEN", "STUDIO_RUNTIME_STORAGE_FILE"}) {
            var yaml = Files.writeString(dir.resolve("runtime.yml"), key + ": private-value");
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> GatewayConfiguration.load(Map.of(location, yaml.toString())));
            assertFalse(failure.getMessage().contains("private-value"));
            assertNull(failure.getCause());
        }
        assertThrows(IllegalArgumentException.class,
                () -> GatewayConfiguration.load(Map.of(location, dir.toString())));
        assertThrows(IllegalArgumentException.class,
                () -> GatewayConfiguration.load(Map.of(location, "https://example.invalid/config.yaml")));
    }
}
