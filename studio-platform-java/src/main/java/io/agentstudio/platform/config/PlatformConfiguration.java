package io.agentstudio.platform.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;

import java.io.IOException;
import java.net.SocketException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Startup snapshot of service configuration bound from Spring application.yaml and overrides. */
public final class PlatformConfiguration {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<String, String> env;
    private volatile PlatformSettings settings;
    private final ServiceOrigins origins;
    private final EvaluationConfiguration evaluation;

    public PlatformConfiguration(Map<String, String> env) {
        this.env = Map.copyOf(env);
        this.origins = new ServiceOrigins(this.env);
        this.evaluation = EvaluationConfiguration.from(this.env);
    }

    public PlatformSettings settings() {
        PlatformSettings resolved = settings;
        if (resolved == null) {
            resolved = PlatformSettings.from(env);
            settings = resolved;
        }
        return resolved;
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

    public EvaluationConfiguration evaluation() {
        return evaluation;
    }

    public String value(String name) {
        String value = env.get(name);
        return value == null || value.isBlank() ? null : value;
    }

    /** Resolve a non-secret configuration key from overrides or packaged application.yaml. */
    public String configured(String name) {
        String value = value(name);
        return value != null ? value : PackagedDefaults.value(name);
    }

    public String required(String name) {
        String value = value(name);
        if (value == null) throw new IllegalArgumentException("Missing " + name);
        return value;
    }

    public boolean enabled(String name) {
        String value = value(name);
        if (value == null && ("STUDIO_FIXED_TEAM_ENABLED".equals(name)
                || "STUDIO_EXECUTION_STRATEGIES_ENABLED".equals(name)))
            return origins.sessionMode() == SessionMode.EXECUTION;
        if (value == null) value = PackagedDefaults.optional(name);
        if (value == null || value.equalsIgnoreCase("false")) return false;
        if (value.equalsIgnoreCase("true")) return true;
        throw new IllegalArgumentException("Expected true or false for " + name);
    }

    /** Isolated previews can opt out of scanning and recovering previous model runs. */
    public boolean modelRecoveryEnabled() {
        return settings().modelRecoveryEnabled();
    }

    public long slowRequestMillis() {
        return settings().slowRequestMs();
    }

    public String bindAddress() {
        return settings().bindAddress();
    }

    public int port() {
        return settings().port();
    }

    public int assetMaxBytes() {
        return settings().assetMaxBytes();
    }

    public long assetAccountMaxBytes() {
        return settings().assetAccountMaxBytes();
    }

    public long ocrTimeoutMillis() {
        return settings().assetOcrTimeoutMs();
    }

    public Duration mcpManagementTimeout() {
        return Duration.ofSeconds(settings().mcpManagementTimeoutSeconds());
    }

    public int officialClientMaxScopes() {
        return settings().officialClientMaxScopes();
    }

    public String officialDynamicTenant() {
        return settings().officialDynamicTenant();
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
        for (String origin : settings().mobileAudienceOrigins().split(","))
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
