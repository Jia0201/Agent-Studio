package io.agentstudio.platform.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;

import java.io.IOException;
import java.net.SocketException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Startup snapshot. Only service-owned JSON documents and environment values are used. */
public final class PlatformConfiguration {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<String, String> env;
    private final ServiceOrigins origins;

    public PlatformConfiguration(Map<String, String> env) {
        this.env = Map.copyOf(env);
        this.origins = new ServiceOrigins(this.env);
    }

    public boolean production() {
        return DeploymentSecurity.production(env);
    }

    public HikariConfig database() throws SocketException {
        return DatabaseConfiguration.from(env);
    }

    public ServiceOrigins origins() {
        return origins;
    }

    public String value(String name) {
        String value = env.get(name);
        return value == null || value.isBlank() ? null : value;
    }

    public String required(String name) {
        String value = value(name);
        if (value == null) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    public boolean enabled(String name) {
        String value = value(name);
        if (value == null || value.equalsIgnoreCase("false")) return false;
        if (value.equalsIgnoreCase("true")) return true;
        throw new IllegalArgumentException("Expected true or false for " + name);
    }

    /** Isolated previews can opt out of scanning and recovering previous model runs. */
    public boolean modelRecoveryEnabled() {
        return switch (env.getOrDefault("STUDIO_MODEL_RECOVERY_ENABLED", "true")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(
                    "STUDIO_MODEL_RECOVERY_ENABLED must be true or false");
        };
    }

    public long slowRequestMillis() {
        String raw = value("STUDIO_SLOW_REQUEST_MS");
        if (raw == null) return 500;
        try {
            long ms = Long.parseLong(raw);
            if (ms > 0 && ms <= 3600000) return ms;
        } catch (NumberFormatException ignored) {
            // Never log raw environment values.
        }
        throw new IllegalArgumentException("STUDIO_SLOW_REQUEST_MS must be 1..3600000");
    }

    public String bindAddress() {
        return env.getOrDefault("STUDIO_PLATFORM_BIND_ADDRESS", "127.0.0.1");
    }

    public int port() {
        int port = Integer.parseInt(env.getOrDefault("STUDIO_PLATFORM_PORT", "18100"));
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid STUDIO_PLATFORM_PORT");
        return port;
    }

    public JsonNode document(String name) throws IOException {
        String path = value(name);
        if (path == null) return null;
        JsonNode node = JSON.readTree(Path.of(path).toFile());
        if (node == null || node.isMissingNode() || node.isNull())
            throw new IllegalArgumentException("Empty configuration for " + name);
        return node;
    }

    public Set<String> mobileOrigins() {
        var origins = new HashSet<String>();
        for (String origin : env.getOrDefault("STUDIO_MOBILE_AUDIENCE_ORIGINS", "").split(","))
            if (!origin.isBlank()) origins.add(origin.trim());
        return Set.copyOf(origins);
    }

    public long assetLimit(String primary, String legacy, long fallback, long maximum) {
        String value = value(primary);
        if (value == null) value = value(legacy);
        if (value == null) return fallback;
        try {
            long parsed = Long.parseLong(value);
            if (parsed < 1024 || parsed > maximum) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid media limit: " + primary);
        }
    }
}
