package io.agentstudio.platform.models;

import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.shard.ModelEventShards;

import org.h2.jdbcx.JdbcDataSource;

import java.util.UUID;

/** Use the platform model projections and all event slots for tests with random run IDs. */
final class ModelDatabaseFixture {
    private ModelDatabaseFixture() {}

    static Jdbc install() throws Exception {
        String catalog = "fixture_" + UUID.randomUUID().toString().replace("-", "");
        var source = new JdbcDataSource();
        source.setURL(
                "jdbc:h2:mem:" + catalog + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(source, PlatformSchema.CURRENT);
        db.read(
                c -> {
                    ProjectionFixture.install(c);
                    try (var st = c.createStatement()) {
                        for (String statement : ModelEventShards.ddl(catalog).split(";")) {
                            String sql = statement.trim();
                            if (sql.startsWith("CREATE DATABASE ")) {
                                st.execute("CREATE SCHEMA " + sql.split(" ")[2]);
                            } else if (sql.startsWith("CREATE TABLE ")) {
                                // H2 index names share a namespace across all slots in one schema.
                                String table = sql.split(" ")[2].replace('.', '_');
                                st.execute(
                                        sql.split(" ENGINE=")[0]
                                                .replace("CONSTRAINT pk_id ", "")
                                                .replace("LONGTEXT", "VARCHAR")
                                                .replace(" TEXT ", " VARCHAR ")
                                                .replaceAll(
                                                        "KEY (uk_|idx_)", "KEY " + table + "_$1"));
                            }
                        }
                    }
                    return null;
                });
        return db;
    }
}
