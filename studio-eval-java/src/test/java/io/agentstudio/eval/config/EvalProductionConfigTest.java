package io.agentstudio.eval.config;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class EvalProductionConfigTest {
    private static HashMap<String, String> preview(String environment, String schema) {
        return new HashMap<>(Map.of(
                "STUDIO_ENV", environment,
                "STUDIO_SNOWFLAKE_NODE", "15",
                "STUDIO_EVAL_DB_URL", "jdbc:mysql://db.example:3306/" + schema + "?sslMode=REQUIRED",
                "STUDIO_EVAL_DB_USER", "assessor",
                "STUDIO_EVAL_DB_PASSWORD", UUID.randomUUID().toString()));
    }

    @Test
    void allProfilesRequireDedicatedMySqlAndDoNotCreateTables() {
        assertThrows(IllegalArgumentException.class, () -> new EvalProperties(Map.of()).hikariConfig());
        for (String profile : new String[]{"development", "test"}) {
            var env = preview(profile, profile.equals("test") ? "studio_eval_test" : "studio_eval_dev");
            var properties = new EvalProperties(env);
            assertEquals(properties.dbUrl(), properties.hikariConfig().getJdbcUrl());
            for (var key : new String[]{"STUDIO_EVAL_DB_URL", "STUDIO_EVAL_DB_USER",
                    "STUDIO_EVAL_DB_PASSWORD", "STUDIO_SNOWFLAKE_NODE"}) {
                var copy = new HashMap<>(env);
                copy.remove(key);
                assertThrows(IllegalArgumentException.class, () -> new EvalProperties(copy).hikariConfig());
            }
            for (String account : new String[]{"root", "SA", "  ", "a:b"}) {
                var copy = new HashMap<>(env);
                copy.put("STUDIO_EVAL_DB_USER", account);
                assertThrows(IllegalArgumentException.class, () -> new EvalProperties(copy).hikariConfig());
            }
            for (String url : new String[]{"jdbc:h2:mem:eval", "jdbc:h2:file:./eval",
                    properties.dbUrl().replace("REQUIRED", "DISABLED"), properties.dbUrl() + "&user=root",
                    properties.dbUrl().replace("studio_eval_", "studio_obs_"),
                    properties.dbUrl().replace("db.example", "user@db.example")}) {
                var copy = new HashMap<>(env);
                copy.put("STUDIO_EVAL_DB_URL", url);
                assertThrows(IllegalArgumentException.class, () -> new EvalProperties(copy).hikariConfig());
            }
            env.put("STUDIO_EVAL_DB_AUTO_INIT", "true");
            assertThrows(IllegalArgumentException.class, () -> new EvalProperties(env).hikariConfig());
        }
    }

    @Test
    void offlineInitializationIsExplicitAndTargetsOnlyTheExpectedEnvironment() {
        assertDoesNotThrow(() -> new EvalProperties(preview("test", "studio_eval_test")).validateInitialization());
        assertDoesNotThrow(() -> new EvalProperties(preview("development", "studio_eval_dev")).validateInitialization());
        for (String env : new String[]{"", "development", "test", "production"}) {
            var rejected = preview(env, "studio_eval_prod");
            rejected.put("STUDIO_EVAL_AUTH_TOKEN_SHA256", "f".repeat(64));
            rejected.computeIfPresent("STUDIO_EVAL_DB_URL", (key, url) -> url.replace("REQUIRED", "VERIFY_IDENTITY"));
            assertThrows(IllegalArgumentException.class, () -> new EvalProperties(rejected).validateInitialization());
        }
    }

    @Test
    void productionPreventsSilentTestStorageAndPrivilegedConnections() {
        String url = "jdbc:mysql://db.example/studio_eval_preview?sslMode=VERIFY_IDENTITY";
        var env = new HashMap<>(Map.of(
                "STUDIO_ENV", "production", "STUDIO_SNOWFLAKE_NODE", "12",
                "STUDIO_EVAL_DB_URL", url, "STUDIO_EVAL_DB_USER", "assessor",
                "STUDIO_EVAL_DB_PASSWORD", UUID.randomUUID().toString(),
                "STUDIO_EVAL_AUTH_TOKEN_SHA256", "f".repeat(64)));
        assertEquals(url, new EvalProperties(env).hikariConfig().getJdbcUrl());
        for (String bad : new String[]{"", url.replace("VERIFY_IDENTITY", "REQUIRED"),
                url.replace("studio_eval_preview", "studio_obs_prod"), url + "&user=root",
                url + "&sslMode=DISABLED", url + "&allowMultiQueries=true"}) {
            env.put("STUDIO_EVAL_DB_URL", bad);
            assertThrows(IllegalArgumentException.class, () -> new EvalProperties(env).hikariConfig());
        }
        env.put("STUDIO_EVAL_DB_URL", url);
        for (var entry : Map.of("STUDIO_EVAL_DB_USER", "root", "STUDIO_EVAL_DB_AUTO_INIT", "true",
                "STUDIO_EVAL_AUTH_TOKEN_SHA256", "", "STUDIO_EVAL_DB_PASSWORD", "").entrySet()) {
            var copy = new HashMap<>(env);
            copy.put(entry.getKey(), entry.getValue());
            assertThrows(IllegalArgumentException.class, () -> new EvalProperties(copy).hikariConfig());
        }
    }
}
