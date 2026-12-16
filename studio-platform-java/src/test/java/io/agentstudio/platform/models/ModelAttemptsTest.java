package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.*;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformSchema;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ModelAttemptsTest {
    private static Accounts.Actor actor(String user) {
        return new Accounts.Actor(user, "s", "t", "member", "member", false, "", "", "", "");
    }

    private static String ddl(String name) throws Exception {
        try (var source = ModelAttemptsTest.class.getResourceAsStream("/db/platform/" + name + ".sql")) {
            return new String(source.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void migrationAndRetryTrackOnlyMeasuredUsageWithLiveCurrentStatus() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new Jdbc(ds, PlatformSchema.CURRENT);
        db.tx(
                c -> {
                    for (var sql :
                            (ddl("schema") + ddl("model-attempt") + ddl("values")).split(";")) {
                        if (sql.trim()
                                .matches(
                                        "(?s)CREATE TABLE"
                                            + " studio_(model_(run|binding|attempt)|value_node)"
                                            + " .*")) {
                            try (var statement = c.createStatement()) {
                                statement.execute(
                                        sql.split(" ENGINE=")[0]
                                                .replace("LONGTEXT", "VARCHAR")
                                                .replace("CONSTRAINT pk_id ", ""));
                            }
                        }
                    }
                    var snapshot =
                            node(
                                    Map.of(
                                            "model",
                                            "sample",
                                            "deploymentId",
                                            "demo",
                                            "operation",
                                            "video",
                                            "endpoint",
                                            Map.of("adapter", "openai"),
                                            "providerId",
                                            "provider",
                                            "providerVersion",
                                            1));
                    var previous =
                            List.of(
                                    Map.of(
                                            "id",
                                            "old",
                                            "status",
                                            "failed",
                                            "error",
                                            "gateway",
                                            "result",
                                            Map.of(
                                                    "async",
                                                    Map.of("jobId", "first", "pollCount", 0))));
                    var actual =
                            Map.of(
                                    "async",
                                    Map.of(
                                            "jobId",
                                            "second",
                                            "pollCount",
                                            3,
                                            "lastCheckedAt",
                                            6,
                                            "lastPollAt",
                                            5,
                                            "lastState",
                                            "succeeded"));
                    update(
                            c,
                            "INSERT INTO studio_model_run"
                                + " (model_run_id,tenant_id,space_id,user_id,turn_id,"
                                + "model_side,run_status,attempt_id,snapshot_root_id,previous_attempts_root_id,result_root_id,usage_root_id,output_text,owner_epoch,created_at,ended_at)"
                                + " VALUES"
                                + " ('r','t','s','u','k','a','succeeded','present',?,?,?,?,'','epoch',1,7)",
                            document(c, json(snapshot)),
                            document(c, json(previous)),
                            document(c, json(actual)),
                            document(c, json(Map.of("totalTokens", "0"))));
                    ModelAttempts.backfill(c);
                    var progress =
                            rows(
                                    c,
                                    "SELECT poll_count,last_poll_at,last_checked_at,last_poll_state"
                                        + " FROM studio_model_attempt WHERE run_id='r' ORDER BY"
                                        + " attempt_no");
                    assertEquals(0, number(progress.get(0), "poll_count"));
                    assertNull(progress.get(0).get("last_poll_at"));
                    assertEquals(3, number(progress.get(1), "poll_count"));
                    assertEquals(5, number(progress.get(1), "last_poll_at"));
                    assertEquals(6, number(progress.get(1), "last_checked_at"));
                    assertEquals("succeeded", text(progress.get(1), "last_poll_state"));
                    var history = ModelAttempts.records(c, actor("u"), Map.of(), 0, 10);
                    assertEquals(2, history.size());
                    assertTrue(history.at("/0/usage").isNull());
                    assertEquals("0", history.at("/1/usage/totalTokens").asText());
                    assertEquals(
                            "gateway",
                            text(
                                    one(
                                            c,
                                            "SELECT archived_error_code FROM studio_model_attempt"
                                                    + " WHERE run_id='r' AND attempt_id='old'"),
                                    "archived_error_code"));
                    var row =
                            one(
                                    c,
                                    "SELECT model_run_id AS id,attempt_id,run_status AS"
                                        + " status,usage_root_id AS usage_json,error_code,ended_at"
                                        + " FROM studio_model_run WHERE model_run_id='r' FOR"
                                        + " UPDATE");
                    ModelAttempts.retry(c, row, 2, "next");
                    update(
                            c,
                            "UPDATE studio_model_run SET"
                                + " run_status='submitting_unknown',attempt_id='next',usage_root_id=NULL,ended_at=NULL"
                                + " WHERE model_run_id='r'");
                    assertThrows(
                            ConfigurationStore.Failure.class,
                            () -> ModelAttempts.retry(c, row, 2, "late"));
                    var records =
                            ModelAttempts.records(
                                    c, actor("u"), Map.of("providerId", "provider"), 0, 10);
                    assertEquals(3, records.size());
                    assertEquals("0", records.at("/1/usage/totalTokens").asText());
                    assertEquals("submitting_unknown", records.at("/2/status").asText());
                    assertEquals(2, ModelUsage.summary(records).path("unknown").asInt());
                    assertTrue(ModelAttempts.records(c, actor("other"), Map.of(), 0, 10).isEmpty());
                    assertTrue(
                            ModelAttempts.records(
                                            c, actor("u"), Map.of("deploymentId", "other"), 0, 10)
                                    .isEmpty());
                    return null;
                });
    }
}
