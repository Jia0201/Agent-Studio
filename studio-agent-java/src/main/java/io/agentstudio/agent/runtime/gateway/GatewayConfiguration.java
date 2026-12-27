package io.agentstudio.agent.runtime.gateway;

import com.zaxxer.hikari.HikariConfig;
import io.agentstudio.agent.runtime.gateway.storage.RunLeases;
import org.springframework.boot.context.config.ConfigDataEnvironmentPostProcessor;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.AbstractEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** One snapshot per gateway startup. No application context, component scanning or SPI initialization. */
final class GatewayConfiguration {
    private static final Map<String, String> DEFAULTS = defaults();
    final Map<String, String> environment;

    private GatewayConfiguration(Map<String, String> values) {
        environment = Map.copyOf(values);
    }

    static GatewayConfiguration load(Map<String, String> process) {
        var values = new HashMap<>(DEFAULTS);
        String file = process.get("SPRING_CONFIG_ADDITIONAL_LOCATION");
        if (file != null && !file.isBlank()) overlay(values, file);
        // Preserve the existing runtime, PI and model credential sources verbatim, including ${...}.
        values.putAll(process);
        return new GatewayConfiguration(values);
    }

    int eventPort() { return eventSetting("PORT", 65535); }
    record SocketSettings(int limit, int ioThreads, int handshakeSeconds, int idleSeconds, int shutdownSeconds) {}

    SocketSettings eventSettings() {
        return new SocketSettings(eventSetting("LIMIT", 16384), eventSetting("IO_THREADS", 128),
                eventSetting("HANDSHAKE_SECONDS", 60),
                eventSetting("IDLE_SECONDS", 600), eventSetting("SHUTDOWN_SECONDS", 60));
    }

    private int eventSetting(String name, int maximum) {
        String key = "STUDIO_AGENT_EVENT_WS_" + name;
        String value = environment.get(key);
        if (value == null || !value.matches("[1-9][0-9]{0,4}") || Integer.parseInt(value) > maximum)
            throw new IllegalArgumentException("Invalid " + key);
        return Integer.parseInt(value);
    }

    boolean debugRedactPii() {
        return switch (environment.getOrDefault("STUDIO_OBS_DEBUG_REDACT_PII", "false")) {
            case "false" -> false;
            case "true" -> true;
            default -> throw new IllegalArgumentException("Invalid STUDIO_OBS_DEBUG_REDACT_PII");
        };
    }

    private static Map<String, String> defaults() {
        var env = new AbstractEnvironment() {};
        env.getPropertySources().addFirst(new MapPropertySource("gateway", Map.of(
                "spring.config.location", "classpath:/runtime/application.yaml")));
        ConfigDataEnvironmentPostProcessor.applyTo(env);
        var values = new HashMap<String, String>();
        for (var source : env.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> entries)) continue;
            for (String name : entries.getPropertyNames()) {
                if (name.startsWith("STUDIO_")) values.putIfAbsent(name, entries.getProperty(name).toString());
            }
        }
        return Map.copyOf(values);
    }

    private static void overlay(Map<String, String> values, String location) {
        try {
            Path path = location.startsWith("file:") ? Path.of(URI.create(location)) : Path.of(location);
            if (!path.isAbsolute() || !path.toString().matches(".+[.]ya?ml") || !Files.isRegularFile(path)) {
                throw new IllegalArgumentException();
            }
            // Read exactly this document. No sibling profile files, imports or other services' settings.
            var sources = new YamlPropertySourceLoader().load("runtime", new FileSystemResource(path));
            if (sources.size() != 1 || !(sources.get(0) instanceof EnumerablePropertySource<?> entries)) {
                throw new IllegalArgumentException();
            }
            for (String name : entries.getPropertyNames()) {
                if (!DEFAULTS.containsKey(name)) throw new IllegalArgumentException();
                values.put(name, entries.getProperty(name).toString());
            }
        } catch (IOException | RuntimeException invalid) {
            // YAML parser diagnostics may contain private paths or the offending line.
            throw new IllegalArgumentException("Invalid runtime SPRING_CONFIG_ADDITIONAL_LOCATION");
        }
    }

    HikariConfig pool() {
        var pool = new HikariConfig();
        String poolName = environment.get("STUDIO_RUNTIME_DB_POOL_NAME");
        if (poolName != null && !poolName.isBlank()) pool.setPoolName(poolName);
        int maximum = number("POOL_SIZE", 1, 128);
        int timeout = number("CONNECTION_TIMEOUT_MS", 500, 120_000);
        pool.setMaximumPoolSize(maximum);
        pool.setMinimumIdle(number("MIN_IDLE", 0, maximum));
        pool.setConnectionTimeout(timeout);
        pool.setValidationTimeout(number("VALIDATION_TIMEOUT_MS", 250, timeout - 1));
        pool.addDataSourceProperty("connectTimeout", Integer.toString(number("CONNECT_TIMEOUT_MS", 250, 120_000)));
        pool.addDataSourceProperty("socketTimeout", Integer.toString(number("SOCKET_TIMEOUT_MS", 250, 300_000)));
        pool.addDataSourceProperty("useLocalSessionState", "true");
        pool.addDataSourceProperty("elideSetAutoCommits", "true");
        pool.addDataSourceProperty("rewriteBatchedStatements", "true");
        // A disconnected write must fail rather than continue on another session.
        pool.addDataSourceProperty("autoReconnect", "false");
        return pool;
    }

    int statementTimeoutSeconds() {
        return number("STATEMENT_TIMEOUT_SECONDS", 1, 300);
    }

    RunLeases runLeases() { return RunLeases.from(environment); }

    int bindingCacheSize() {
        return runtimeNumber("STUDIO_RUNTIME_BINDING_CACHE_SIZE", 0, 100_000);
    }

    int bindingCacheSeconds() {
        return runtimeNumber("STUDIO_RUNTIME_BINDING_CACHE_SECONDS", 1, 3600);
    }

    long redisInitialBackoffMs() {
        return runtimeNumber("STUDIO_RUNTIME_REDIS_INITIAL_BACKOFF_MS", 100, 60_000);
    }

    long redisMaxBackoffMs() {
        long initial = redisInitialBackoffMs();
        return runtimeNumber("STUDIO_RUNTIME_REDIS_MAX_BACKOFF_MS", (int) initial, 300_000);
    }

    private int number(String suffix, int min, int max) {
        return runtimeNumber("STUDIO_RUNTIME_DB_" + suffix, min, max);
    }

    private int runtimeNumber(String name, int min, int max) {
        String raw = environment.get(name);
        if (raw != null && raw.matches("[0-9]{1,9}")) {
            int value = Integer.parseInt(raw);
            if (value >= min && value <= max) return value;
        }
        throw new IllegalArgumentException("Invalid " + name);
    }
}
