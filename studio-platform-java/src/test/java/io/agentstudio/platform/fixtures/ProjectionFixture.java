package io.agentstudio.platform.fixtures;

import org.h2.api.Trigger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** H2 adaptation of the platform DDL, never loaded by the application or the migration tool. */
public final class ProjectionFixture {
    private static final String PREFIX = "CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW ";
    private static final List<String> STATEMENTS = statements();

    private ProjectionFixture() {}

    private static List<String> statements() {
        var result = new ArrayList<String>();
        for (String file : List.of("schema", "organization", "values", "model-attempt",
                "resource-details", "compiled", "agent-builder", "user-model-defaults",
                "model-gateway", "experience", "experience-preview", "grants")) {
            try (var in = ProjectionFixture.class.getResourceAsStream("/db/platform/" + file + ".sql")) {
                String ddl = new String(Objects.requireNonNull(in, file).readAllBytes(), StandardCharsets.UTF_8);
                for (String sql : ddl.replaceAll("(?m)^--.*$", "").split(";"))
                    if (!sql.isBlank()) result.add(sql.trim());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return List.copyOf(result);
    }

    public static void install(Connection c) throws SQLException {
        try (var st = c.createStatement()) {
            for (String sql : STATEMENTS) {
                if (sql.startsWith("CREATE TABLE ")) {
                    String table = sql.split(" ")[2];
                    // H2 index and constraint names are schema-wide. Keep the UNIQUE keys.
                    sql = sql.split(" ENGINE=")[0].replace("CONSTRAINT pk_id ", "")
                            .replace("LONGTEXT", "VARCHAR").replace("MEDIUMTEXT", "VARCHAR").replace(" TEXT ", " VARCHAR ")
                            .replaceAll("KEY (uk_|idx_)", "KEY " + table + "_$1")
                            // H2 IN constant sets retain the DDL connection's comparator after close.
                            .replace("execution_mode IN ('react','plan')",
                                    "CASE execution_mode WHEN 'react' THEN TRUE WHEN 'plan' THEN TRUE ELSE FALSE END")
                            .replace("collaboration_mode IN ('single','supervisor','teams')",
                                    "CASE collaboration_mode WHEN 'single' THEN TRUE WHEN 'supervisor' THEN TRUE"
                                            + " WHEN 'teams' THEN TRUE ELSE FALSE END")
                            .replace("(IF(is_deleted=0,role_name,NULL)) STORED",
                                    "(CASE WHEN NOT is_deleted THEN role_name ELSE NULL END)");
                    // H2 supports ON DUPLICATE KEY UPDATE only against concrete tables.
                    if (upsert(table))
                        sql = sql.replaceFirst("CREATE TABLE " + table, "CREATE TABLE " + table + "_view")
                                .replaceAll("\\bid\\b", "studio_row_id")
                                .replace("response_root_id", "response_json");
                    st.execute(sql);
                } else if (sql.startsWith(PREFIX)) {
                    String view = sql.substring(PREFIX.length()).split(" ")[0];
                    if (upsert(view)) continue;
                    st.execute(sql.replace(PREFIX, "CREATE VIEW "));
                    st.execute("CREATE TRIGGER write_" + view
                            + " INSTEAD OF INSERT, UPDATE, DELETE ON " + view
                            + " FOR EACH ROW CALL \"" + WriteView.class.getName() + "\"");
                } else st.execute(sql);
            }
        }
    }

    private static boolean upsert(String table) {
        return table.startsWith("studio_builder_") || table.startsWith("studio_user_model_default");
    }

    /** MySQL MERGE views are writable. Adapt H2 using only the columns in their real SELECTs. */
    public static final class WriteView implements Trigger {
        private String table;
        private List<String> columns;

        @Override
        public void init(Connection c, String schema, String name, String view, boolean before, int type) {
            String projection = view.toLowerCase(Locale.ROOT);
            table = projection.substring(0, projection.length() - "_view".length());
            String sql = STATEMENTS.stream().filter(s -> s.startsWith(PREFIX + projection + " AS"))
                    .findFirst().orElseThrow();
            columns = Arrays.stream(sql.substring(sql.indexOf("SELECT ") + 7, sql.indexOf("FROM ")).trim().split(", "))
                    .map(item -> item.split(" AS ")[0].replace("u.", "")).toList();
        }

        @Override
        public void fire(Connection c, Object[] oldRow, Object[] newRow) throws SQLException {
            var names = new ArrayList<String>();
            var values = new ArrayList<>();
            if (newRow != null) {
                for (int i = 0; i < newRow.length; i++) {
                    if (Objects.equals(oldRow == null ? null : oldRow[i], newRow[i])) continue;
                    String column = columns.get(i);
                    if (column.contains(".")) throw new SQLException("Non-writable join column " + column);
                    names.add(column);
                    values.add(newRow[i]);
                }
            }
            String sql;
            if (oldRow == null) {
                sql = "INSERT INTO " + table + " (" + String.join(",", names) + ") VALUES ("
                        + String.join(",", Collections.nCopies(names.size(), "?")) + ")";
            } else {
                if (newRow != null && names.isEmpty()) return;
                sql = newRow == null ? "DELETE FROM " + table
                        : "UPDATE " + table + " SET " + String.join("=?,", names) + "=?";
                sql += " WHERE id=?";
                values.add(oldRow[0]);
            }
            try (var st = c.prepareStatement(sql)) {
                for (int i = 0; i < values.size(); i++) st.setObject(i + 1, values.get(i));
                if (st.executeUpdate() != 1) throw new SQLException("Unexpected projection row count");
            }
        }
    }
}
