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
        assertEquals(5000, defaults.getConnectionTimeout());
        assertEquals(2000, defaults.getValidationTimeout());
        assertEquals(5000, defaults.getInitializationFailTimeout());
        assertEquals("true", defaults.getDataSourceProperties().getProperty("rewriteBatchedStatements"));
        env.put("STUDIO_MYSQL_POOL_MAX", "3");
        env.put("STUDIO_MYSQL_POOL_MIN_IDLE", "0");
        env.put("STUDIO_MYSQL_POOL_TIMEOUT_MS", "400");
        var configured = DatabaseConfiguration.from(env);
        assertEquals(3, configured.getMaximumPoolSize());
        assertEquals(0, configured.getMinimumIdle());
        assertEquals(400, configured.getConnectionTimeout());
        assertEquals(399, configured.getValidationTimeout());
    }

    @Test
    void overridesPoolTimeoutsAndValidatesBeforeOpeningConnections() throws Exception {
        env.put("STUDIO_MYSQL_POOL_VALIDATION_TIMEOUT_MS", "750");
        env.put("STUDIO_MYSQL_POOL_INITIALIZATION_FAIL_TIMEOUT_MS", "3000");
        var configured = DatabaseConfiguration.from(env);
        assertEquals(750, configured.getValidationTimeout());
        assertEquals(3000, configured.getInitializationFailTimeout());
        env.put("STUDIO_MYSQL_POOL_VALIDATION_TIMEOUT_MS", "249");
        assertThrows(IllegalArgumentException.class, () -> DatabaseConfiguration.from(env));
        env.remove("STUDIO_MYSQL_POOL_VALIDATION_TIMEOUT_MS");
        env.put("STUDIO_MYSQL_POOL_INITIALIZATION_FAIL_TIMEOUT_MS", "0");
        assertThrows(IllegalArgumentException.class, () -> DatabaseConfiguration.from(env));
    }

    @Test
    void wireCompressionRequiresExplicitOptInAndPreservesProductionTls() throws Exception {
        env.put("STUDIO_ENV", "production");
        String url = "jdbc:mysql://db.example/studio?sslMode=VERIFY_IDENTITY";
        env.put("STUDIO_MYSQL_URL", url);
        assertFalse(DatabaseConfiguration.from(env).getDataSourceProperties().containsKey("useCompression"));
        env.put("STUDIO_MYSQL_WIRE_COMPRESSION", "false");
        assertFalse(DatabaseConfiguration.from(env).getDataSourceProperties().containsKey("useCompression"));
        env.put("STUDIO_MYSQL_WIRE_COMPRESSION", "true");
        var enabled = DatabaseConfiguration.from(env);
        assertEquals("true", enabled.getDataSourceProperties().getProperty("useCompression"));
        assertEquals(url, enabled.getJdbcUrl());
        env.put("STUDIO_MYSQL_URL", "jdbc:mysql://db.example/studio?sslMode=DISABLED");
        assertThrows(IllegalArgumentException.class, () -> DatabaseConfiguration.from(env));
    }

    @Test
    void rejectsInvalidWireCompressionSettings() {
        for (String invalid : new String[] {"", "TRUE", "1", " true", "false "}) {
            env.put("STUDIO_MYSQL_WIRE_COMPRESSION", invalid);
            assertThrows(IllegalArgumentException.class, () -> DatabaseConfiguration.from(env));
        }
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
