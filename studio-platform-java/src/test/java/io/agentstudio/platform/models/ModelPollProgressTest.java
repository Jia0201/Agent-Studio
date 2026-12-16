package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;
import io.agentstudio.platform.persistence.shard.ModelEventShards;
import io.agentstudio.platform.resources.Resources;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.*;

final class ModelPollProgressTest {
    private static final Accounts.Actor ACTOR =
            new Accounts.Actor("u", "s", "t", "member", "member", false, "", "", "", "");

    private static String ddl(String name) throws Exception {
        try (var in = ModelPollProgressTest.class.getResourceAsStream("/db/platform/" + name + ".sql")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void install(Connection c) throws Exception {
        String slot = ModelEventShards.table(c.getCatalog(), "run");
        try (var st = c.createStatement()) {
            st.execute("CREATE SCHEMA " + slot.split("[.]")[0]);
            for (var sql :
                    (ddl("values") + ddl("model-attempt") + ModelEventShards.ddl(c.getCatalog()))
                            .split(";")) {
                if (sql.trim().startsWith("CREATE TABLE studio_value_node ")
                        || sql.trim().startsWith("CREATE TABLE studio_model_attempt ")
                        || sql.trim().startsWith("CREATE TABLE " + slot)) {
                    st.execute(
                            sql.split(" ENGINE=")[0]
                                    .replace("CONSTRAINT pk_id ", "")
                                    .replace("LONGTEXT", "VARCHAR")
                                    .replace(" TEXT ", " VARCHAR "));
                }
            }
            // H2 views do not support MySQL's updatable MERGE views.
            st.execute(
                    """
                    CREATE TABLE studio_model_run_view(
                        studio_row_id BIGINT PRIMARY KEY,id VARCHAR UNIQUE,tenant_id VARCHAR,
                        space_id VARCHAR,user_id VARCHAR,conversation_id VARCHAR,turn_id VARCHAR,
                        side VARCHAR,status VARCHAR,attempt_id VARCHAR,snapshot_json BIGINT,
                        previous_attempts_json BIGINT,request_json BIGINT,output_text VARCHAR,
                        result_json BIGINT,usage_json BIGINT,error_code VARCHAR,event_seq BIGINT,
                        owner_epoch VARCHAR,created_at BIGINT,ended_at BIGINT)
                    """);
        }
    }

    private static long countValues(Jdbc db) throws Exception {
        return db.read(
                c -> number(one(c, "SELECT COUNT(*) AS total FROM studio_value_node"), "total"));
    }

    @Test
    void pendingPollsKeepImmutableRootAndResumeFromDurableAttempt() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL(
                "jdbc:h2:mem:fixture_"
                        + UUID.randomUUID().toString().replace("-", "")
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(ds, PlatformSchema.CURRENT);
        var resources = new Resources(db, new byte[32], Set.of());
        var task = new ModelAsyncRuns.Task(ACTOR, "run", "attempt");
        try (var first = new ModelConversations(resources);
                var second = new ModelConversations(resources)) {
            String source =
                    "{\"async\":{\"jobId\":\"job\",\"lastState\":\"submitted\",\"pollCount\":0}}";
            var root =
                    db.tx(
                            c -> {
                                install(c);
                                var original = document(c, source);
                                update(
                                        c,
                                        "INSERT INTO studio_model_run_view"
                                            + " (id,tenant_id,space_id,user_id,turn_id,side,status,attempt_id,result_json,event_seq,owner_epoch,created_at)"
                                            + " VALUES "
                                            + "('run','t','s','u','turn','A','running','attempt',?,0,?,1)",
                                        original,
                                        first.epoch);
                                update(
                                        c,
                                        "INSERT INTO studio_model_attempt"
                                            + " (run_id,attempt_id,attempt_no) VALUES "
                                            + "('run','attempt',1)");
                                ModelPollProgress.backfill(
                                        c,
                                        "run",
                                        "attempt",
                                        ConfigurationStore.JSON.readTree(source));
                                return original;
                            });
            var pending =
                    new ModelAsyncMediaProvider.Status(
                            "job",
                            ModelAsyncMediaProvider.State.PENDING,
                            List.of(),
                            null,
                            null,
                            null,
                            node(Map.of("status", "pending")));
            long initial = countValues(db);
            for (int i = 0; i < 20; i++) {
                assertTrue(first.asyncRuns.claimPoll(task, "job"));
                first.asyncRuns.pending(task, pending);
            }
            assertEquals(initial, countValues(db));
            assertEquals(1, first.events(ACTOR, "run", 0).size());
            var current = first.get(ACTOR, "run");
            assertEquals(20, current.at("/result/async/pollCount").asInt());
            assertEquals("pending", current.at("/attempts/0/result/async/lastState").asText());
            assertTrue(current.at("/result/async/lastCheckedAt").asLong() > 0);
            db.tx(
                    c -> {
                        var row =
                                one(
                                        c,
                                        "SELECT result_json AS raw_root FROM studio_model_run_view"
                                            + " WHERE id='run'");
                        assertEquals(((Number) root).longValue(), number(row, "raw_root"));
                        assertEquals(source, text(first.row(c, ACTOR, "run", true), "result_json"));
                        update(
                                c,
                                "UPDATE studio_model_run_view SET owner_epoch=? WHERE id='run'",
                                second.epoch);
                        return null;
                    });
            assertFalse(first.asyncRuns.claimPoll(task, "job"));
            assertFalse(second.asyncRuns.claimPoll(task, "other"));
            assertTrue(second.asyncRuns.claimPoll(task, "job"));
            assertEquals(21, second.get(ACTOR, "run").at("/result/async/pollCount").asInt());
            assertEquals(initial, countValues(db));
            second.asyncRuns.terminal(
                    task,
                    new ModelAsyncMediaProvider.Status(
                            "job",
                            ModelAsyncMediaProvider.State.CANCELLED,
                            List.of(),
                            null,
                            null,
                            null,
                            node(Map.of())));
            var done = second.get(ACTOR, "run");
            assertTrue(done.path("usage").isNull());
            assertEquals("cancelled", done.path("status").asText());
            assertEquals("cancelled", done.at("/result/async/lastState").asText());
            assertEquals(2, second.events(ACTOR, "run", 0).size());
            assertFalse(second.asyncRuns.claimPoll(task, "job"));
        }
    }
}
