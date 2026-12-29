package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.fixtures.ProjectionFixture;
import io.agentstudio.platform.persistence.ConfigurationStore.Failure;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

class BuilderStoreTest {
    private static final WorkspacePrincipal OWNER = new WorkspacePrincipal("org", "space", "user");

    private static String script(String path) throws Exception {
        try (var in = ProjectionFixture.class.getResourceAsStream("/db/" + path)) {
            return new String(Objects.requireNonNull(in).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static JdbcDataSource source() {
        var source = new JdbcDataSource();
        source.setURL(
                "jdbc:h2:mem:"
                        + UUID.randomUUID()
                        + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        return source;
    }

    private static Jdbc database() throws Exception {
        var db = new Jdbc(source());
        try (var c = db.connection()) {
            ProjectionFixture.install(c);
        }
        return db;
    }

    private static ObjectNode state(String id, int revision, String mode) {
        var next =
                JSON.createObjectNode().put("id", id).put("revision", revision).put("mode", mode);
        next.putObject("draft")
                .put("name", "测试助手 🍟")
                .put("systemPrompt", "synthetic")
                .putObject("execution")
                .put("strategy", "preview");
        next.putArray("messages").addObject().put("role", "user").put("text", "synthetic");
        return next;
    }

    private static void error(int status, String code, Executable op) {
        var failure = assertThrows(Failure.class, op);
        assertEquals(status, failure.status);
        assertEquals(code, failure.getMessage());
    }

    private static BuilderStore.Lease begin(BuilderStore store, String id, int revision, String key)
            throws Exception {
        return store.begin(
                OWNER, id, revision, key, hash(key), revision == 0 ? "start" : "message");
    }

    @Test
    void historicalStepsRequireOneOwnedRunInTheCurrentReceipt() throws Exception {
        var store = new BuilderStore(database());
        String session = UUID.randomUUID().toString(), run = UUID.randomUUID().toString();
        var saved = state(session, 1, "smart");
        var turns = saved.putArray("turns");
        var selected = turns.addObject().put("runId", run).put("input", "private");
        selected.putArray("agentSteps").addObject().put("seq", "1").put("payload", "private");
        turns.addObject().put("runId", session).putArray("agentSteps").addObject().put("seq", "2");
        store.complete(OWNER, begin(store, session, 0, "first"), saved, false);
        try (var timing = JdbcTiming.begin()) {
            assertEquals(JSON.readTree("""
                    {"runId":"%s","agentSteps":[{"seq":"1"}]}
                    """.formatted(run)), store.readRunSteps(OWNER, session, run));
            assertEquals(1, timing.statements(), "must not hydrate the session root");
        }
        for (var other : List.of(new WorkspacePrincipal("org", "space", "another"),
                new WorkspacePrincipal("org", "another", "user"), new WorkspacePrincipal("other", "space", "user"))) {
            error(404, "BUILDER_RUN_NOT_FOUND", () -> store.readRunSteps(other, session, run));
        }
        error(404, "BUILDER_RUN_NOT_FOUND", () -> store.readRunSteps(OWNER, run, run));
        turns.addObject().put("runId", run);
        store.complete(OWNER, begin(store, session, 1, "second"), saved.put("revision", 2), false);
        error(404, "BUILDER_RUN_NOT_FOUND", () -> store.readRunSteps(OWNER, session, run));
    }

    @Test
    void activityDetailsUseTheSelectedReceiptAndNeverProjectAnotherTurn() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        var id = UUID.randomUUID().toString();
        var first = state(id, 1, "smart");
        var turn = first.putArray("turns").addObject().put("state", "pending")
                .put("input", "synthetic").put("reply", "synthetic");
        turn.putArray("records").addObject().put("step", "reply")
                .put("at", "2026-12-26T01:02:06Z").put("body", "synthetic");
        var started = begin(store, id, 0, "start-op");
        store.complete(OWNER, started, first, true);
        var saved = store.begin(OWNER, id, 1, "edit-op", hash("edit-op"), "edit");
        store.complete(OWNER, saved, first.deepCopy().put("revision", 2), false);
        var service = new BuilderActivity(db);
        var detail = service.read(OWNER, id, "start", started.startedAt());
        assertEquals("pending", detail.path("result").asText());
        assertEquals("reply", detail.at("/steps/0/step").asText());
        assertFalse(detail.toString().contains("synthetic"));
        assertFalse(detail.has("lastRequestKey"));
        assertTrue(detail.hasNonNull("finishedAt"));
        var edit = service.read(OWNER, id, "edit", saved.startedAt());
        assertTrue(edit.path("steps").isEmpty());
        assertFalse(edit.has("result"));
        var failed = begin(store, id, 2, "failed-op");
        store.failOperation(OWNER, failed, 503, "BUILDER_RUNTIME_UNAVAILABLE");
        var failure = service.read(OWNER, id, "message", failed.startedAt());
        assertEquals("failed", failure.path("status").asText());
        assertTrue(failure.path("steps").isEmpty());
        for (var other : List.of(new WorkspacePrincipal("org", "space", "another"),
                new WorkspacePrincipal("org", "another", "user"), new WorkspacePrincipal("other", "space", "user"))) {
            error(404, "BUILDER_ACTIVITY_NOT_FOUND", () -> service.read(other, id, "start", started.startedAt()));
        }
        error(404, "BUILDER_ACTIVITY_NOT_FOUND", () -> service.read(OWNER, id, "start", started.startedAt() - 1));
    }

    @Test
    void idleDispatchPersistsAndReservesWithoutReadingBackTheMessage() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        String id = "immediate";
        var first = JSON.createObjectNode().put("action", "start").put("input", "hello")
                .put("builderDeploymentId", UUID.randomUUID().toString()).put("mode", "smart");
        var next = JSON.createObjectNode().put("action", "message").put("input", "continue");
        BuilderStore.Lease lease;
        try (var timing = JdbcTiming.begin()) {
            lease = store.claim(OWNER, id, 0, "qb-first", hash("first"), first);
            assertEquals(4, timing.statements());
        }
        var restored = new BuilderStore(db);
        var snapshot = restored.snapshot(OWNER, id);
        assertEquals("qb-first", snapshot.at("/queue/runningKey").asText());
        assertEquals("hello", snapshot.at("/queue/items/0/input").asText());
        assertEquals(first.get("builderDeploymentId"), snapshot.get("builderDeploymentId"));
        error(409, "BUILDER_OPERATION_IN_PROGRESS", () ->
                restored.claim(OWNER, id, 0, "qb-first", hash("first"), first));
        error(409, "IDEMPOTENCY_CONFLICT", () ->
                restored.claim(OWNER, "other", 0, "qb-first", hash("first"), first));
        error(404, "BUILDER_SESSION_NOT_FOUND", () -> restored.snapshot(OWNER, "other"));
        var saved = state(id, 1, "smart");
        store.complete(OWNER, lease, saved, true);
        assertEquals(saved, restored.claim(OWNER, id, 0, "qb-first", hash("first"), first).replay());
        error(409, "IDEMPOTENCY_CONFLICT", () ->
                restored.claim(OWNER, id, 0, "qb-first", hash("changed"), first));
        try (var timing = JdbcTiming.begin()) {
            lease = restored.claim(OWNER, id, 1, "qb-next", hash("next"), next);
            assertEquals(7, timing.statements());
        }
        assertEquals(saved, lease.state());
        store.enqueue(OWNER, id, "later", next);
        store.failOperation(OWNER, lease, 503, "BUILDER_RUNTIME_UNAVAILABLE");
        error(409, "BUILDER_QUEUE_CHANGED", () ->
                restored.claim(OWNER, id, 1, "qb-skip", hash("skip"), next));
        var queue = restored.snapshot(OWNER, id).at("/queue/items");
        assertEquals(2, queue.size());
        assertEquals("failed", queue.at("/0/state").asText());
        assertEquals("later", queue.at("/1/id").asText());
    }

    @Test
    void queuedSendsStayWithinTheAdmissionBudget() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        String id = "admission";
        var first = JSON.createObjectNode().put("action", "start").put("input", "hello")
                .put("builderDeploymentId", UUID.randomUUID().toString()).put("mode", "smart");
        var next = JSON.createObjectNode().put("action", "message").put("input", "continue");
        BuilderStore.Lease lease;
        int initial, continued;
        try (var timing = JdbcTiming.begin()) {
            store.enqueue(OWNER, id, "one", first);
            lease = store.claim(OWNER, id, 0, "qb-one", hash("one"));
            initial = timing.statements();
        }
        assertEquals(first, lease.queuedCommand());
        var saved = state(id, 1, "smart");
        store.complete(OWNER, lease, saved, true);
        try (var timing = JdbcTiming.begin()) {
            store.enqueue(OWNER, id, "two", next);
            lease = new BuilderStore(db).claim(OWNER, id, 1, "qb-two", hash("two"));
            continued = timing.statements();
        }
        assertEquals(next, lease.queuedCommand());
        assertEquals(saved, lease.state());
        assertAll(
                () -> assertTrue(initial > 0 && initial <= 8, "first admission SQL: " + initial),
                () -> assertTrue(continued > 0 && continued <= 9, "next admission SQL: " + continued));
    }

    @Test
    void queueKeepsIdempotencyAcrossFullAndNewSessions() throws Exception {
        var store = new BuilderStore(database());
        var first = JSON.createObjectNode().put("action", "start").put("input", "first");
        var message = JSON.createObjectNode().put("action", "message").put("input", "next");
        store.enqueue(OWNER, "full", "first", first);
        for (int i = 1; i < 20; i++) store.enqueue(OWNER, "full", "m" + i, message);
        store.enqueue(OWNER, "full", "first", first);
        store.enqueue(OWNER, "full", "m1", message);
        error(409, "BUILDER_QUEUE_FULL", () -> store.enqueue(OWNER, "full", "more", message));
        error(409, "IDEMPOTENCY_CONFLICT", () ->
                store.enqueue(OWNER, "full", "m1", message.deepCopy().put("input", "changed")));
        error(409, "IDEMPOTENCY_CONFLICT", () -> store.enqueue(OWNER, "different", "first", first));
        error(404, "BUILDER_SESSION_NOT_FOUND", () -> store.snapshot(OWNER, "different"));
        assertEquals(20, store.snapshot(OWNER, "full").at("/queue/items").size());
        store.enqueue(OWNER, "different", "another", first);
        var lease = store.claim(OWNER, "full", 0, "qb-first", hash("first"));
        error(409, "IDEMPOTENCY_CONFLICT", () ->
                store.claim(OWNER, "different", 0, "qb-first", hash("first")));
        assertEquals(first, lease.queuedCommand());
    }

    @Test
    void queueSurvivesReloadAndOnlyTheHeadCanBeClaimed() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        String id = "one";
        var first =
                JSON.createObjectNode()
                        .put("action", "start")
                        .put("input", "first")
                        .put("mode", "smart")
                        .put("builderDeploymentId", UUID.randomUUID().toString());
        var next = JSON.createObjectNode().put("action", "message").put("input", "next");
        next.putArray("attachments")
                .addObject()
                .put("name", "a.txt")
                .put("contentBase64", "c2VjcmV0");
        store.enqueue(OWNER, id, "a", first);
        store.enqueue(OWNER, id, "b", next);
        var reopened = new BuilderStore(db);
        var snapshot = reopened.snapshot(OWNER, id);
        assertEquals(0, snapshot.path("revision").asInt(-1));
        assertEquals(2, snapshot.at("/queue/items").size());
        assertEquals("smart", snapshot.path("mode").asText());
        assertEquals(first.get("builderDeploymentId"), snapshot.get("builderDeploymentId"));
        assertEquals("next", snapshot.at("/queue/items/1/input").asText());
        assertEquals("a.txt", snapshot.at("/queue/items/1/attachmentNames/0").asText());
        assertFalse(snapshot.toString().contains("c2VjcmV0"));
        assertEquals(1, reopened.queuedSessions(OWNER, 1, 12).items().size());
        error(
                404,
                "BUILDER_SESSION_NOT_FOUND",
                () -> store.snapshot(new WorkspacePrincipal("org", "space", "another"), id));
        error(409, "BUILDER_QUEUE_CHANGED", () -> reopened.claim(OWNER, id, 0, "qb-b", hash("b")));
        var lease = reopened.claim(OWNER, id, 0, "qb-a", hash("a"));
        error(
                409,
                "BUILDER_OPERATION_IN_PROGRESS",
                () -> store.claim(OWNER, id, 0, "qb-a", hash("a")));
        error(409, "BUILDER_OPERATION_IN_PROGRESS", () -> store.removeQueued(OWNER, id, "a"));
        store.complete(OWNER, lease, state(id, 1, "smart"), true);
        store.enqueue(OWNER, id, "a", first);
        assertEquals(1, store.snapshot(OWNER, id).at("/queue/items").size());
        assertNotNull(store.claim(OWNER, id, 0, "qb-a", hash("a")).replay());
        var follow = store.claim(OWNER, id, 1, "qb-b", hash("b"));
        assertEquals(next, follow.queuedCommand());
        store.failOperation(OWNER, follow, 400, "BUILDER_MODEL_FAILED");
        assertEquals("failed", reopened.snapshot(OWNER, id).at("/queue/items/0/state").asText());
        store.enqueue(OWNER, id, "c", next);
        error(409, "BUILDER_QUEUE_CHANGED", () -> store.claim(OWNER, id, 1, "qb-c", hash("c")));
        store.retryQueued(OWNER, id, "b", "d");
        store.retryQueued(OWNER, id, "b", "d");
        store.removeQueued(OWNER, id, "c");
        store.removeQueued(OWNER, id, "c");
        var retry = store.claim(OWNER, id, 1, "qb-d", hash("d"));
        assertEquals(next, retry.queuedCommand());
        store.complete(OWNER, retry, state(id, 2, "smart"), false);
        assertEquals(0, store.queuedSessions(OWNER, 1, 12).items().size());
        assertEquals(0, reopened.snapshot(OWNER, id).at("/queue/items").size());
    }

