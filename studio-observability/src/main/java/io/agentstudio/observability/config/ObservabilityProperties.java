package io.agentstudio.observability.config;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Spring Boot bound configuration for studio-observability.
 * All defaults live in application.yaml; no direct System.getenv() calls in Java code.
 */
@ConfigurationProperties(prefix = "studio.obs")
public class ObservabilityProperties implements org.springframework.beans.factory.InitializingBean {
    private String env = "development";
    private String backend = "mysql";
    private String mysqlTls = "verify";
    private int nodeId = 0;
    private String dbUrl = "";
    private String mysqlHost = "";
    private String mysqlPort = "3306";
    private String mysqlDatabase = "";
    private String dbUser = "";
    private String dbPassword = "";
    private boolean autoInitSchema = false;
    private boolean verifySchema = true;
    private boolean captureContent = false;
    private boolean redactPii = true;
    private int maxPayloadChars = 16000;
    private int maxRequestBytes = 4 * 1024 * 1024;
    private String principalsFile = "";
    private String proxySecret = "";
    private String turnSecret = "";
    private String ingestTokenSha256 = "";
    private String ingestTokenTenant = "local";
    private String ingestTokenWorkspace = "local";
    private String ingestTokenPermissions = "ingest,read";
    private double latencyThresholdMs = 15000.0;
    private int tokenSpikeThreshold = 25000;
    private double costSpikeUsd = 0.5;
    private int toolLoopThreshold = 3;
    private int maxDepthThreshold = 12;
    private Db db = new Db();

    public static final class Db {
        private int poolSize = 16;
        private int minIdle = 0;
        private long connectionTimeoutMs = 10_000L;
        private long validationTimeoutMs = 5_000L;
        private long idleTimeoutMs = 600_000L;
        private long maxLifetimeMs = 1_800_000L;
        private long initializationFailTimeoutMs = 10_000L;
        private long leakDetectionThresholdMs = 60_000L;
        private int statementTimeoutSeconds = 15;
        private long maxPageSize = 500L;
        private int insertBatch = 128;
        private int maxSearchScan = 2_000;

        public void validate() {
            if (poolSize < 1 || poolSize > 64) {
                throw new IllegalArgumentException("studio.obs.db.pool-size out of bounds");
            }
            if (minIdle < 0 || minIdle > poolSize) {
                throw new IllegalArgumentException("studio.obs.db.min-idle out of bounds");
            }
            if (connectionTimeoutMs < 250L || connectionTimeoutMs > 300_000L) {
                throw new IllegalArgumentException("studio.obs.db.connection-timeout-ms out of bounds");
            }
            if (validationTimeoutMs < 250L || validationTimeoutMs > connectionTimeoutMs) {
                throw new IllegalArgumentException("studio.obs.db.validation-timeout-ms out of bounds");
            }
            if (idleTimeoutMs < 10_000L || idleTimeoutMs > 1_799_000L) {
                throw new IllegalArgumentException("studio.obs.db.idle-timeout-ms out of bounds");
            }
            if (maxLifetimeMs < 30_000L || maxLifetimeMs > 3_600_000L) {
                throw new IllegalArgumentException("studio.obs.db.max-lifetime-ms out of bounds");
            }
            if (initializationFailTimeoutMs < -1L || initializationFailTimeoutMs > 300_000L) {
                throw new IllegalArgumentException("studio.obs.db.initialization-fail-timeout-ms out of bounds");
            }
            if (leakDetectionThresholdMs != 0L
                    && (leakDetectionThresholdMs < 2_000L || leakDetectionThresholdMs > 600_000L)) {
                throw new IllegalArgumentException("studio.obs.db.leak-detection-threshold-ms out of bounds");
            }
            if (statementTimeoutSeconds < 1 || statementTimeoutSeconds > 3600) {
                throw new IllegalArgumentException("studio.obs.db.statement-timeout-seconds out of bounds");
            }
            if (maxPageSize < 1L || maxPageSize > 500L) {
                throw new IllegalArgumentException("studio.obs.db.max-page-size out of bounds");
            }
            if (insertBatch < 1 || insertBatch > 1024) {
                throw new IllegalArgumentException("studio.obs.db.insert-batch out of bounds");
            }
            if (maxSearchScan < 100 || maxSearchScan > 20_000) {
                throw new IllegalArgumentException("studio.obs.db.max-search-scan out of bounds");
            }
        }

