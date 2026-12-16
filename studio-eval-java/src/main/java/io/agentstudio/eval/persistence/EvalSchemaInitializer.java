package io.agentstudio.eval.persistence;

import com.zaxxer.hikari.HikariDataSource;

import io.agentstudio.eval.config.EvalProperties;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

/** Normal startup verifies existing tables. Schema creation is a separate offline command. */
public final class EvalSchemaInitializer {

    public static final List<String> REQUIRED_TABLES =
            List.of(
                    "studio_eval_suite",
                    "studio_eval_suite_version",
                    "studio_eval_experiment",
                    "studio_eval_human_review",
                    "studio_eval_idempotency",
                    "studio_eval_skill_suite",
                    "studio_eval_skill_run",
                    "studio_eval_value_node");

    private EvalSchemaInitializer() {}

    public static HikariDataSource openDatabase(EvalProperties properties) throws SQLException {
        var pool = new HikariDataSource(properties.hikariConfig());
        try (Connection connection = pool.getConnection()) {
            DatabaseMetaData meta = connection.getMetaData();
            if (!"MySQL".equals(meta.getDatabaseProductName()) || meta.getDatabaseMajorVersion() < 8
                    || !properties.databaseName().equals(connection.getCatalog())) {
                throw new IllegalStateException("Expected the configured MySQL 8 evaluation database");
            }
            return pool;
        } catch (SQLException | RuntimeException failure) {
            pool.close();
            throw failure;
        }
    }

    public static void initializeEmpty(EvalProperties properties) throws Exception {
        properties.validateInitialization();
        try (var pool = openDatabase(properties)) {
            applyScript(pool, "db/eval-mysql.sql", true);
            verifyTables(pool);
        }
    }

    public static void applyScript(DataSource dataSource, String resourcePath) throws Exception {
        applyScript(dataSource, resourcePath, false);
    }

    static void applyScript(DataSource dataSource, String resourcePath, boolean requireEmpty) throws Exception {
        String sql;
        try (InputStream in =
                EvalSchemaInitializer.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Missing schema resource: " + resourcePath);
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder cleaned = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) continue;
            cleaned.append(line).append('\n');
        }
        String[] statements = cleaned.toString().split(";");
        try (Connection conn = dataSource.getConnection();
                Statement st = conn.createStatement()) {
            // MySQL DDL implicitly commits. Inspect every existing evaluation table before any DDL.
            if (requireEmpty) {
                try (var tables = conn.getMetaData().getTables(conn.getCatalog(), conn.getSchema(), "%", null)) {
                    if (tables.next()) {
                        throw new IllegalStateException("Evaluation initialization requires an empty database");
                    }
                }
            } else {
                checkSchema(conn, true);
            }
            for (String raw : statements) {
                String stmt = raw.trim();
                if (stmt.isEmpty()) continue;
                st.execute(requireEmpty ? stmt.replaceFirst("^CREATE TABLE IF NOT EXISTS ", "CREATE TABLE ") : stmt);
            }
        }
    }

    public static void verifyTables(DataSource dataSource) throws Exception {
        try (Connection conn = dataSource.getConnection()) {
            checkSchema(conn, false);
        }
    }

    private static void checkSchema(Connection conn, boolean allowMissing) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String schema = conn.getSchema();
        Map<String, String> names = new HashMap<>();
        try (ResultSet tables =
                meta.getTables(conn.getCatalog(), schema, "%", new String[] {"TABLE"})) {
            while (tables.next()) {
                String actual = tables.getString("TABLE_NAME");
                if (actual != null) names.put(actual.toLowerCase(Locale.ROOT), actual);
            }
        }
        for (String table : REQUIRED_TABLES) {
            String actual = names.get(table);
            if (actual == null) {
                if (allowMissing) continue;
                throw new IllegalStateException("Missing evaluation table: " + table);
            }
            Map<String, Integer> columns = new HashMap<>();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), schema, actual, "%")) {
                while (rs.next()) {
                    if (actual.equals(rs.getString("TABLE_NAME")))
                        columns.put(
                                rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                                rs.getInt("DATA_TYPE"));
                }
            }
            if (columns.containsKey("body_json") || columns.containsKey("response_json"))
                throw new IllegalStateException(
                        "Legacy evaluation schema detected. Migrate an offline copy to a new"
                            + " database before switching.");
            boolean valid =
                    columns.keySet().containsAll(Set.of("id", "tenant_id", "space_id"))
                            && switch (table) {
                                case "studio_eval_human_review" -> true;
                                case "studio_eval_value_node" ->
                                        columns.keySet()
                                                .containsAll(
                                                        Set.of(
                                                                "root_id",
                                                                "parent_id",
                                                                "position_no",
                                                                "field_name",
                                                                "value_type",
                                                                "child_count",
                                                                "integer_value",
                                                                "text_value",
                                                                "previous_root_id"));
                                case "studio_eval_idempotency" ->
                                        columns.getOrDefault("response_root_id", 0) == Types.BIGINT;
                                default -> columns.getOrDefault("body_root_id", 0) == Types.BIGINT;
                            };
            if (!valid) throw new IllegalStateException("Incompatible evaluation table: " + table);
        }
    }
}