    @Test
    void queuePagesHaveStableOrderingAndAreScopedToTheirOwner() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        var body = JSON.createObjectNode().put("action", "start").put("input", "first");
        for (String key : List.of("b", "a", "c")) store.enqueue(OWNER, key, key, body);
        var other = new WorkspacePrincipal("org", "other", "user");
        store.enqueue(other, "d", "d", body);
        db.tx(
                c -> {
                    Jdbc.update(c, "UPDATE studio_builder_operation_view SET created_at=42");
                    return null;
                });
        var first = store.queuedSessions(OWNER, 1, 2);
        assertEquals(2, first.items().size());
        assertEquals("a", first.items().at("/0/id").asText());
        assertTrue(first.hasNext());
        var last = store.queuedSessions(OWNER, 2, 2);
        assertEquals(1, last.items().size());
        assertEquals("c", last.items().at("/0/id").asText());
        assertFalse(last.hasNext());
        assertEquals("d", store.queuedSessions(other, 1, 2).items().at("/0/id").asText());
    }

    @Test
    void sessionPreferenceAndReplayRemainIndependent() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        assertEquals("smart", store.preference(OWNER));
        var start = begin(store, "first", 0, "a");
        assertNull(start.state());
        assertNull(start.replay());
        assertTrue(store.list(OWNER).isEmpty());
        error(404, "BUILDER_SESSION_NOT_FOUND", () -> store.get(OWNER, "first"));
        var first = state("first", 1, "step");
        store.complete(OWNER, start, first, true);
        assertEquals("step", store.preference(OWNER));
        assertEquals(first, store.get(OWNER, "first"));
        store.complete(OWNER, begin(store, "second", 0, "b"), state("second", 1, "auto"), true);
        var follow = begin(store, "first", 1, "c");
        assertEquals(first, follow.state());
        var changed = state("first", 2, "step");
        store.complete(OWNER, follow, changed, false);
        var reopened = new BuilderStore(db);
        assertEquals("auto", reopened.preference(OWNER));
        assertEquals(changed, reopened.get(OWNER, "first"));
        var replay = begin(reopened, "first", 0, "a");
        assertEquals(first, replay.replay());
        assertNull(replay.state());
        error(409, "REVISION_CONFLICT", () -> reopened.complete(OWNER, replay, first, true));
        error(409, "REVISION_CONFLICT", () -> begin(reopened, "first", 1, "d"));
        error(409, "IDEMPOTENCY_CONFLICT", () -> begin(reopened, "other", 0, "a"));
        error(
                409,
                "IDEMPOTENCY_CONFLICT",
                () -> reopened.begin(OWNER, "first", 0, "a", hash("different"), "start"));
        assertEquals(2, reopened.list(OWNER).size());
        JsonNode item = reopened.list(OWNER).get(0);
        assertEquals(5, item.size());
        assertEquals("测试助手 🍟", item.path("name").asText());
        assertDoesNotThrow(() -> Instant.parse(item.path("updatedAt").asText()));
        var activity = reopened.activity(OWNER);
        assertEquals(3, activity.size());
        assertFalse(activity.toString().contains("synthetic"));
        activity.forEach(
                entry -> {
                    assertEquals(4, entry.size());
                    assertTrue(
                            entry.has("sessionId")
                                    && entry.has("action")
                                    && entry.has("createdAt"));
                    assertEquals("succeeded", entry.path("status").asText());
                });
    }

    @Test
    void pendingWorkSurvivesRestartAndFailedKeyCannotRerun() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        var prior = state("s", 1, "smart");
        store.complete(OWNER, begin(store, "s", 0, "start"), prior, true);
        var lease = begin(store, "s", 1, "unknown");
        var other = new BuilderStore(db);
        error(409, "BUILDER_OPERATION_IN_PROGRESS", () -> begin(other, "s", 1, "unknown"));
        error(409, "BUILDER_OPERATION_IN_PROGRESS", () -> begin(other, "s", 1, "new"));
        assertEquals(prior, other.get(OWNER, "s"));
        error(409, "INVALID_BUILDER_STATE", () -> store.complete(OWNER, lease, prior, true));
        store.failOperation(OWNER, lease, 502, "BUILDER_MODEL_FAILED");
        error(502, "BUILDER_MODEL_FAILED", () -> begin(other, "s", 1, "unknown"));
        var retry = begin(other, "s", 1, "new");
        assertEquals(prior, retry.state());
        error(409, "REVISION_CONFLICT", () -> store.failOperation(OWNER, lease, 500, "FAILED"));
        other.complete(OWNER, retry, state("s", 2, "step"), true);
        error(502, "BUILDER_MODEL_FAILED", () -> begin(other, "s", 1, "unknown"));
        assertEquals(3, store.activity(OWNER).size());
        assertTrue(store.activity(OWNER).toString().contains("failed"));
    }

    @Test
    void externalTransactionCommitsOrRollsBackEverything() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        var lease = begin(store, "s", 0, "start");
        var data = state("s", 1, "step");
        assertThrows(
                SQLException.class,
                () ->
                        db.tx(
                                c -> {
                                    store.complete(c, OWNER, lease, data, true);
                                    throw new SQLException("synthetic rollback");
                                }));
        assertEquals("smart", store.preference(OWNER));
        assertTrue(store.list(OWNER).isEmpty());
        assertEquals("processing", store.activity(OWNER).path(0).path("status").asText());
        {
            long count =
                    db.read(
                            c ->
                                    Jdbc.number(
                                            Jdbc.one(
                                                    c,
                                                    "SELECT COUNT(*) AS n FROM studio_value_node"),
                                            "n"));
            assertEquals(0, count);
        }
        db.tx(
                c -> {
                    store.complete(c, OWNER, lease, data, true);
                    return null;
                });
        assertEquals("step", store.preference(OWNER));
        assertEquals(data, store.get(OWNER, "s"));
    }

    @Test
    void missingMigrationReturnsExplicitUnavailable() {
        var store = new BuilderStore(new Jdbc(source()));
        error(503, "BUILDER_SCHEMA_REQUIRED", () -> store.list(OWNER));
        error(503, "BUILDER_SCHEMA_REQUIRED", () -> begin(store, "s", 0, "a"));
    }

    @Test
    void lateModelResultCannotReplaceAMoreRecentChoice() throws Exception {
        var store = new BuilderStore(database());
        var slow = begin(store, "first", 0, "a");
        Thread.sleep(5);
        var recent = begin(store, "second", 0, "b");
        assertTrue(recent.startedAt() > slow.startedAt());
        store.complete(OWNER, recent, state("second", 1, "step"), true);
        store.complete(OWNER, slow, state("first", 1, "auto"), true);
        assertEquals("step", store.preference(OWNER));
        assertEquals("auto", store.get(OWNER, "first").path("mode").asText());
    }

    @Test
    void projectedBuilderReceiptsUseRelationalStorage() throws Exception {
        String ddl = script("platform/agent-builder.sql");
        assertFalse(ddl.contains("LONGTEXT"));
        assertTrue(ddl.contains("response_root_id AS response_json"));
        assertEquals(3, ddl.lines().filter(line -> line.startsWith("CREATE TABLE ")).count());
        assertEquals(3, ddl.lines().filter(line -> line.contains(" VIEW ")).count());
    }

    @Test
    void ownerScopesSessionPreferenceReceiptAndActivity() throws Exception {
        var store = new BuilderStore(database());
        var state = state("s", 1, "step");
        store.complete(OWNER, begin(store, "s", 0, "key"), state, true);
        var reserved = begin(store, "s", 1, "next");
        for (var other :
                List.of(
                        new WorkspacePrincipal("different", "space", "user"),
                        new WorkspacePrincipal("org", "different", "user"),
                        new WorkspacePrincipal("org", "space", "different"))) {
            error(404, "BUILDER_SESSION_NOT_FOUND", () -> store.get(other, "s"));
            error(
                    404,
                    "BUILDER_SESSION_NOT_FOUND",
                    () -> store.failOperation(other, reserved, 500, "FAILED"));
            error(
                    404,
                    "BUILDER_SESSION_NOT_FOUND",
                    () -> store.complete(other, reserved, state("s", 2, "auto"), true));
            assertTrue(store.list(other).isEmpty());
            assertTrue(store.activity(other).isEmpty());
            assertEquals("smart", store.preference(other));
            var sameKey = store.begin(other, "s", 0, "key", hash("key"), "start");
            assertNull(sameKey.replay());
            store.complete(other, sameKey, state("s", 1, "auto"), true);
            assertEquals("auto", store.preference(other));
        }
        assertEquals("step", store.preference(OWNER));
        assertEquals(state, store.get(OWNER, "s"));
        assertEquals(2, store.activity(OWNER).size());
        store.complete(OWNER, reserved, state("s", 2, "step"), false);
    }

    @Test
    void simultaneousEditsHaveOnlyOneWinner() throws Exception {
        var db = database();
        var store = new BuilderStore(db);
        store.complete(OWNER, begin(store, "s", 0, "a"), state("s", 1, "step"), true);
        var gate = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var results = new ArrayList<Future<String>>();
            for (String key : List.of("b", "c")) {
                results.add(
                        workers.submit(
                                () -> {
                                    gate.await(10, TimeUnit.SECONDS);
                                    try {
                                        begin(new BuilderStore(db), "s", 1, key);
                                        return "reserved";
                                    } catch (Failure failure) {
                                        assertEquals(409, failure.status);
                                        return failure.getMessage();
                                    }
                                }));
            }
            var outcome = new HashSet<String>();
            for (var result : results) outcome.add(result.get(15, TimeUnit.SECONDS));
            assertEquals(Set.of("reserved", "BUILDER_OPERATION_IN_PROGRESS"), outcome);
            assertEquals(2, store.activity(OWNER).size());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void summaryListsExcludeFailedStartsAndHaveABoundedSize() throws Exception {
        var store = new BuilderStore(database());
        for (int i = 0; i < 52; i++) {
            String id = "session-" + i;
            store.complete(OWNER, begin(store, id, 0, id), state(id, 1, "step"), false);
        }
        var failed = begin(store, "failed", 0, "rejected");
        store.failOperation(OWNER, failed, 502, "BUILDER_MODEL_FAILED");
        var rows = store.list(OWNER);
        assertEquals(50, rows.size());
        assertEquals(50, store.activity(OWNER).size());
        assertTrue(rows.stream().noneMatch(item -> item.path("id").asText().equals("failed")));
        for (int i = 1; i < rows.size(); i++)
            assertFalse(
                    Instant.parse(rows.get(i).path("updatedAt").asText())
                            .isAfter(Instant.parse(rows.get(i - 1).path("updatedAt").asText())));
    }
}
