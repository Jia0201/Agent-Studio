package io.agentstudio.mcp.config;

import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.HashMap;
import java.util.Map;

/** Non-secret operational settings for studio-mcp bound from application.yaml via Spring Binder. */
public record McpSettings(
        String bindAddress,
        Integer port,
        Integer timeoutMs,
        Integer maxRequestBytes,
        String storageDirectory,
        Listener listener,
        Http http,
        Database db) {

    public static McpSettings defaults() {
        return load(isolated(Map.of()));
    }

    public static McpSettings fromOverrides(Map<String, String> overrides) {
        return load(isolated(overrides));
    }

    public static McpSettings load(ConfigurableEnvironment environment) {
        try {
            return Binder.get(environment)
                    .bind("studio.mcp", McpSettings.class)
                    .orElseThrow(() -> new IllegalArgumentException("Missing studio.mcp configuration"));
        } catch (BindException invalid) {
            throw new IllegalArgumentException("Invalid MCP configuration at " + invalid.getName());
        }
    }

    static ConfigurableEnvironment isolated(Map<String, String> overrides) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        Map<String, Object> values = new HashMap<>();
        if (overrides != null) {
            overrides.forEach((k, v) -> {
                if (k != null && v != null && k.startsWith("STUDIO_")) {
                    values.put(k, v);
                }
            });
        }
        values.put("spring.config.location", "classpath:/application.yaml");
        sources.addFirst(new MapPropertySource("mcpOverrides", values));
        ConfigDataEnvironmentPostProcessor.applyTo(environment);
        return environment;
    }

    public McpSettings {
        if (bindAddress == null || bindAddress.isBlank()) {
            throw new IllegalArgumentException("Invalid MCP configuration field STUDIO_MCP_BIND_ADDRESS");
        }
        range("port", port, 0, 65535);
        range("timeout-ms", timeoutMs, 1, 30_000);
        range("max-request-bytes", maxRequestBytes, 4096, 16 * 1024 * 1024);
        if (listener == null || http == null || db == null) {
            throw new IllegalArgumentException("Incomplete MCP configuration");
        }
    }

    public record Listener(Integer maxThreads, Integer maxConnections, Integer connectionTimeoutMs) {
        public Listener {
            range("listener.max-threads", maxThreads, 1, 256);
            range("listener.max-connections", maxConnections, 1, 4096);
            range("listener.connection-timeout-ms", connectionTimeoutMs, 250, 300_000);
        }
    }

    public record Http(Integer connectTimeoutMs) {
        public Http {
            range("http.connect-timeout-ms", connectTimeoutMs, 100, 60_000);
        }
    }

    public record Database(
            Integer poolSize,
            Integer minIdle,
            Integer connectionTimeoutMs,
            Integer validationTimeoutMs,
            Integer idleTimeoutMs,
            Integer maxLifetimeMs,
            Integer initializationFailTimeoutMs,
            Integer socketTimeoutMs,
            Integer statementTimeoutSeconds,
            Integer maxPageSize,
            Integer insertBatch) {
        public Database {
            range("db.pool-size", poolSize, 1, 64);
            range("db.min-idle", minIdle, 0, poolSize);
            range("db.connection-timeout-ms", connectionTimeoutMs, 250, 300_000);
            range("db.validation-timeout-ms", validationTimeoutMs, 250, 60_000);
            range("db.idle-timeout-ms", idleTimeoutMs, 10_000, 1_799_000);
            range("db.max-lifetime-ms", maxLifetimeMs, 30_000, 3_600_000);
            range("db.initialization-fail-timeout-ms", initializationFailTimeoutMs, -1, 300_000);
            range("db.socket-timeout-ms", socketTimeoutMs, 500, 300_000);
            range("db.statement-timeout-seconds", statementTimeoutSeconds, 1, 3600);
            range("db.max-page-size", maxPageSize, 1, 500);
            range("db.insert-batch", insertBatch, 1, 1024);
        }
    }

    private static void range(String field, Integer value, int min, int max) {
        if (value == null || value < min || value > max) {
            throw new IllegalArgumentException("studio.mcp." + field + " out of allowed bounds");
        }
    }
}
