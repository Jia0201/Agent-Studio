package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.execution.OfficialServiceClient;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.PlatformMcpManagement;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;

class ServiceOriginsTest {
    @Test
    void nonLocalServiceOriginsAreExplicitAndRoleSpecific() {
        var origins =
                new ServiceOrigins(
                        Map.of(
                                "STUDIO_SESSION_SANDBOX_MODE", "off",
                                "STUDIO_TRUSTED_GATEWAY_ORIGIN", "http://gateway:18104",
                                "STUDIO_TRUSTED_DATAPLANE_ORIGIN", "http://dataplane:18102",
                                "STUDIO_TRUSTED_MCP_ORIGIN", "http://mcp:18105"));
        var token = "a".repeat(40);
        new OfficialServiceClient(
                        URI.create("http://gateway:18104"),
                        token,
                        ConfigurationStore.JSON.createArrayNode(),
                        256,
                        origins)
                .runtime(URI.create("http://dataplane:18102"), token);
        new PlatformMcpManagement(
                URI.create("http://mcp:18105"), token, Duration.ofSeconds(10), origins);
        assertThrows(
                IllegalArgumentException.class,
                () -> new PlatformMcpManagement(URI.create("http://mcp:18105"), token));
        for (String uri :
                List.of(
                        "http://gateway:18104",
                        "http://mcp:18104",
                        "https://mcp:18105",
                        "http://user@localhost",
                        "http://localhost/sub",
                        "http://localhost?x=y",
                        "http://localhost#fragment",
                        "http://localhost:0",
                        "file://localhost"))
            assertThrows(IllegalArgumentException.class, () -> origins.mcp(URI.create(uri)), uri);
    }

    @Test
    void onlyDataplanePeerOrLoopbackMayReachModelBroker() throws Exception {
        var peer = InetAddress.getByName("192.0.2.11");
        var defaults = new ServiceOrigins(Map.of());
        assertFalse(defaults.acceptsModelCaller(peer));
        assertTrue(defaults.acceptsModelCaller(InetAddress.getLoopbackAddress()));
        var trusted =
                new ServiceOrigins(
                        Map.of("STUDIO_TRUSTED_DATAPLANE_ORIGIN", "https://192.0.2.11:18102"));
        assertTrue(trusted.acceptsModelCaller(peer));
        assertFalse(trusted.acceptsModelCaller(InetAddress.getByName("192.0.2.12")));
    }

    @Test
    void nativeTeamsDefaultToExecutionModeAndRespectExplicitOverrides() {
        for (var flag : List.of("STUDIO_FIXED_TEAM_ENABLED", "STUDIO_EXECUTION_STRATEGIES_ENABLED")) {
            assertTrue(new PlatformConfiguration(Map.of()).enabled(flag));
            assertFalse(new PlatformConfiguration(Map.of(flag, "false")).enabled(flag));
            for (var mode : List.of("off", "required"))
                assertFalse(new PlatformConfiguration(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode)).enabled(flag));
        }
    }

    @Test
    void invalidEnvironmentCannotStartWithUnintendedSettings() {
        var settings =
                new PlatformConfiguration(
                        Map.of(
                                "STUDIO_PLATFORM_PORT",
                                "65536",
                                "STUDIO_FIXED_TEAM_ENABLED",
                                "yes"));
        assertThrows(IllegalArgumentException.class, settings::port);
        assertThrows(
                IllegalArgumentException.class,
                () -> settings.enabled("STUDIO_FIXED_TEAM_ENABLED"));
        assertThrows(IllegalArgumentException.class, () -> settings.required("MISSING"));
    }
}
