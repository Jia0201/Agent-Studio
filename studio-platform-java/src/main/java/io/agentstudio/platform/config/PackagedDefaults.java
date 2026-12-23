package io.agentstudio.platform.config;

import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.core.env.AbstractEnvironment;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/** Lazy, shared fallback for direct Map construction outside the Boot application. */
final class PackagedDefaults {
    private static final ConfigurableEnvironment DEFAULTS = load();

    private PackagedDefaults() {}

    static String value(String key) {
        String found = optional(key);
        if (found != null) return found;
        throw new IllegalArgumentException("Missing " + key);
    }

    static String optional(String key) {
        for (var source : DEFAULTS.getPropertySources()) {
            Object value = source.getProperty(key);
            if (value != null) return value.toString();
        }
        return null;
    }

    private static ConfigurableEnvironment load() {
        // Start with no system property or environment sources and no file-system search paths.
        var environment = new AbstractEnvironment() {};
        environment.getPropertySources().addFirst(new MapPropertySource("packaged",
                Map.of("spring.config.location", "classpath:/application.yaml")));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }
}