        public int getPoolSize() { return poolSize; }
        public void setPoolSize(int poolSize) { this.poolSize = poolSize; }
        public int getMinIdle() { return minIdle; }
        public void setMinIdle(int minIdle) { this.minIdle = minIdle; }
        public long getConnectionTimeoutMs() { return connectionTimeoutMs; }
        public void setConnectionTimeoutMs(long connectionTimeoutMs) { this.connectionTimeoutMs = connectionTimeoutMs; }
        public long getValidationTimeoutMs() { return validationTimeoutMs; }
        public void setValidationTimeoutMs(long validationTimeoutMs) { this.validationTimeoutMs = validationTimeoutMs; }
        public long getIdleTimeoutMs() { return idleTimeoutMs; }
        public void setIdleTimeoutMs(long idleTimeoutMs) { this.idleTimeoutMs = idleTimeoutMs; }
        public long getMaxLifetimeMs() { return maxLifetimeMs; }
        public void setMaxLifetimeMs(long maxLifetimeMs) { this.maxLifetimeMs = maxLifetimeMs; }
        public long getInitializationFailTimeoutMs() { return initializationFailTimeoutMs; }
        public void setInitializationFailTimeoutMs(long initializationFailTimeoutMs) { this.initializationFailTimeoutMs = initializationFailTimeoutMs; }
        public long getLeakDetectionThresholdMs() { return leakDetectionThresholdMs; }
        public void setLeakDetectionThresholdMs(long leakDetectionThresholdMs) { this.leakDetectionThresholdMs = leakDetectionThresholdMs; }
        public int getStatementTimeoutSeconds() { return statementTimeoutSeconds; }
        public void setStatementTimeoutSeconds(int statementTimeoutSeconds) { this.statementTimeoutSeconds = statementTimeoutSeconds; }
        public long getMaxPageSize() { return maxPageSize; }
        public void setMaxPageSize(long maxPageSize) { this.maxPageSize = maxPageSize; }
        public int getInsertBatch() { return insertBatch; }
        public void setInsertBatch(int insertBatch) { this.insertBatch = insertBatch; }
        public int getMaxSearchScan() { return maxSearchScan; }
        public void setMaxSearchScan(int maxSearchScan) { this.maxSearchScan = maxSearchScan; }
    }

    @Override
    public void afterPropertiesSet() {
        if (!isProduction() && !"development".equals(env) && !"test".equals(env)) {
            throw new IllegalArgumentException("Invalid observability environment");
        }
        if (nodeId < 1 || nodeId > 1023) {
            throw new IllegalArgumentException("STUDIO_OBS_NODE_ID must be 1..1023");
        }
        db.validate();
        String resolvedUrl = getDbUrl();
        if (!"mysql".equals(backend)
                || !"verify".equals(mysqlTls)
                || dbUser == null || !dbUser.matches("[a-zA-Z0-9_.-]{1,32}")
                || "root".equalsIgnoreCase(dbUser) || "sa".equalsIgnoreCase(dbUser)
                || dbPassword == null || dbPassword.isBlank() || autoInitSchema || !verifySchema
                || !redactPii || !verifiedDatabase(resolvedUrl, isProduction())) {
            throw new IllegalArgumentException("Observability requires dedicated TLS MySQL settings "
                    + "(STUDIO_OBS_DB_URL, STUDIO_OBS_DB_USER, STUDIO_OBS_DB_PASSWORD), "
                    + "schema verification and redaction. Automatic DDL is disabled.");
        }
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
        String url = getDbUrl();
        return url != null && url.toLowerCase().startsWith("jdbc:mysql:");
    }

