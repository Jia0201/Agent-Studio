package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

class PlatformSettingsTest {
    @Test
    void gatewaySocketSettingsBindWithoutLeakingBadValues() {
        var settings = GatewaySocketSettings.from(new PlatformConfiguration(Map.of(
                "STUDIO_AGENT_EVENT_WS_PORT", "19108", "STUDIO_AGENT_EVENT_WS_RECONNECTS", "0")));
        assertEquals(19108, settings.port());
        assertEquals(0, settings.reconnects());
        assertEquals(512, settings.pendingLimit());
        for (String value : java.util.List.of("secret-bad-val", "0", "65536")) {
            var invalid = assertThrows(IllegalArgumentException.class, () -> GatewaySocketSettings.from(
                    new PlatformConfiguration(Map.of("STUDIO_AGENT_EVENT_WS_PENDING_LIMIT", value))));
            assertEquals("Invalid STUDIO_AGENT_EVENT_WS_PENDING_LIMIT", invalid.getMessage());
        }
    }

    @Test
    void bindsNonSecretDefaultsFromApplicationYaml() {
        var config = new PlatformConfiguration(Map.of());
        var settings = config.settings();
        assertEquals("development", settings.env());
        assertEquals("127.0.0.1", config.bindAddress());
        assertEquals(18100, config.port());
        assertEquals(500L, config.slowRequestMillis());
        assertTrue(config.modelRecoveryEnabled());
        assertEquals(268435456, config.assetMaxBytes());
        assertEquals(10737418240L, config.assetAccountMaxBytes());
        assertEquals(55000L, config.ocrTimeoutMillis());
        assertEquals(Duration.ofSeconds(40), config.mcpManagementTimeout());
        assertEquals(256, config.officialClientMaxScopes());
        assertEquals("default", config.officialDynamicTenant());
        assertEquals(3000, settings.obsConnectTimeoutMs());
        assertEquals(10000, settings.obsTimeoutMs());
        assertEquals(8388608, settings.obsMaxResponseBytes());
        assertEquals(200, settings.redisConnectTimeoutMs());
        assertEquals(200, settings.redisSocketTimeoutMs());
        assertEquals(8, settings.redisPoolMaxTotal());
        assertEquals(4, settings.redisPoolMaxIdle());
        assertEquals(50, settings.redisPoolMaxWaitMs());
        assertEquals(30, settings.poolKeepAliveSeconds());
        assertEquals(2, settings.poolShutdownTimeoutSeconds());
        assertEquals(SessionMode.EXECUTION, config.origins().sessionMode());
    }

    @Test
    void explicitOverridesWinAndInvalidSettingsFailWithoutLeakingValues() {
        var config = new PlatformConfiguration(Map.of(
                "STUDIO_PLATFORM_BIND_ADDRESS", "0.0.0.0",
                "STUDIO_PLATFORM_PORT", "19100",
                "STUDIO_SLOW_REQUEST_MS", "250",
                "STUDIO_MODEL_RECOVERY_ENABLED", "false",
                "STUDIO_ASSET_OCR_TIMEOUT_MS", "30000",
                "STUDIO_MCP_MANAGEMENT_TIMEOUT_SECONDS", "15",
                "STUDIO_REDIS_POOL_MAX_TOTAL", "12",
                "STUDIO_REDIS_POOL_MAX_IDLE", "6"));
        assertEquals("0.0.0.0", config.bindAddress());
        assertEquals(19100, config.port());
        assertEquals(250L, config.slowRequestMillis());
        assertFalse(config.modelRecoveryEnabled());
        assertEquals(30000L, config.ocrTimeoutMillis());
        assertEquals(Duration.ofSeconds(15), config.mcpManagementTimeout());
        assertEquals(12, config.settings().redisPoolMaxTotal());
        assertEquals(6, config.settings().redisPoolMaxIdle());

        var bad = assertThrows(IllegalArgumentException.class,
                () -> new PlatformConfiguration(Map.of("STUDIO_SLOW_REQUEST_MS", "secret-bad-val")).slowRequestMillis());
        assertFalse(bad.getMessage().contains("secret-bad-val"));
        assertThrows(IllegalArgumentException.class,
                () -> new PlatformConfiguration(Map.of("STUDIO_PLATFORM_PORT", "70000")).port());
        assertThrows(IllegalArgumentException.class,
                () -> new PlatformConfiguration(Map.of("STUDIO_MODEL_RECOVERY_ENABLED", "TRUE")).modelRecoveryEnabled());
    }
}
