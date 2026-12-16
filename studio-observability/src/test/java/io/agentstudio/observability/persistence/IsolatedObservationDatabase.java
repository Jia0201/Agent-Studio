package io.agentstudio.observability.persistence;

import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

/** Only tests replace the database bean. The application has no embedded driver or test profile bypass. */
public abstract class IsolatedObservationDatabase {
    @TestBean(name = "dataSource", methodName = "isolatedDatabase", enforceOverride = true)
    private DataSource dataSource;

    @DynamicPropertySource
    static void configuration(DynamicPropertyRegistry properties) {
        properties.add("studio.obs.node-id", () -> 201);
        properties.add("studio.obs.db-url", () -> "jdbc:mysql://unit.invalid/studio_obs_unit?sslMode=VERIFY_IDENTITY");
        properties.add("studio.obs.db-user", () -> "observer");
        String password = UUID.randomUUID().toString();
        properties.add("studio.obs.db-password", () -> password);
    }

    static DataSource isolatedDatabase() throws Exception {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:obs_" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (var connection = database.getConnection(); var statement = connection.createStatement()) {
            for (String script : ObservationSchema.mysqlStatements()) {
                statement.execute(adaptDdl(script));
            }
        }
        return database;
    }

    private static String adaptDdl(String sql) {
        // Adapt MySQL-only keywords and make index/constraint names unique per table for H2 MySQL mode.
        String adapted = sql
                .replaceAll("(?i)BIGINT\\s+UNSIGNED", "BIGINT")
                .replaceAll("(?i)INT\\s+UNSIGNED", "INT")
                .replaceAll("(?i)TINYINT\\s+UNSIGNED", "TINYINT")
                .replaceAll("(?i)DATETIME\\(3\\)", "TIMESTAMP(3)")
                .replaceAll("(?i)ON\\s+UPDATE\\s+CURRENT_TIMESTAMP\\(3\\)", "")
                .replaceAll("(?i)ENGINE=InnoDB[^;]*", "")
                .replaceAll("(?i)COMMENT\\s*=\\s*'[^']*'", "")
                .replaceAll("(?i)COMMENT\\s+'[^']*'", "");
        StringBuilder out = new StringBuilder();
        for (String stmt : adapted.split(";")) {
            String trimmed = stmt.trim();
            if (trimmed.isEmpty()) continue;
            java.util.regex.Matcher tm = java.util.regex.Pattern
                    .compile("(?i)CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?`?([a-zA-Z0-9_]+)`?")
                    .matcher(trimmed);
            if (tm.find()) {
                String table = tm.group(1);
                trimmed = trimmed.replaceAll("(?im)^(\\s*)(UNIQUE\\s+KEY|KEY)\\s+`?([a-zA-Z0-9_]+)`?\\s*\\(",
                        "$1$2 " + table + "_$3 (");
            }
            out.append(trimmed).append(";\n");
        }
        return out.toString();
    }
}
