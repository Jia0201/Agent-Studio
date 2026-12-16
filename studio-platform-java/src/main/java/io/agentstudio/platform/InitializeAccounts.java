package io.agentstudio.platform;

import com.zaxxer.hikari.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Explicit isolated-test initializer. Never invoked by ordinary service startup. */
public final class InitializeAccounts {
    public static void main(String[] args) throws Exception {
        if (args.length != 1)
            throw new IllegalArgumentException("Isolated state directory required");
        Path state = Path.of(args[0]).toRealPath(), login = state.resolve("workbench-account.json");
        var json = ConfigurationStore.JSON;
        var connection = json.readTree(state.resolve("connections.json").toFile());
        var config = new HikariConfig();
        config.setJdbcUrl(connection.path("mysqlUrl").asText());
        config.setUsername(System.getenv().getOrDefault("STUDIO_TEST_MYSQL_USER", connection.path("mysqlUser").asText()));
        config.setPassword(System.getenv().getOrDefault("STUDIO_TEST_MYSQL_PASSWORD", connection.path("mysqlPassword").asText()));
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        try (var pool = new HikariDataSource(config)) {
            try (var c = pool.getConnection()) {
                if (!"agent_studio_test".equals(c.getCatalog()))
                    throw new IllegalStateException("Refusing non-test database");
            }
            io.agentstudio.platform.persistence.PlatformSchema.check(pool);
            io.agentstudio.platform.persistence.StudioIds.configure(
                    Integer.parseInt(System.getenv("STUDIO_SNOWFLAKE_NODE")));
            Path account = state.resolve("accounts.json");
            if (!Files.exists(account)) {
                Path master = state.resolve("resource-key");
                Files.createFile(master, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")));
                Files.writeString(master, Base64.getEncoder().encodeToString(Passwords.random(32)));
                write(
                        account,
                        Map.of(
                                "origins",
                                List.of("http://127.0.0.1:5180", "http://127.0.0.1:5182"),
                                "secureCookie",
                                false,
                                "testEndpoints",
                                List.of(
                                        "http://127.0.0.1:18107/v1",
                                        "http://127.0.0.1:18106/mcp")));
            }
            if (Files.exists(login))
                throw new IllegalStateException(
                        "Account file already exists; credentials were not changed");
            String phone = "19900000001", password = System.getenv("STUDIO_TEST_BOOTSTRAP_PASSWORD");
            if (password == null || password.isBlank())
                throw new IllegalArgumentException("Provide a private test bootstrap password");
            var ids = new Accounts(new Jdbc(pool), false).bootstrap(phone, password, "测试管理员");
            var saved = new LinkedHashMap<String, Object>(ids);
            saved.put("phone", phone);
            write(login, saved);
            System.out.println(
                    "Test account created; only account identifiers saved. No legacy"
                        + " account data imported.");
        }
    }

    private static void write(Path path, Object value) throws Exception {
        Files.createFile(
                path,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(path, ConfigurationStore.JSON.writeValueAsString(value));
    }
}