    public String getDbUrl() {
        if (dbUrl != null && !dbUrl.isBlank()) {
            return dbUrl.trim();
        }
        if (mysqlHost != null && !mysqlHost.isBlank() && mysqlDatabase != null && !mysqlDatabase.isBlank()) {
            String port = (mysqlPort == null || mysqlPort.isBlank()) ? "3306" : mysqlPort.trim();
            return "jdbc:mysql://" + mysqlHost.trim() + ":" + port + "/" + mysqlDatabase.trim()
                    + "?useUnicode=true&characterEncoding=UTF-8&serverTimezone=UTC&sslMode=VERIFY_IDENTITY";
        }
        return "";
    }

    public Set<String> parsedIngestTokenPermissions() {
        Set<String> perms = new LinkedHashSet<>();
        if (ingestTokenPermissions != null) {
            Arrays.stream(ingestTokenPermissions.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(perms::add);
        }
        if (perms.isEmpty()) {
            perms.add("ingest");
        }
        return Set.copyOf(perms);
    }

    public String getEnv() { return env; }
    public void setEnv(String env) { this.env = env == null ? "" : env.trim(); }
    public String getBackend() { return backend; }
    public void setBackend(String backend) { this.backend = backend == null ? "" : backend.trim(); }
    public String getMysqlTls() { return mysqlTls; }
    public void setMysqlTls(String mysqlTls) { this.mysqlTls = mysqlTls == null ? "" : mysqlTls.trim(); }
    public int getNodeId() { return nodeId; }
    public void setNodeId(int nodeId) { this.nodeId = nodeId; }
    public void setDbUrl(String dbUrl) { this.dbUrl = dbUrl == null ? "" : dbUrl.trim(); }
    public String getMysqlHost() { return mysqlHost; }
    public void setMysqlHost(String mysqlHost) { this.mysqlHost = mysqlHost == null ? "" : mysqlHost.trim(); }
    public String getMysqlPort() { return mysqlPort; }
    public void setMysqlPort(String mysqlPort) { this.mysqlPort = mysqlPort == null ? "3306" : mysqlPort.trim(); }
    public String getMysqlDatabase() { return mysqlDatabase; }
    public void setMysqlDatabase(String mysqlDatabase) { this.mysqlDatabase = mysqlDatabase == null ? "" : mysqlDatabase.trim(); }
    public String getDbUser() { return dbUser; }
    public void setDbUser(String dbUser) { this.dbUser = dbUser == null ? "" : dbUser.trim(); }
    public String getDbPassword() { return dbPassword; }
    public void setDbPassword(String dbPassword) { this.dbPassword = dbPassword == null ? "" : dbPassword; }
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
    public void setPrincipalsFile(String principalsFile) { this.principalsFile = principalsFile == null ? "" : principalsFile.trim(); }
    public String getProxySecret() { return proxySecret; }
    public void setProxySecret(String proxySecret) { this.proxySecret = proxySecret == null ? "" : proxySecret; }
    public String getTurnSecret() { return turnSecret; }
    public void setTurnSecret(String turnSecret) { this.turnSecret = turnSecret == null ? "" : turnSecret.strip(); }
    public String getIngestTokenSha256() { return ingestTokenSha256; }
    public void setIngestTokenSha256(String ingestTokenSha256) { this.ingestTokenSha256 = ingestTokenSha256 == null ? "" : ingestTokenSha256.trim(); }
    public String getIngestTokenTenant() { return ingestTokenTenant; }
    public void setIngestTokenTenant(String ingestTokenTenant) { this.ingestTokenTenant = ingestTokenTenant == null ? "local" : ingestTokenTenant.trim(); }
    public String getIngestTokenWorkspace() { return ingestTokenWorkspace; }
    public void setIngestTokenWorkspace(String ingestTokenWorkspace) { this.ingestTokenWorkspace = ingestTokenWorkspace == null ? "local" : ingestTokenWorkspace.trim(); }
    public String getIngestTokenPermissions() { return ingestTokenPermissions; }
    public void setIngestTokenPermissions(String ingestTokenPermissions) { this.ingestTokenPermissions = ingestTokenPermissions == null ? "ingest" : ingestTokenPermissions.trim(); }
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
    public Db getDb() { return db; }
    public void setDb(Db db) { this.db = db == null ? new Db() : db; }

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
