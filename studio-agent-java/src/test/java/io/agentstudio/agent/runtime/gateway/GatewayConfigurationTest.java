package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.spi.RuntimeKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Configuration only. No DataSource, HTTP server, worker or Spring context is started. */
class GatewayConfigurationTest {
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
