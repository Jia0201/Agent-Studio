package io.agentstudio.eval.config;

import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Load Spring Config Data for offline commands without creating an application context. */
final class EvalConfigurationSources {
    private static final Set<String> RAW_KEYS = Set.of(
            "STUDIO_ENV", "STUDIO_SNOWFLAKE_NODE", "STUDIO_EVAL_DB_URL", "STUDIO_EVAL_DB_USER",
            "STUDIO_EVAL_DB_PASSWORD", "STUDIO_EVAL_MIGRATION_SOURCE", "STUDIO_EVAL_AUTH_TOKEN_SHA256",
            "STUDIO_EVAL_TRUSTED_INGRESS_ADDRESSES", "STUDIO_EVAL_JUDGE_BASE_URL",
            "STUDIO_EVAL_JUDGE_API_KEY", "STUDIO_PLATFORM_TOKEN", "STUDIO_OBSERVABILITY_TOKEN",
            "STUDIO_OBS_PROXY_SECRET");

    private EvalConfigurationSources() {}

    static ConfigurableEnvironment offline() {
        var environment = new StandardEnvironment();
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }

    /** Explicit maps are isolated from machine credentials and local working-directory files. */
    static ConfigurableEnvironment isolated(Map<String, String> overrides) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        Map<String, Object> values = new HashMap<>();
        overrides.forEach((key, value) -> {
            if (key.startsWith("STUDIO_")) values.put(key, value);
        });
        values.put("spring.config.location", "classpath:/application.yaml");
        sources.addFirst(new MapPropertySource("evalOverrides", values));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }

    static Map<String, String> read(ConfigurableEnvironment environment) {
        // Highest-priority source wins. Never resolve ${...} in passwords, API keys or tokens.
        Map<String, String> values = new HashMap<>();
        for (var source : environment.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> available)) continue;
            for (String key : RAW_KEYS) {
                if (values.containsKey(key)) continue;
                Object value = available.getProperty(key);
                if (value != null) values.put(key, value.toString());
            }
        }
        String profile = values.get("STUDIO_ENV");
        if (profile != null && !Set.of("development", "test", "production").contains(profile)) {
            throw new IllegalArgumentException("Unsupported evaluation environment");
        }
        String[] active = environment.getActiveProfiles();
        if (active.length != 1 || !active[0].equals(profile == null ? "default" : profile)) {
            throw new IllegalArgumentException("Spring profile conflicts with STUDIO_ENV");
        }
        return Map.copyOf(values);
    }
}
