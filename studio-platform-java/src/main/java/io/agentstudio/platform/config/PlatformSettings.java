package io.agentstudio.platform.config;

import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Non-secret platform runtime defaults bound from Spring application.yaml and overrides. */
public record PlatformSettings(
        String env,
        String bindAddress,
        int port,
        long slowRequestMs,
        boolean modelRecoveryEnabled,
        String mobileAudienceOrigins,
        int assetMaxBytes,
        long assetAccountMaxBytes,
        long assetOcrTimeoutMs,
        int mcpManagementTimeoutSeconds,
        int officialClientMaxScopes,
        String officialDynamicTenant,
        int obsConnectTimeoutMs,
        int obsTimeoutMs,
        int obsMaxResponseBytes,
        int redisConnectTimeoutMs,
        int redisSocketTimeoutMs,
        int redisPoolMaxTotal,
        int redisPoolMaxIdle,
        int redisPoolMaxWaitMs,
        int poolKeepAliveSeconds,
        int poolShutdownTimeoutSeconds,
        int mysqlQueryTimeoutSeconds,
        long mysqlSlowQueryMs) {

    private static final long MAX_SINGLE_ASSET_BYTES = 1024L * 1024 * 1024;
    private static final long MAX_ACCOUNT_ASSET_BYTES = 9007199254740991L;

    public PlatformSettings {
        if (!List.of("development", "test", "production").contains(env))
            throw new IllegalArgumentException("Invalid STUDIO_ENV");
        if (bindAddress == null || bindAddress.isBlank())
            throw new IllegalArgumentException("Invalid STUDIO_PLATFORM_BIND_ADDRESS");
        if (port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid STUDIO_PLATFORM_PORT");
        if (slowRequestMs < 1 || slowRequestMs > 3_600_000)
            throw new IllegalArgumentException("STUDIO_SLOW_REQUEST_MS must be 1..3600000");
        if (assetMaxBytes < 1024 || assetMaxBytes > MAX_SINGLE_ASSET_BYTES)
            throw new IllegalArgumentException("Invalid media limit: STUDIO_ASSET_MAX_BYTES");
        if (assetAccountMaxBytes < 1024 || assetAccountMaxBytes > MAX_ACCOUNT_ASSET_BYTES)
            throw new IllegalArgumentException("Invalid media limit: STUDIO_ASSET_ACCOUNT_MAX_BYTES");
        range("STUDIO_ASSET_OCR_TIMEOUT_MS", assetOcrTimeoutMs, 1000, 600_000);
        range("STUDIO_MCP_MANAGEMENT_TIMEOUT_SECONDS", mcpManagementTimeoutSeconds, 1, 600);
        range("STUDIO_OFFICIAL_CLIENT_MAX_SCOPES", officialClientMaxScopes, 1, 10_000);
        if (officialDynamicTenant == null || officialDynamicTenant.isBlank())
            throw new IllegalArgumentException("Invalid STUDIO_OFFICIAL_DYNAMIC_TENANT");
        range("STUDIO_OBS_CONNECT_TIMEOUT_MS", obsConnectTimeoutMs, 1, 60_000);
        range("STUDIO_OBS_TIMEOUT_MS", obsTimeoutMs, 1, 300_000);
        range("STUDIO_OBS_MAX_RESPONSE_BYTES", obsMaxResponseBytes, 1024, 32 << 20);
        range("STUDIO_REDIS_CONNECT_TIMEOUT_MS", redisConnectTimeoutMs, 1, 30_000);
        range("STUDIO_REDIS_SOCKET_TIMEOUT_MS", redisSocketTimeoutMs, 1, 30_000);
        range("STUDIO_REDIS_POOL_MAX_TOTAL", redisPoolMaxTotal, 1, 128);
        range("STUDIO_REDIS_POOL_MAX_IDLE", redisPoolMaxIdle, 0, redisPoolMaxTotal);
        range("STUDIO_REDIS_POOL_MAX_WAIT_MS", redisPoolMaxWaitMs, 1, 30_000);
        range("STUDIO_POOL_KEEP_ALIVE_SECONDS", poolKeepAliveSeconds, 1, 3600);
        range("STUDIO_POOL_SHUTDOWN_TIMEOUT_SECONDS", poolShutdownTimeoutSeconds, 1, 60);
        range("STUDIO_MYSQL_QUERY_TIMEOUT_SECONDS", mysqlQueryTimeoutSeconds, 1, 300);
        range("STUDIO_MYSQL_SLOW_QUERY_MS", mysqlSlowQueryMs, 1, 60_000);
    }

    public static PlatformSettings from(Map<String, String> values) {
        var source = new MapConfigurationPropertySource();
        put(source, "env", configuredStrict(values, "STUDIO_ENV"));
        put(source, "bind-address", configured(values, "STUDIO_PLATFORM_BIND_ADDRESS"));
        put(source, "port", configuredStrict(values, "STUDIO_PLATFORM_PORT"));
        put(source, "slow-request-ms", configuredStrict(values, "STUDIO_SLOW_REQUEST_MS"));
        String recovery = configuredStrict(values, "STUDIO_MODEL_RECOVERY_ENABLED");
        if (!"true".equals(recovery) && !"false".equals(recovery))
            throw new IllegalArgumentException("STUDIO_MODEL_RECOVERY_ENABLED must be true or false");
        put(source, "model-recovery-enabled", recovery);
        put(source, "mobile-audience-origins", configuredAllowBlank(values, "STUDIO_MOBILE_AUDIENCE_ORIGINS"));
        put(source, "asset-max-bytes", assetRaw(values, "STUDIO_ASSET_MAX_BYTES", "ASSET_MAX_BYTES"));
        put(source, "asset-account-max-bytes",
                assetRaw(values, "STUDIO_ASSET_ACCOUNT_MAX_BYTES", "ASSET_ACCOUNT_MAX_BYTES"));
        put(source, "asset-ocr-timeout-ms", configuredStrict(values, "STUDIO_ASSET_OCR_TIMEOUT_MS"));
        put(source, "mcp-management-timeout-seconds", configuredStrict(values, "STUDIO_MCP_MANAGEMENT_TIMEOUT_SECONDS"));
        put(source, "official-client-max-scopes", configuredStrict(values, "STUDIO_OFFICIAL_CLIENT_MAX_SCOPES"));
        put(source, "official-dynamic-tenant", configuredStrict(values, "STUDIO_OFFICIAL_DYNAMIC_TENANT"));
        put(source, "obs-connect-timeout-ms", configuredStrict(values, "STUDIO_OBS_CONNECT_TIMEOUT_MS"));
        put(source, "obs-timeout-ms", configuredStrict(values, "STUDIO_OBS_TIMEOUT_MS"));
        put(source, "obs-max-response-bytes", configuredStrict(values, "STUDIO_OBS_MAX_RESPONSE_BYTES"));
        put(source, "redis-connect-timeout-ms", configuredStrict(values, "STUDIO_REDIS_CONNECT_TIMEOUT_MS"));
        put(source, "redis-socket-timeout-ms", configuredStrict(values, "STUDIO_REDIS_SOCKET_TIMEOUT_MS"));
        put(source, "redis-pool-max-total", configuredStrict(values, "STUDIO_REDIS_POOL_MAX_TOTAL"));
        put(source, "redis-pool-max-idle", configuredStrict(values, "STUDIO_REDIS_POOL_MAX_IDLE"));
        put(source, "redis-pool-max-wait-ms", configuredStrict(values, "STUDIO_REDIS_POOL_MAX_WAIT_MS"));
        put(source, "pool-keep-alive-seconds", configuredStrict(values, "STUDIO_POOL_KEEP_ALIVE_SECONDS"));
        put(source, "pool-shutdown-timeout-seconds", configuredStrict(values, "STUDIO_POOL_SHUTDOWN_TIMEOUT_SECONDS"));
        put(source, "mysql-query-timeout-seconds", configuredStrict(values, "STUDIO_MYSQL_QUERY_TIMEOUT_SECONDS"));
        put(source, "mysql-slow-query-ms", configuredStrict(values, "STUDIO_MYSQL_SLOW_QUERY_MS"));
        try {
            return new Binder(source).bind("studio.platform", PlatformSettings.class).get();
        } catch (BindException invalid) {
            for (Throwable cause = invalid.getCause(); cause != null; cause = cause.getCause()) {
                if (cause.getClass() == IllegalArgumentException.class && cause.getMessage() != null
                        && (cause.getMessage().startsWith("Invalid ") || cause.getMessage().startsWith("STUDIO_")))
                    throw new IllegalArgumentException(cause.getMessage());
            }
            String field = invalid.getName().toString()
                    .replaceFirst("^studio\\.platform\\.", "")
                    .toUpperCase(Locale.ROOT).replace('-', '_');
            if (field.equals("SLOW_REQUEST_MS"))
                throw new IllegalArgumentException("STUDIO_SLOW_REQUEST_MS must be 1..3600000");
            if (field.equals("PORT"))
                throw new IllegalArgumentException("Invalid STUDIO_PLATFORM_PORT");
            if (field.equals("ASSET_MAX_BYTES"))
                throw new IllegalArgumentException("Invalid media limit: STUDIO_ASSET_MAX_BYTES");
            if (field.equals("ASSET_ACCOUNT_MAX_BYTES"))
                throw new IllegalArgumentException("Invalid media limit: STUDIO_ASSET_ACCOUNT_MAX_BYTES");
            throw new IllegalArgumentException("Invalid STUDIO_" + field);
        }
    }

    private static void put(MapConfigurationPropertySource source, String property, String value) {
        source.put("studio.platform." + property, value);
    }

    private static String assetRaw(Map<String, String> values, String primary, String legacy) {
        String value = values.get(primary);
        if (value == null || value.isBlank()) value = values.get(legacy);
        if (value == null || value.isBlank()) value = PackagedDefaults.value(primary);
        return value;
    }

    private static String configured(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) value = PackagedDefaults.value(key);
        return value;
    }

    private static String configuredStrict(Map<String, String> values, String key) {
        String value = values.get(key);
        return value != null ? value : PackagedDefaults.value(key);
    }

    private static String configuredAllowBlank(Map<String, String> values, String key) {
        String value = values.get(key);
        return value != null ? value : PackagedDefaults.value(key);
    }

    private static void range(String key, long value, long min, long max) {
        if (value < min || value > max)
            throw new IllegalArgumentException("Invalid " + key + " (expected " + min + " to " + max + ")");
    }
}
