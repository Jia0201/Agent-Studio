package io.agentstudio.platform.persistence.shard;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

final class ModelEventShardsTest {
    private Accounts.Actor actor(String space) {
        return new Accounts.Actor("u", space, "t", "member", "member", false, "", "", "", "");
    }

    @Test
    void routingAndDdl() throws Exception {
        assertEquals(
                "studio_evt1.studio_model_event_2", ModelEventShards.table("studio", "demo-run"));
        assertEquals("studio_evt0.studio_model_event_2", ModelEventShards.table("studio", "r1"));
        assertThrows(IllegalArgumentException.class, () -> ModelEventShards.ddl("bad-name"));
        var ddl = ModelEventShards.ddl("studio");
        assertEquals(2, ddl.lines().filter(l -> l.startsWith("CREATE DATABASE")).count());
        assertEquals(16, ddl.lines().filter(l -> l.startsWith("CREATE TABLE")).count());
        assertFalse(ddl.contains("AUTO_INCREMENT"));
        assertFalse(ddl.contains("JSON"));
    }

    @Test
    void chronologicalReadsAcrossAttemptsAndRollback() throws Exception {
        var ds = new JdbcDataSource();
        String schema = "fixture_" + UUID.randomUUID().toString().replace("-", "");
        ds.setURL("jdbc:h2:mem:" + schema + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(ds, PlatformSchema.CURRENT);
        db.read(
                c -> {
                    try (var st = c.createStatement()) {
                        st.execute(
                                "CREATE TABLE studio_model_run_view (id VARCHAR PRIMARY KEY,tenant_id"
                                    + " VARCHAR,space_id VARCHAR,user_id VARCHAR,attempt_id"
                                    + " VARCHAR,event_seq BIGINT)");
                        st.execute(
                                "CREATE TABLE studio_model_attempt (run_id VARCHAR,attempt_id"
                                    + " VARCHAR,archived_status VARCHAR)");
                        st.execute(
                                "INSERT INTO studio_model_run_view VALUES"
                                    + " ('demo-run','t','s','u','a',0)");
                        st.execute("INSERT INTO studio_model_attempt VALUES ('demo-run','a',NULL)");
                        // Install only one slot. Reads must never require the seven unrelated
                        // shards.
                        String table = ModelEventShards.table(c.getCatalog(), "demo-run");
                        st.execute("CREATE SCHEMA " + table.split("[.]")[0]);
                        for (var sql : ModelEventShards.ddl(c.getCatalog()).split(";")) {
                            if (sql.trim().startsWith("CREATE TABLE " + table))
                                st.execute(
                                        sql.split(" ENGINE=")[0]
                                                .replace("CONSTRAINT pk_id ", "")
                                                .replace("LONGTEXT", "VARCHAR")
                                                .replace(" TEXT ", " VARCHAR "));
                        }
                    }
                    return null;
                });
        // Roll back the synthetic first event so the chronology test begins at sequence zero.
        try (var metrics = JdbcTiming.begin(); var c = db.connection()) {
            c.setAutoCommit(false);
            ModelEventShards.initialQueued(c, "demo-run", "a");
            assertEquals(2, metrics.statements());
            assertThrows(ConfigurationStore.Failure.class,
                    () -> ModelEventShards.initialQueued(c, "demo-run", "a"));
            assertEquals("queued", ModelEventShards.events(c, actor("s"), "demo-run", 0).get(0)
                    .path("type").asText());
            c.rollback();
        }
        assertThrows(ConfigurationStore.Failure.class, () -> db.tx(c -> {
            ModelEventShards.initialQueued(c, "demo-run", "other");
            return null;
        }));
        var body =
                ConfigurationStore.JSON.readTree(
                        """
{"text":"样例","offset":0,"explicitRetry":false,"status":"running","extra":[{},[],false,null,"",{"a":3}],"nested":{"z":0}}
""");
        db.tx(
                c -> {
                    ModelEventShards.append(c, "demo-run", "a", "output", body);
                    update(c, "UPDATE studio_model_attempt SET archived_status='failed'");
                    update(c, "UPDATE studio_model_run_view SET attempt_id='b'");
                    try (var st = c.createStatement()) {
                        st.execute("INSERT INTO studio_model_attempt VALUES ('demo-run','b',NULL)");
                    }
                    ModelEventShards.append(
                            c, "demo-run", "b", "queued", node(Map.of("explicitRetry", true)));
                    return null;
                });
        assertThrows(
                ConfigurationStore.Failure.class,
                () ->
                        db.tx(
                                c -> {
                                    ModelEventShards.append(c, "demo-run", "a", "late", body);
                                    return null;
                                }));
        assertThrows(
                IllegalStateException.class,
                () ->
                        db.tx(
                                c -> {
                                    ModelEventShards.append(c, "demo-run", "b", "output", body);
                                    throw new IllegalStateException(
                                            "simulate failure after event write");
                                }));
        assertThrows(
                ConfigurationStore.Failure.class,
                () -> db.read(c -> ModelEventShards.events(c, actor("other"), "demo-run", 0)));
        var page = db.read(c -> ModelEventShards.events(c, actor("s"), "demo-run", 0));
        assertEquals(2, page.size());
        assertEquals(body, page.get(0).get("data"));
        var resumed = db.read(c -> ModelEventShards.events(c, actor("s"), "demo-run", 1));
        assertEquals(1, resumed.size());
        assertEquals(2, resumed.get(0).path("id").asLong());
        assertEquals("b", resumed.get(0).path("attemptId").asText());
    }
}
