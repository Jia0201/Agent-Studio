package io.agentstudio.eval.config;

import com.zaxxer.hikari.HikariConfig;

import io.agentstudio.eval.security.EndpointGuard;

import org.springframework.core.env.ConfigurableEnvironment;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Runtime configuration for studio-eval-java.
 * Defensive rule: credentials (DB password, Judge API key, platform/service tokens) are held in
 * memory only and NEVER emitted by toString(), logs, database rows, or HTTP error responses.
 */
public final class EvalProperties {
    private final Map<String, String> values;
    private final EvalSettings settings;

    public EvalProperties(Map<String, String> overrides) {
        this(EvalConfigurationSources.isolated(overrides));
    }

    public EvalProperties(ConfigurableEnvironment environment) {
        this.values = EvalConfigurationSources.read(environment);
        this.settings = EvalSettings.load(environment);
        if (!judgeBaseUrl().isEmpty() && !EndpointGuard.isValidEndpoint(judgeBaseUrl(), true)) {
            throw new IllegalArgumentException("Evaluation judge requires HTTPS or loopback HTTP");
        }
    }

    public static EvalProperties offline() {
        return new EvalProperties(EvalConfigurationSources.offline());
    }

    public EvalSettings.Http http() {
        return settings.http();
    }

    public EvalSettings.Database database() {
        return settings.db();
    }

    public EvalSettings.Clients clients() {
        return settings.clients();
    }

    /** Used only to scrub persisted values, never to populate response fields or prompts. */
    public List<String> redactionSecrets() {
        return List.of(judgeApiKey(), platformToken(), observabilityToken(), observationReadSecret(), dbPassword())
                .stream().filter(value -> !value.isEmpty()).toList();
    }

    private String secret(String key) {
        return values.getOrDefault(key, "");
    }

    public String bindAddress() {
        return settings.bind();
    }

    public int port() {
        return settings.port();
    }

    public int maxRequestBytes() {
        return settings.maxRequestBytes();
    }

    public int snowflakeNode() {
        String raw = secret("STUDIO_SNOWFLAKE_NODE");
        int node = raw.matches("[0-9]{1,4}") ? Integer.parseInt(raw) : 0;
        if (node < 1 || node > 1023) {
            throw new IllegalArgumentException("STUDIO_SNOWFLAKE_NODE must be 1..1023");
        }
        return node;
    }

    public String dbUrl() {
        return secret("STUDIO_EVAL_DB_URL");
    }

    public String dbUser() {
        return secret("STUDIO_EVAL_DB_USER");
    }

    public String dbPassword() {
        return secret("STUDIO_EVAL_DB_PASSWORD");
    }

    public String migrationSource() {
        return secret("STUDIO_EVAL_MIGRATION_SOURCE");
    }

    public String trustedIngressAddresses() {
        return secret("STUDIO_EVAL_TRUSTED_INGRESS_ADDRESSES");
    }

    public String databaseName() {
        if (!verifiedDatabase(dbUrl(), production())) {
            throw new IllegalArgumentException("STUDIO_EVAL_DB_URL must use a dedicated TLS MySQL evaluation database");
        }
        return java.net.URI.create(dbUrl().substring(5)).getRawPath().substring(1);
    }

    public String observabilityUrl() {
        return stripTrailingSlash(clients().observabilityUrl().trim());
    }

    public String platformUrl() {
        return stripTrailingSlash(clients().platformUrl().trim());
    }

    public String judgeBaseUrl() {
        return stripTrailingSlash(secret("STUDIO_EVAL_JUDGE_BASE_URL").trim());
    }

    public String judgeModel() {
        return clients().judgeModel();
    }

    public boolean emitTelemetry() {
        return settings.emitTelemetry();
    }

    public String observationReadSecret() {
        return secret("STUDIO_OBS_PROXY_SECRET");
    }

    public String authTokenSha256() {
        return secret("STUDIO_EVAL_AUTH_TOKEN_SHA256");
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
        hc.setUsername(dbUser());
        hc.setPassword(dbPassword());
        hc.setMaximumPoolSize(database().poolSize());
        hc.setMinimumIdle(database().minIdle());
        hc.setConnectionTimeout(database().connectionTimeoutMs());
        hc.setValidationTimeout(database().validationTimeoutMs());
        hc.setIdleTimeout(database().idleTimeoutMs());
        hc.setMaxLifetime(database().maxLifetimeMs());
        hc.setInitializationFailTimeout(database().initializationFailTimeoutMs());
        hc.setAutoCommit(true);
        hc.addDataSourceProperty("rewriteBatchedStatements", "true");
        hc.addDataSourceProperty("useLocalSessionState", "true");
        hc.addDataSourceProperty("elideSetAutoCommits", "true");
        hc.addDataSourceProperty("cachePrepStmts", "true");
        hc.addDataSourceProperty("prepStmtCacheSize", "250");
        hc.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");
        return hc;
    }

    public boolean production() {
        return "production".equals(values.get("STUDIO_ENV"));
    }

    public void validateDeployment() {
        databaseName();
        snowflakeNode();
        String account = dbUser();
        if (!account.matches("[a-zA-Z0-9_.-]{1,32}")
                || "root".equalsIgnoreCase(account) || "sa".equalsIgnoreCase(account)
                || dbPassword().isBlank()) {
            throw new IllegalArgumentException("Dedicated evaluation database credentials required");
        }
        String readSecret = observationReadSecret();
        if ((production() || !readSecret.isEmpty() || !authTokenSha256().isEmpty())
                && !authTokenSha256().matches("[a-fA-F0-9]{64}")) {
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
        if (!("test".equals(values.get("STUDIO_ENV")) && "studio_eval_test".equals(schema))
                && !("development".equals(values.get("STUDIO_ENV")) && "studio_eval_dev".equals(schema))) {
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
