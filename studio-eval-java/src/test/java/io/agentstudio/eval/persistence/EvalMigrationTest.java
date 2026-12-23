package io.agentstudio.eval.persistence;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.config.EvalSettings;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.security.EvalAccessGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

class EvalMigrationTest {
    private final EvalSettings.Database database = new EvalProperties(Map.of()).database();
    private static final String SOURCE = "studio_eval_old";
    private static final List<String> SECRETS = List.of("synthetic-credential");
    private static final EvalScope SCOPE = new EvalScope("t", "s", "a");
    private static final String SUITE =
            """
            {"id":"s1","revision":1,"version_id":"v1","name":"dataset","api_key":"test-value","notes":"synthetic-credential","cases":[]}\
            """;
    private final JdbcDataSource db = new JdbcDataSource();

    @BeforeEach
    void seed() throws Exception {
        db.setURL(
                "jdbc:h2:mem:eval"
                        + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        EvalSchemaInitializer.applyScript(db, "db/eval-h2.sql");
        try (var c = db.getConnection();
                var st = c.createStatement();
                var stream = getClass().getResourceAsStream("/db/eval-h2.sql")) {
            st.execute("CREATE SCHEMA " + SOURCE);
            st.execute("SET SCHEMA " + SOURCE);
            String sql =
                    new String(stream.readAllBytes(), StandardCharsets.UTF_8)
                            .split("CREATE TABLE IF NOT EXISTS studio_eval_value_node")[0]
                            .replaceAll("(?m)^--.*$", "")
                            .replace("body_root_id BIGINT", "body_json CLOB")
                            .replace("response_root_id BIGINT", "response_json CLOB")
                            .replace("request_key CHAR(64)", "request_key VARCHAR(128)");
            for (var part : sql.split(";")) if (!part.isBlank()) st.execute(part);
            st.execute(
                    "INSERT INTO studio_eval_suite"
                        + " (id,tenant_id,space_id,user_id,suite_id,application_id,name,revision,version_id,body_json,created_at_ms,updated_at_ms)"
                        + " VALUES (1,'t','s','a','s1','default','dataset',1,'v1','"
                            + SUITE
                            + "',100,200)");
            st.execute(
                    "INSERT INTO studio_eval_suite_version"
                        + " (id,tenant_id,space_id,suite_id,revision,version_id,body_json,created_at_ms)"
                        + " VALUES (2,'t','s','s1',1,'v1','"
                            + SUITE
                            + "',100)");
            String digest =
                    EvalAccessGuard.sha256Hex(
                            """
                            {"application_id":"default","name":"dataset","description":"","default_graders":[],"cases":[]}\
                            """);
            st.execute(
                    "INSERT INTO studio_eval_idempotency"
                        + " (id,tenant_id,space_id,user_id,scope_key,request_key,request_digest,response_json,created_at_ms)"
                        + " VALUES (3,'t','s','a','suite:create','test-key','"
                            + digest
                            + "','"
                            + SUITE
                            + "',100)");
            st.execute(
                    """
                    INSERT INTO studio_eval_experiment (id,tenant_id,space_id,user_id,experiment_id,application_id,suite_id,suite_version_id,candidate_version_id,status,body_json,created_at_ms)
                    VALUES (4,'t','s','a','e1','default','s1','v1','can1','completed','{"id":"e1","summary":{"score":0.55},"items":[0,false,null,""]}',150)\
                    """);
            st.execute(
                    """
                    INSERT INTO studio_eval_human_review (id,tenant_id,space_id,review_id,experiment_id,case_id,reviewer,comment,passed,score,created_at_ms)
                    VALUES (5,'t','s','r1','e1','c1','tester','synthetic-credential',1,0.8,160)\
                    """);
            st.execute(
                    """
                    INSERT INTO studio_eval_skill_suite (id,tenant_id,space_id,user_id,suite_id,name,skill_name,revision,body_json,created_at_ms,updated_at_ms)
                    VALUES (6,'t','s','a','s2','metric','test-skill',2,'{"id":"s2","revision":2,"skill":{"name":"test-skill"}}',170,200)\
                    """);
            st.execute(
                    """
                    INSERT INTO studio_eval_skill_run (id,tenant_id,space_id,user_id,run_id,suite_id,skill_name,release_gate,overall_score,trace_id,body_json,created_at_ms)
                    VALUES (7,'t','s','a','run1','s2','test-skill','pass',1,'trace1','{"id":"run1","trace_id":"trace1"}',210)\
                    """);
        }
    }

    private long scalar(String sql) throws Exception {
        try (var c = db.getConnection();
                var stmt = c.createStatement();
                var rs = stmt.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    @Test
    void dryRunAndCopyVerifyAllSevenTablesBeforeCommit() throws Exception {
        var preview = EvalMigration.migrate(db, SOURCE, false, SECRETS, database);
        assertEquals(7, preview.businessRows());
        assertTrue(preview.sha256().matches("[0-9a-f]{64}"));
        assertEquals(0, scalar("SELECT count(*) FROM studio_eval_value_node"));
        assertEquals(preview, EvalMigration.migrate(db, SOURCE, true, SECRETS, database));
        assertEquals(4, scalar("SELECT count(DISTINCT root_id) FROM studio_eval_value_node"));
        assertEquals(2, scalar("SELECT id FROM studio_eval_suite_version"));
        assertEquals(200, scalar("SELECT updated_at_ms FROM studio_eval_suite"));
        assertEquals(
                0,
                scalar(
                        "SELECT count(*) FROM studio_eval_value_node WHERE text_value IN"
                            + " ('test-value','synthetic-credential')"));
        assertEquals(
                1,
                scalar(
                        "SELECT count(*) FROM studio_eval_old.studio_eval_suite WHERE body_json"
                            + " LIKE '%synthetic-credential%'"));
        var repo = new EvalRepository(db, EvalOrm.standalone(db, database));
        var suite = repo.getSuite(SCOPE, "s1");
        assertEquals(suite, repo.getSuiteVersion(SCOPE, "v1"));
        assertEquals(
                suite,
                repo.createSuite(
                        SCOPE,
                        new ObjectMapper().createObjectNode().put("name", "dataset"),
                        "test-key",
                        List.of()));
        assertEquals(
                SecretScrubber.MASK, repo.listHumanReviewEntities(SCOPE, "e1").get(0).getComment());
        assertEquals(
                0.55, repo.getExperiment(SCOPE, "e1").path("summary").path("score").asDouble());
        assertEquals(2, repo.getSkillSuite(SCOPE, "s2").path("revision").asInt());
        assertEquals("trace1", repo.getSkillRun(SCOPE, "run1").path("trace_id").asText());
        assertThrows(
                IllegalStateException.class,
                () -> EvalMigration.migrate(db, SOURCE, true, SECRETS, database));
        assertEquals(preview.valueRows(), scalar("SELECT count(*) FROM studio_eval_value_node"));
    }

    @Test
    void scopeMismatchRollsBackAllValueAndBusinessRows() throws Exception {
        try (var c = db.getConnection();
                var stmt = c.createStatement()) {
            stmt.execute("UPDATE studio_eval_old.studio_eval_idempotency SET space_id='different'");
        }
        assertThrows(
                IllegalStateException.class,
                () -> EvalMigration.migrate(db, SOURCE, false, SECRETS, database));
        assertThrows(
                IllegalStateException.class,
                () -> EvalMigration.migrate(db, SOURCE, true, SECRETS, database));
        for (String table : EvalSchemaInitializer.REQUIRED_TABLES)
            assertEquals(0, scalar("SELECT count(*) FROM " + table));
    }

    @Test
    void badSourceAndMalformedLateDataCannotCreatePartialCopy() throws Exception {
        assertThrows(
                IllegalStateException.class,
                () -> EvalMigration.migrate(db, "studio_eval_other.src", true, List.of(), database));
        try (var c = db.getConnection();
                var stmt = c.createStatement()) {
            stmt.execute("UPDATE studio_eval_old.studio_eval_skill_run SET body_json='invalid'");
        }
        assertThrows(
                IllegalStateException.class,
                () -> EvalMigration.migrate(db, SOURCE, true, SECRETS, database));
        for (String table : EvalSchemaInitializer.REQUIRED_TABLES)
            assertEquals(0, scalar("SELECT count(*) FROM " + table));
    }
}
