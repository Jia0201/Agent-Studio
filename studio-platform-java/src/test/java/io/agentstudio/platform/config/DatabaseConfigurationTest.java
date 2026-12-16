package io.agentstudio.platform.config;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

class DatabaseConfigurationTest {
    private final Map<String, String> env =
            new HashMap<>(
                    Map.of(
                            "STUDIO_MYSQL_URL",
                            "jdbc:mysql://localhost/example",
                            "STUDIO_MYSQL_USER",
                            "fixture",
                            "STUDIO_MYSQL_PASSWORD",
                            "fixture"));

    @Test
    void preservesLocalDefaultsAndAcceptsExplicitBounds() throws Exception {
        var defaults = DatabaseConfiguration.from(env);
        assertEquals(8, defaults.getMaximumPoolSize());
        assertEquals(0, defaults.getMinimumIdle());
        assertEquals("true", defaults.getDataSourceProperties().getProperty("rewriteBatchedStatements"));
        env.put("STUDIO_MYSQL_POOL_MAX", "3");
        env.put("STUDIO_MYSQL_POOL_MIN_IDLE", "0");
        env.put("STUDIO_MYSQL_POOL_TIMEOUT_MS", "400");
        var configured = DatabaseConfiguration.from(env);
        assertEquals(3, configured.getMaximumPoolSize());
        assertEquals(0, configured.getMinimumIdle());
        assertEquals(400, configured.getConnectionTimeout());
        assertTrue(configured.getValidationTimeout() < configured.getConnectionTimeout());
    }

    @Test
    void rejectsInvalidPoolBeforeOpeningConnections() {
        env.put("STUDIO_MYSQL_POOL_MIN_IDLE", "9");
        assertThrows(IllegalArgumentException.class, () -> DatabaseConfiguration.from(env));
        env.remove("STUDIO_MYSQL_POOL_MIN_IDLE");
        env.remove("STUDIO_MYSQL_PASSWORD");
        assertThrows(IllegalArgumentException.class, () -> DatabaseConfiguration.from(env));
    }
}
