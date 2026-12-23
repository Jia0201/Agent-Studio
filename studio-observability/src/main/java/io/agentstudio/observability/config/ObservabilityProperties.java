package io.agentstudio.observability.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "studio.obs")
public class ObservabilityProperties implements org.springframework.beans.factory.InitializingBean {
    private String env = readEnv("STUDIO_ENV", "development");
    private int nodeId = readInt("STUDIO_OBS_NODE_ID", 0);
    private String dbUrl = readDbUrl();
    private String dbUser = readEnv("STUDIO_OBS_DB_USER", readEnv("STUDIO_OBS_MYSQL_USER", ""));
    private String dbPassword = readEnv("STUDIO_OBS_DB_PASSWORD", readEnv("STUDIO_OBS_MYSQL_PASSWORD", ""));
    private boolean autoInitSchema = readBool("STUDIO_OBS_AUTO_INIT_SCHEMA", false);
    private boolean verifySchema = readBool("STUDIO_OBS_VERIFY_SCHEMA", true);
    private boolean captureContent = readBool("STUDIO_OBS_CAPTURE_CONTENT", false);
    private boolean redactPii = readBool("STUDIO_OBS_REDACT_PII", true);
    private int maxPayloadChars = readInt("STUDIO_OBS_MAX_PAYLOAD_CHARS", 16000);
    private int maxRequestBytes = readInt("STUDIO_OBS_MAX_REQUEST_BYTES", 4 * 1024 * 1024);
    private String principalsFile = readEnv("STUDIO_OBS_PRINCIPALS_FILE", "");
    private String proxySecret = readEnv("STUDIO_OBS_PROXY_SECRET", "");
    private String turnSecret = readEnv("STUDIO_OBS_TURN_SECRET", "");
    private String ingestTokenSha256 = readEnv("STUDIO_OBS_INGEST_TOKEN_SHA256", "");
    private double latencyThresholdMs = readDouble("STUDIO_OBS_LATENCY_THRESHOLD_MS", 15000.0);
    private int tokenSpikeThreshold = readInt("STUDIO_OBS_TOKEN_SPIKE_THRESHOLD", 25000);
    private double costSpikeUsd = readDouble("STUDIO_OBS_COST_SPIKE_USD", 0.5);
    private int toolLoopThreshold = readInt("STUDIO_OBS_TOOL_LOOP_THRESHOLD", 3);
    private int maxDepthThreshold = readInt("STUDIO_OBS_MAX_DEPTH_THRESHOLD", 12);

    private static String readDbUrl() {
        String explicit = readEnv("STUDIO_OBS_DB_URL", "");
        if (!explicit.isEmpty()) {
            return explicit;
        }
        String host = readEnv("STUDIO_OBS_MYSQL_HOST", "");
        String database = readEnv("STUDIO_OBS_MYSQL_DATABASE", "");
        if (!host.isEmpty() && !database.isEmpty()) {
            String port = readEnv("STUDIO_OBS_MYSQL_PORT", "3306");
            return "jdbc:mysql://" + host + ":" + port + "/" + database
                    + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&sslMode=VERIFY_IDENTITY";
        }
        return "";
    }

    private static String readEnv(String key, String fallback) {
        String value = System.getenv(key);
        return (value == null || value.isBlank()) ? fallback : value.trim();
    }

