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
        int maximum = number(env, "STUDIO_MYSQL_POOL_MAX", 8, 1, 1024);
        config.setMaximumPoolSize(maximum);
        config.setMinimumIdle(
                number(env, "STUDIO_MYSQL_POOL_MIN_IDLE", 0, 0, maximum));
        int timeout = number(env, "STUDIO_MYSQL_POOL_TIMEOUT_MS", 5000, 251, 600000);
        config.setConnectionTimeout(timeout);
        config.setValidationTimeout(Math.min(timeout - 1, 2000));
        config.setInitializationFailTimeout(5000);
        config.setPoolName("studio-platform");
        if (!config.getJdbcUrl().startsWith("jdbc:mysql:"))
            throw new IllegalArgumentException("Platform requires MySQL");
        return config;
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private static int number(Map<String, String> env, String key, int fallback, int min, int max) {
        String raw = env.get(key);
        if (raw == null) return fallback;
        try {
            int n = Integer.parseInt(raw);
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(
                "Invalid " + key + " (expected " + min + " to " + max + ")");
    }
}
