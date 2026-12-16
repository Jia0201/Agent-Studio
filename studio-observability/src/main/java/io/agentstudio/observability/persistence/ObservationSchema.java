package io.agentstudio.observability.persistence;

import io.agentstudio.observability.config.ObservabilityProperties;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** Shared schema contract for strict startup verification and explicit test bootstrap. */
public final class ObservationSchema {
    private ObservationSchema() {}

    private static final String BASE_COLUMNS_MYSQL = """
            id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
                tenant_id VARCHAR(64) NOT NULL,
                workspace_id VARCHAR(64) NOT NULL,
                create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
                PRIMARY KEY (id)""";

    private static final String MYSQL_ENGINE = "ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin";
    private static final String TEST_DATABASE = "studio_obs_test";
    private static final Pattern TABLE = Pattern.compile("^CREATE TABLE (obs_[a-z0-9_]+) [(]");
    private static final Pattern COLUMN = Pattern.compile("(?m)^\\h*\\x60?([a-z][a-z0-9_]*)\\x60?\\h+[A-Z]");

    /** CLI only. Never create a database, replace a table, or repair a partial bootstrap. */
    public static void initializeEmptyTestDatabase(ObservabilityProperties settings) throws Exception {
        settings.afterPropertiesSet();
        if (!"test".equals(settings.getEnv()) || !TEST_DATABASE.equals(databaseName(settings))) {
            throw new IllegalArgumentException("Initialization requires the dedicated observation test database");
        }
        var options = new Properties();
        options.setProperty("user", settings.getDbUser());
        options.setProperty("password", settings.getDbPassword());
        options.setProperty("connectTimeout", "10000");
        options.setProperty("socketTimeout", "30000");
        try (Connection connection = DriverManager.getConnection(settings.getDbUrl(), options)) {
            requireTarget(connection, settings);
            try (var statement = connection.createStatement()) {
                try (var tables = statement.executeQuery(
                        "SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() LIMIT 1")) {
                    if (tables.next()) throw new IllegalStateException("Initialization requires an empty schema");
                }
                for (String ddl : mysqlStatements()) {
                    statement.execute(ddl);
                }
            }
            verify(connection, settings);
        }
    }

    private static String databaseName(ObservabilityProperties settings) {
        return URI.create(settings.getDbUrl().substring(5)).getPath().substring(1);
    }

    private static void requireTarget(Connection connection, ObservabilityProperties settings) throws Exception {
        var metadata = connection.getMetaData();
        if (!"MySQL".equals(metadata.getDatabaseProductName()) || metadata.getDatabaseMajorVersion() < 8
                || !databaseName(settings).equals(connection.getCatalog())) {
            throw new IllegalStateException("Expected the configured MySQL 8+ observation schema");
        }
    }

    static void verify(Connection connection, ObservabilityProperties settings) throws Exception {
        requireTarget(connection, settings);
        // One catalog read for all shards. A view or a table using a different engine cannot pass.
        Map<String, Set<String>> columns = new HashMap<>();
        String query = """
                SELECT c.table_name,c.column_name
                  FROM information_schema.columns c
                  JOIN information_schema.tables t ON t.table_schema=c.table_schema AND t.table_name=c.table_name
                 WHERE c.table_schema=DATABASE() AND t.table_type='BASE TABLE' AND t.engine='InnoDB'
                """;
        try (var statement = connection.createStatement(); var rows = statement.executeQuery(query)) {
            while (rows.next()) {
                columns.computeIfAbsent(rows.getString(1), ignored -> new HashSet<>()).add(rows.getString(2));
            }
        }
        verifyColumns(columns);
    }

    static void verifyColumns(Map<String, Set<String>> columns) throws IOException {
        for (String ddl : mysqlStatements()) {
            var name = TABLE.matcher(ddl);
            if (!name.find()) throw new IllegalStateException("Invalid observation DDL");
            var actual = columns.get(name.group(1));
            if (actual == null) throw new IllegalStateException("Missing observation table");
            var column = COLUMN.matcher(ddl);
            int checked = 0;
            while (column.find()) {
                if (!actual.contains(column.group(1))) throw new IllegalStateException("Missing observation column");
                checked++;
            }
            if (checked == 0) throw new IllegalStateException("Invalid observation column list");
        }
    }

    static List<String> mysqlStatements() throws IOException {
        List<String> statements = new ArrayList<>();
        String detail = loadResource("db/obs/detail.sql");
        appendStatements(statements, loadResource("db/obs/core.sql"));
        appendStatements(statements, loadResource("db/obs/alerts.sql"));
        for (String table : DetailSharding.DETAIL_TABLES) {
            appendStatements(statements, detail.replace("{table}", table));
        }
        return statements;
    }

    private static void appendStatements(List<String> target, String template) {
        String script = template.replace("{base}", BASE_COLUMNS_MYSQL).replace("{engine}", MYSQL_ENGINE)
                .replace("CREATE TABLE IF NOT EXISTS ", "CREATE TABLE ");
        for (String sql : script.split(";")) {
            if (!sql.isBlank()) target.add(sql.trim());
        }
    }

    private static String loadResource(String path) throws IOException {
        try (InputStream is = ObservabilityOrmConfig.class.getClassLoader().getResourceAsStream(path)) {
            if (is == null) {
                throw new IOException("Missing SQL resource: " + path);
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
