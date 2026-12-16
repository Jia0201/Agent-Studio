package io.agentstudio.eval.config;

import com.zaxxer.hikari.HikariConfig;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Runtime configuration for studio-eval-java.
 * Defensive rule: credentials (DB password, Judge API key, platform/service tokens) are held in
 * memory only and NEVER emitted by toString(), logs, database rows, or HTTP error responses.
 */
public final class EvalProperties {
    private final Map<String, String> values;

    public EvalProperties(Map<String, String> values) {
        this.values = Collections.unmodifiableMap(new HashMap<>(values));
    }

    public String value(String key, String defaultValue) {
        String v = values.get(key);
        return (v == null || v.isBlank()) ? defaultValue : v.trim();
    }

    public String secret(String key) {
        String v = values.get(key);
        return (v == null || v.isEmpty()) ? "" : v;
    }

    public boolean enabled(String key, boolean defaultValue) {
        String v = values.get(key);
        if (v == null || v.isBlank()) return defaultValue;
        String lower = v.trim().toLowerCase();
        return lower.equals("1") || lower.equals("true") || lower.equals("yes") || lower.equals("on");
    }

    public int intValue(String key, int defaultValue, int min, int max) {
        String v = values.get(key);
        if (v == null || v.isBlank()) return defaultValue;
        int parsed = Integer.parseInt(v.trim());
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException(key + " out of allowed bounds");
        }
        return parsed;
    }

    public String bindAddress() {
        return value("STUDIO_EVAL_BIND", "127.0.0.1");
    }

    public int port() {
        return intValue("STUDIO_EVAL_PORT", 18117, 0, 65535);
    }

    public int maxRequestBytes() {
        return intValue("STUDIO_EVAL_MAX_REQUEST_BYTES", 2 * 1024 * 1024, 4096, 16 * 1024 * 1024);
    }

    public int snowflakeNode() {
        return intValue("STUDIO_SNOWFLAKE_NODE", 0, 0, 1023);
    }

    public String dbUrl() {
        return value("STUDIO_EVAL_DB_URL", "");
    }

    public String databaseName() {
        if (!verifiedDatabase(dbUrl(), production())) {
            throw new IllegalArgumentException("STUDIO_EVAL_DB_URL must use a dedicated TLS MySQL evaluation database");
        }
        return java.net.URI.create(dbUrl().substring(5)).getRawPath().substring(1);
    }

    public String observabilityUrl() {
        return stripTrailingSlash(value("STUDIO_OBSERVABILITY_URL", "http://127.0.0.1:18116"));
    }

    public String platformUrl() {
        return stripTrailingSlash(value("STUDIO_PLATFORM_URL", "http://127.0.0.1:18100"));
    }

    public String judgeBaseUrl() {
        return stripTrailingSlash(value("STUDIO_EVAL_JUDGE_BASE_URL", ""));
    }

    public String judgeModel() {
        return value("STUDIO_EVAL_JUDGE_MODEL", "gpt-4.1-mini");
    }

    public boolean emitTelemetry() {
        return enabled("STUDIO_EVAL_EMIT_TELEMETRY", false);
    }

    public String observationReadSecret() {
        return secret("STUDIO_OBS_PROXY_SECRET");
    }

    public String authTokenSha256() {
        return value("STUDIO_EVAL_AUTH_TOKEN_SHA256", "");
    }

    public String platformToken() {
        return secret("STUDIO_PLATFORM_TOKEN");
    }

    public String observabilityToken() {
        return secret("STUDIO_OBSERVABILITY_TOKEN");
    }

    public String judgeApiKey() {
        return secret("STUDIO_EVAL_JUDGE_API_KEY");
    }

    public HikariConfig hikariConfig() {
        validateDeployment();
        HikariConfig hc = new HikariConfig();
        hc.setPoolName("studio-eval-pool");
        hc.setJdbcUrl(dbUrl());
        hc.setUsername(value("STUDIO_EVAL_DB_USER", ""));
        hc.setPassword(secret("STUDIO_EVAL_DB_PASSWORD"));
        hc.setMaximumPoolSize(intValue("STUDIO_EVAL_DB_POOL_SIZE", 8, 1, 64));
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(10_000L);
        hc.setIdleTimeout(300_000L);
        hc.setAutoCommit(true);
        return hc;
    }

    public boolean production() {
        return "production".equals(value("STUDIO_ENV", "development"));
    }

    public void validateDeployment() {
        String env = value("STUDIO_ENV", "development");
        if (!production() && !"development".equals(env) && !"test".equals(env)) {
            throw new IllegalArgumentException("Unsupported evaluation environment");
        }
        databaseName();
        String account = value("STUDIO_EVAL_DB_USER", "");
        if (!account.matches("[a-zA-Z0-9_.-]{1,32}")
                || "root".equalsIgnoreCase(account) || "sa".equalsIgnoreCase(account)
                || secret("STUDIO_EVAL_DB_PASSWORD").isBlank()) {
            throw new IllegalArgumentException("Dedicated evaluation database credentials required");
        }
        if (!"false".equalsIgnoreCase(value("STUDIO_EVAL_DB_AUTO_INIT", "false"))) {
            throw new IllegalArgumentException("Automatic evaluation schema initialization is disabled");
        }
        if (snowflakeNode() < 1) {
            throw new IllegalArgumentException("STUDIO_SNOWFLAKE_NODE must be 1..1023");
        }
        String readSecret = observationReadSecret();
        if ((production() || !readSecret.isEmpty()) && !authTokenSha256().matches("[a-fA-F0-9]{64}")) {
            throw new IllegalArgumentException("Evaluation service authentication required");
        }
        if (!readSecret.isEmpty() && (readSecret.strip().getBytes(StandardCharsets.UTF_8).length < 32
                || readSecret.equals(observabilityToken()))) {
            throw new IllegalArgumentException("Separate observation read signing key required (32+ bytes)");
        }
    }

    public void validateInitialization() {
        validateDeployment();
        String schema = databaseName();
        if (!("test".equals(value("STUDIO_ENV", "")) && "studio_eval_test".equals(schema))
                && !("development".equals(value("STUDIO_ENV", "")) && "studio_eval_dev".equals(schema))) {
            throw new IllegalArgumentException("Schema initialization requires an explicit test or development database");
        }
    }

    private static boolean verifiedDatabase(String url, boolean production) {
        if (!url.startsWith("jdbc:mysql://")) return false;
        try {
            var uri = java.net.URI.create(url.substring(5));
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().matches("/studio_eval(?:_[A-Za-z0-9_]{1,52})?")
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawQuery() == null) return false;
            var options = new java.util.HashSet<String>();
            for (String option : uri.getRawQuery().split("&", -1)) {
                boolean valid = (!production && "sslMode=REQUIRED".equals(option))
                        || option.matches("sslMode=VERIFY_IDENTITY|useUnicode=true|characterEncoding=UTF-8"
                                + "|(?:connectionTimeZone|serverTimezone)=[A-Za-z_/]+|(?:connectTimeout|socketTimeout)=[0-9]+");
                if (!valid || !options.add(option.substring(0, option.indexOf('=')))) return false;
            }
            return options.contains("sslMode");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static String stripTrailingSlash(String url) {
        String out = url;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    @Override
    public String toString() {
        return "EvalProperties{bind="
                + bindAddress()
                + ", port="
                + port()
                + ", dbConfigured="
                + !dbUrl().isEmpty()
                + ", emitTelemetry="
                + emitTelemetry()
                + ", authConfigured="
                + !authTokenSha256().isEmpty()
                + ", judgeConfigured="
                + (!judgeBaseUrl().isEmpty() && !judgeApiKey().isEmpty())
                + "}";
    }
}
