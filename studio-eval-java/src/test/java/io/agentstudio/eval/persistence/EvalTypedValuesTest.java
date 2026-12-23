package io.agentstudio.eval.persistence;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.security.SecretScrubber;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

class EvalTypedValuesTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final EvalScope HERE = new EvalScope("tenant", "space", "alice");
    private static final EvalScope OTHER = new EvalScope("tenant", "other", "alice");
    private static final EvalScope OUTSIDE = new EvalScope("outside", "space", "alice");
    private static final List<String> NO_SECRETS = List.of();
    private JdbcDataSource db;
    private EvalRepository repository;
    private EvalOrm orm;

    private static JdbcDataSource database() {
        var source = new JdbcDataSource();
        source.setURL(
                "jdbc:h2:mem:eval"
                        + UUID.randomUUID()
                        + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE");
        return source;
    }

    @BeforeEach
    void init() throws Exception {
        db = database();
        EvalSchemaInitializer.applyScript(db, "db/eval-h2.sql");
        EvalSchemaInitializer.verifyTables(db);
        orm = EvalOrm.standalone(db, new EvalProperties(java.util.Map.of()).database());
        repository = new EvalRepository(db, orm);
    }

    private long scalar(String sql) throws Exception {
        try (var c = db.getConnection();
                var stmt = c.createStatement();
                var rs = stmt.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private static ObjectNode sample(String name) {
        var body = JSON.createObjectNode().put("name", name).put("application_id", "app");
        var item = body.putArray("cases").addObject();
        item.put("count", 0).put("picked", false).put("message", "").putNull("unused");
        item.put("amount", new BigDecimal("12345678901234567890.4500"));
        item.put("huge", new BigInteger("9223372036854775819"));
        item.putArray("nested").addArray().add("α").add(1L).add(1.25d);
        item.putArray("empty");
        item.putObject("object");
        return body;
    }

    private static ObjectNode plan() {
        var plan = JSON.createObjectNode().put("scenario", "查询订单")
                .put("criteria", "说明状态且不编造").put("threshold", 0.0);
        plan.putArray("seeds").addObject().put("id", "seed-1").put("name", "订单状态")
                .put("input", "查询订单").put("expected_text", "待付款");
        return plan;
    }

    @Test
    void springTransactionRollsBackMapperWritesTogetherWithTheirValues() throws Exception {
        assertThrows(IllegalStateException.class, () -> orm.inTransaction(session -> {
            repository.createSuite(HERE, sample("rollback"), "rollback-request", NO_SECRETS);
            assertEquals(1, repository.listSuites(HERE, "app").size());
            throw new IllegalStateException("roll back this transaction");
        }));
        for (String table : List.of("suite", "suite_version", "value_node", "idempotency"))
            assertEquals(0, scalar("SELECT COUNT(*) FROM studio_eval_" + table), table);
    }

    @Test
    void evaluationPlanBelongsToTheImmutableSuiteVersionAndCanBeRemoved() {
        var input = sample("orders");
        var plan = plan();
        input.set("evaluation_plan", plan);
        var created = repository.createSuite(HERE, input, "create-plan", NO_SECRETS);
        String id = created.path("id").asText();
        assertEquals(plan, repository.getSuite(HERE, id).path("evaluation_plan"));
        assertEquals(plan, repository.listSuites(HERE, "app").get(0).path("evaluation_plan"));

        plan.put("threshold", 1.0);
        assertEquals(409, assertThrows(EvalApiException.class,
                () -> repository.createSuite(HERE, input, "create-plan", NO_SECRETS)).status());
        var changed = repository.updateSuite(HERE, id, input, 1, "replace", NO_SECRETS);
        assertEquals(plan, changed.get("evaluation_plan"));
        input.remove("evaluation_plan");
        repository.updateSuite(HERE, id, input, 2, "remove", NO_SECRETS);
        assertFalse(repository.getSuite(HERE, id).has("evaluation_plan"));
        assertEquals(0.0, repository.getSuiteVersion(HERE, created.get("version_id").asText())
                .at("/evaluation_plan/threshold").asDouble(-1));
        assertEquals(plan, repository.getSuiteVersion(HERE, changed.get("version_id").asText())
                .get("evaluation_plan"));
    }

    @Test
    void malformedPlansAreRejectedWithoutWrites() {
        var input = sample("orders");
        for (var invalid : List.of(
                plan().put("threshold", -0.1), plan().put("threshold", 1.1),
                plan().put("threshold", "0.7"), plan().put("criteria", " "),
                plan().put("scenario", "x".repeat(4001)), plan().put("confirmed", true),
                plan().set("seeds", JSON.createArrayNode()),
                plan().set("seeds", JSON.createArrayNode().add("string")))) {
            input.set("evaluation_plan", invalid);
            assertEquals(400, assertThrows(EvalApiException.class,
                    () -> repository.createSuite(HERE, input, null, NO_SECRETS)).status());
        }
        assertTrue(repository.listSuites(HERE, "app").isEmpty());
    }

    @Test
    void suiteVersionsAndReplayShareOnlyTheirOwnImmutableRoot() throws Exception {
        var payload = sample("one");
        String key = "test-request-key-" + "k".repeat(150);
        var first = repository.createSuite(HERE, payload, key, NO_SECRETS);
        String id = first.path("id").asText(), version = first.path("version_id").asText();
        assertEquals(first, repository.getSuite(HERE, id));
        assertEquals(1, scalar("SELECT count(DISTINCT root_id) FROM studio_eval_value_node"));
        assertEquals(
                1,
                scalar(
                        "SELECT COUNT(*) FROM studio_eval_idempotency WHERE"
                            + " LENGTH(request_key)=64"));
        var second = repository.updateSuite(HERE, id, sample("two"), 1, "two", NO_SECRETS);
        assertEquals(first, repository.createSuite(HERE, payload, key, NO_SECRETS));
        assertEquals(second, repository.updateSuite(HERE, id, sample("two"), 1, "two", NO_SECRETS));
        assertEquals(List.of(second, first), repository.listSuiteVersions(HERE, id));
        assertEquals(first, repository.getSuiteVersion(HERE, version));
        assertEquals(List.of(second), repository.listSuites(HERE, "app"));
        assertTrue(repository.listSuites(HERE, "other").isEmpty());
        assertEquals(2, scalar("SELECT count(DISTINCT root_id) FROM studio_eval_value_node"));
        assertEquals(
                409,
                assertThrows(
                                EvalApiException.class,
                                () ->
                                        repository.createSuite(
                                                HERE, sample("different"), key, NO_SECRETS))
                        .status());
        assertEquals(
                412,
                assertThrows(
                                EvalApiException.class,
                                () ->
                                        repository.updateSuite(
                                                HERE, id, payload, 1, "stale", NO_SECRETS))
                        .status());
        assertNotEquals(
                id,
                repository
                        .createSuite(
                                new EvalScope("tenant", "space", "bob"), payload, key, NO_SECRETS)
                        .path("id")
                        .asText());
    }

    @Test
    void readsFailClosedOnScopeMismatchAndTruncatedTrees() throws Exception {
        var first = repository.createSuite(HERE, sample("suite"), "key", NO_SECRETS);
        String id = first.path("id").asText(), version = first.path("version_id").asText();
        long root = scalar("SELECT body_root_id FROM studio_eval_suite");
        for (var scope : List.of(OTHER, OUTSIDE)) {
            assertNull(repository.getSuite(scope, id));
            assertNull(repository.getSuiteVersion(scope, version));
            assertTrue(repository.listSuites(scope, null).isEmpty());
            assertThrows(
                    IllegalStateException.class,
                    () -> orm.read(s -> orm.values().read(s, scope, root)));
        }
        try (var c = db.getConnection();
                var stmt = c.createStatement()) {
            stmt.execute("DELETE FROM studio_eval_value_node WHERE position_no=1");
        }
        assertThrows(IllegalStateException.class, () -> repository.getSuite(HERE, id));
    }

    @Test
    void experimentsSkillsAndRunsReadTypedDataWithoutLeakingSecrets() throws Exception {
        var input = sample("example").put("id", "exp-1").put("api_key", "fake-credential");
        var samples = input.putArray("values");
        for (int n = 0; n < 330; n++) samples.add(n);
        String privateValue = "synthetic-secret-for-test";
        input.put("notes", privateValue);
        var result = repository.saveExperiment(HERE, input, List.of(privateValue));
        assertEquals(SecretScrubber.MASK, result.path("api_key").asText());
        assertEquals(SecretScrubber.MASK, result.path("notes").asText());
        assertEquals(result, repository.getExperiment(HERE, "exp-1"));
        assertEquals(List.of(result), repository.listExperiments(HERE, "app", 10));
        assertEquals(
                0,
                scalar(
                        "SELECT COUNT(*) FROM studio_eval_value_node WHERE text_value IN"
                            + " ('fake-credential','synthetic-secret-for-test')"));
        assertNull(repository.getExperiment(OTHER, "exp-1"));
        var raw = JSON.createObjectNode().put("name", "skill metrics");
        raw.putObject("skill").put("name", "demo").put("skill_id", "s1");
        var skill = repository.createSkillSuite(HERE, raw, NO_SECRETS);
        String id = skill.path("id").asText();
        assertEquals(skill, repository.getSkillSuite(HERE, id));
        var revised = repository.updateSkillSuite(HERE, id, raw.put("name", "updated"), NO_SECRETS);
        assertEquals(2, revised.path("revision").asInt());
        assertEquals(List.of(revised), repository.listSkillSuites(HERE));
        assertEquals(
                1,
                scalar(
                        "SELECT count(*) FROM studio_eval_value_node WHERE previous_root_id IS NOT"
                            + " NULL"));
        var run =
                repository.saveSkillRun(
                        HERE, sample("demo").put("id", "r1").put("suite_id", id), NO_SECRETS);
        assertEquals(run, repository.getSkillRun(HERE, "r1"));
        assertEquals(List.of(run), repository.listSkillRuns(HERE, id, 10));
        assertNull(repository.getSkillRun(OUTSIDE, "r1"));
        assertNull(repository.getSkillSuite(OTHER, id));
    }

    @Test
    void failedHeadWriteRollsBackAllBatchesAndRejectsSensitiveFieldNames() throws Exception {
        var input = sample("one").put("id", "duplicate");
        repository.saveExperiment(HERE, input, NO_SECRETS);
        long count = scalar("SELECT COUNT(*) FROM studio_eval_value_node");
        assertThrows(
                RuntimeException.class, () -> repository.saveExperiment(HERE, input, NO_SECRETS));
        assertEquals(count, scalar("SELECT COUNT(*) FROM studio_eval_value_node"));
        var invalid = sample("bad").put("id", "unsafe").put("do-not-store-this", "val");
        assertThrows(
                EvalApiException.class,
                () -> repository.saveExperiment(HERE, invalid, List.of("do-not-store-this")));
        assertEquals(count, scalar("SELECT COUNT(*) FROM studio_eval_value_node"));
    }

    @Test
    void initializationDoesNotTouchNonemptyDatabasesAndRefusesToRepeat() throws Exception {
        var empty = database();
        assertThrows(IllegalStateException.class, () -> EvalSchemaInitializer.verifyTables(empty));
        EvalSchemaInitializer.applyScript(empty, "db/eval-h2.sql", true);
        EvalSchemaInitializer.verifyTables(empty);
        assertThrows(IllegalStateException.class,
                () -> EvalSchemaInitializer.applyScript(empty, "db/eval-h2.sql", true));

        var occupied = database();
        try (var connection = occupied.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE unrelated(id BIGINT PRIMARY KEY)");
            assertThrows(IllegalStateException.class,
                    () -> EvalSchemaInitializer.applyScript(occupied, "db/eval-h2.sql", true));
            try (var rs = connection.getMetaData().getTables(connection.getCatalog(),
                    connection.getSchema(), "%", new String[]{"TABLE"})) {
                assertTrue(rs.next());
                assertEquals("unrelated", rs.getString("TABLE_NAME"));
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void metadataMatchesBothSchemasAndOldTablesBlockAutoInitBeforeAnyDdl() throws Exception {
        assertEquals(8, EvalSchemaInitializer.REQUIRED_TABLES.size());
        EvalSchemaInitializer.applyScript(db, "db/eval-h2.sql");
        for (String engine : List.of("mysql", "h2")) {
            try (var stream = getClass().getResourceAsStream("/db/eval-" + engine + ".sql")) {
                assertNotNull(stream);
                String sql =
                        new String(stream.readAllBytes(), StandardCharsets.UTF_8)
                                .toLowerCase(Locale.ROOT);
                assertFalse(sql.contains("_json"));
                assertEquals(5, sql.split("body_root_id ", -1).length - 1);
                assertTrue(sql.contains("response_root_id "));
                assertTrue(sql.contains("studio_eval_value_node"));
            }
        }
        var old = database();
        try (var c = old.getConnection();
                var stmt = c.createStatement()) {
            stmt.execute("CREATE TABLE studio_eval_skill_run (id BIGINT,body_json CLOB)");
            stmt.execute("INSERT INTO studio_eval_skill_run VALUES (12, 'original')");
            assertThrows(
                    IllegalStateException.class,
                    () -> EvalSchemaInitializer.applyScript(old, "db/eval-h2.sql"));
            try (var rs =
                    stmt.executeQuery("SELECT body_json FROM studio_eval_skill_run WHERE id=12")) {
                assertTrue(rs.next());
                assertEquals("original", rs.getString(1));
            }
            try (var tables =
                    c.getMetaData()
                            .getTables(
                                    c.getCatalog(), c.getSchema(), "%", new String[] {"TABLE"})) {
                assertTrue(tables.next());
                assertEquals("studio_eval_skill_run", tables.getString("TABLE_NAME"));
                assertFalse(tables.next());
            }
        }
    }

    @Test
    void concurrentDuplicateReceivesTheCommittedWinner() throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var barrier = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.Callable<ObjectNode> job =
                    () -> {
                        barrier.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        return repository.createSuite(HERE, sample("same"), "same", NO_SECRETS);
                    };
            var one = pool.submit(job);
            var two = pool.submit(job);
            assertEquals(
                    one.get(20, java.util.concurrent.TimeUnit.SECONDS),
                    two.get(20, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, scalar("SELECT COUNT(*) FROM studio_eval_suite"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM studio_eval_suite_version"));
            assertEquals(1, scalar("SELECT COUNT(DISTINCT root_id) FROM studio_eval_value_node"));
        } finally {
            pool.shutdownNow();
        }
    }
}