    private static boolean readBool(String key, boolean fallback) {
        String raw = System.getenv(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String normalized = raw.trim().toLowerCase();
        return "1".equals(normalized) || "true".equals(normalized) || "yes".equals(normalized);
    }

    private static int readInt(String key, int fallback) {
        String raw = System.getenv(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double readDouble(String key, double fallback) {
        String raw = System.getenv(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    @Override
    public void afterPropertiesSet() {
        if (!isProduction() && (!"development".equals(env) && !"test".equals(env)
                || "production".equalsIgnoreCase(System.getenv("STUDIO_ENV"))))
            throw new IllegalArgumentException("Invalid observability environment");
        if (nodeId < 1 || nodeId > 1023)
            throw new IllegalArgumentException("STUDIO_OBS_NODE_ID must be 1..1023");
        if (!"mysql".equals(readEnv("STUDIO_OBS_BACKEND", "mysql"))
                || !"verify".equals(readEnv("STUDIO_OBS_MYSQL_TLS", "verify"))
                || dbUser == null || !dbUser.matches("[a-zA-Z0-9_.-]{1,32}")
                || "root".equalsIgnoreCase(dbUser) || "sa".equalsIgnoreCase(dbUser)
                || dbPassword == null || dbPassword.isBlank() || autoInitSchema || !verifySchema
                || !redactPii || !verifiedDatabase(dbUrl, isProduction()))
            throw new IllegalArgumentException("Observability requires dedicated TLS MySQL settings "
                    + "(STUDIO_OBS_DB_URL, STUDIO_OBS_DB_USER, STUDIO_OBS_DB_PASSWORD), "
                    + "schema verification and redaction. Automatic DDL is disabled.");
    }

    private static boolean verifiedDatabase(String url, boolean production) {
        if (url == null || !url.startsWith("jdbc:mysql://")) return false;
        try {
            var uri = java.net.URI.create(url.substring(5));
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().matches("/studio_obs_[A-Za-z0-9_]{1,53}")
                    || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawQuery() == null) return false;
            var options = new java.util.HashSet<String>();
            for (String option : uri.getRawQuery().split("&", -1)) {
                if (!option.matches("sslMode=VERIFY_IDENTITY|useUnicode=true|characterEncoding=UTF-8"
                        + "|(?:connectionTimeZone|serverTimezone)=[A-Za-z_/]+|(?:connectTimeout|socketTimeout)=[0-9]+")
                        && (production || !"sslMode=REQUIRED".equals(option))) return false;
                if (!options.add(option.substring(0, option.indexOf('=')))) return false;
            }
            return options.contains("sslMode");
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public boolean isProduction() {
        return "production".equalsIgnoreCase(env);
    }

    public boolean isMysql() {
        return dbUrl != null && dbUrl.toLowerCase().startsWith("jdbc:mysql:");
    }

    public String getEnv() { return env; }
    public void setEnv(String env) { this.env = env; }
    public int getNodeId() { return nodeId; }
    public void setNodeId(int nodeId) { this.nodeId = nodeId; }
    public String getDbUrl() { return dbUrl; }
    public void setDbUrl(String dbUrl) { this.dbUrl = dbUrl; }
    public String getDbUser() { return dbUser; }
    public void setDbUser(String dbUser) { this.dbUser = dbUser; }
    public String getDbPassword() { return dbPassword; }
    public void setDbPassword(String dbPassword) { this.dbPassword = dbPassword; }
    public boolean isAutoInitSchema() { return autoInitSchema; }
    public void setAutoInitSchema(boolean autoInitSchema) { this.autoInitSchema = autoInitSchema; }
    public boolean isVerifySchema() { return verifySchema; }
    public void setVerifySchema(boolean verifySchema) { this.verifySchema = verifySchema; }
    public boolean isCaptureContent() { return captureContent; }
    public void setCaptureContent(boolean captureContent) { this.captureContent = captureContent; }
    public boolean isRedactPii() { return redactPii; }
    public void setRedactPii(boolean redactPii) { this.redactPii = redactPii; }
    public int getMaxPayloadChars() { return maxPayloadChars; }
    public void setMaxPayloadChars(int maxPayloadChars) { this.maxPayloadChars = maxPayloadChars; }
    public int getMaxRequestBytes() { return maxRequestBytes; }
    public void setMaxRequestBytes(int maxRequestBytes) { this.maxRequestBytes = maxRequestBytes; }
    public String getPrincipalsFile() { return principalsFile; }
    public void setPrincipalsFile(String principalsFile) { this.principalsFile = principalsFile; }
    public String getProxySecret() { return proxySecret; }
    public void setProxySecret(String proxySecret) { this.proxySecret = proxySecret; }
    public String getTurnSecret() { return turnSecret; }
    public void setTurnSecret(String turnSecret) { this.turnSecret = turnSecret == null ? "" : turnSecret.strip(); }
    public String getIngestTokenSha256() { return ingestTokenSha256; }
    public void setIngestTokenSha256(String ingestTokenSha256) { this.ingestTokenSha256 = ingestTokenSha256; }
    public double getLatencyThresholdMs() { return latencyThresholdMs; }
    public void setLatencyThresholdMs(double latencyThresholdMs) { this.latencyThresholdMs = latencyThresholdMs; }
    public int getTokenSpikeThreshold() { return tokenSpikeThreshold; }
    public void setTokenSpikeThreshold(int tokenSpikeThreshold) { this.tokenSpikeThreshold = tokenSpikeThreshold; }
    public double getCostSpikeUsd() { return costSpikeUsd; }
    public void setCostSpikeUsd(double costSpikeUsd) { this.costSpikeUsd = costSpikeUsd; }
    public int getToolLoopThreshold() { return toolLoopThreshold; }
    public void setToolLoopThreshold(int toolLoopThreshold) { this.toolLoopThreshold = toolLoopThreshold; }
    public int getMaxDepthThreshold() { return maxDepthThreshold; }
    public void setMaxDepthThreshold(int maxDepthThreshold) { this.maxDepthThreshold = maxDepthThreshold; }

    @Override
    public String toString() {
        // Never expose credentials, passwords, or signing secrets in logs or diagnostics.
        return "ObservabilityProperties{env=" + env
                + ", nodeId=" + nodeId
                + ", mysql=" + isMysql()
                + ", captureContent=" + captureContent
                + ", redactPii=" + redactPii
                + ", principalsConfigured=" + (!principalsFile.isBlank() || !ingestTokenSha256.isBlank())
                + ", proxySecretConfigured=" + !proxySecret.isBlank()
                + "}";
    }
}
