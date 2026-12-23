package io.agentstudio.platform.config;

import com.zaxxer.hikari.HikariConfig;

import io.agentstudio.platform.persistence.DirectMysqlSocketFactory;

import java.util.Map;

public final class DatabaseConfiguration {
    private DatabaseConfiguration() {}

    public static HikariConfig from(Map<String, String> env) throws java.net.SocketException {
        DeploymentSecurity.database(env);
        var config = new HikariConfig();
        config.setJdbcUrl(required(env, "STUDIO_MYSQL_URL"));
        config.setUsername(required(env, "STUDIO_MYSQL_USER"));
        config.setPassword(required(env, "STUDIO_MYSQL_PASSWORD"));
        config.addDataSourceProperty("useLocalSessionState", "true");
        config.addDataSourceProperty("elideSetAutoCommits", "true");
        config.addDataSourceProperty("rewriteBatchedStatements", "true");
        String compression = env.get("STUDIO_MYSQL_WIRE_COMPRESSION");
        if (compression == null) compression = PackagedDefaults.value("STUDIO_MYSQL_WIRE_COMPRESSION");
        if ("true".equals(compression)) config.addDataSourceProperty("useCompression", "true");
        else if (!"false".equals(compression))
            throw new IllegalArgumentException("STUDIO_MYSQL_WIRE_COMPRESSION must be true or false");
        String networkInterface = env.get("STUDIO_MYSQL_NETWORK_INTERFACE");
        if (networkInterface != null && !networkInterface.isBlank()) {
            var network = java.net.NetworkInterface.getByName(networkInterface);
            if (network == null || !network.isUp())
                throw new IllegalStateException(
                        "Configured MySQL network interface is unavailable");
            var address =
                    network.inetAddresses()
                            .filter(java.net.Inet4Address.class::isInstance)
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new IllegalStateException(
                                                    "Configured MySQL network interface has no IPv4"
                                                            + " address"));
            config.addDataSourceProperty("socketFactory", DirectMysqlSocketFactory.class.getName());
            config.addDataSourceProperty("localSocketAddress", address.getHostAddress());
        }
        int maximum = number(env, "STUDIO_MYSQL_POOL_MAX", 1, 1024);
        config.setMaximumPoolSize(maximum);
        config.setMinimumIdle(number(env, "STUDIO_MYSQL_POOL_MIN_IDLE", 0, maximum));
        int timeout = number(env, "STUDIO_MYSQL_POOL_TIMEOUT_MS", 251, 600000);
        int validation = number(env, "STUDIO_MYSQL_POOL_VALIDATION_TIMEOUT_MS", 250, 600000);
        config.setConnectionTimeout(timeout);
        config.setValidationTimeout(Math.min(timeout - 1, validation));
        config.setInitializationFailTimeout(
                number(env, "STUDIO_MYSQL_POOL_INITIALIZATION_FAIL_TIMEOUT_MS", 1, 600000));
        String poolName = env.get("STUDIO_MYSQL_POOL_NAME");
        if (poolName == null || poolName.isBlank()) poolName = PackagedDefaults.value("STUDIO_MYSQL_POOL_NAME");
        config.setPoolName(poolName);
        if (!config.getJdbcUrl().startsWith("jdbc:mysql:"))
            throw new IllegalArgumentException("Platform requires MySQL");
        return config;
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static int number(Map<String, String> env, String key, int min, int max) {
        String raw = env.get(key);
        if (raw == null) raw = PackagedDefaults.value(key);
        try {
            int n = Integer.parseInt(raw);
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {
            // Report only the configuration key and allowed range.
        }
        throw new IllegalArgumentException(
                "Invalid " + key + " (expected " + min + " to " + max + ")");
    }
}
