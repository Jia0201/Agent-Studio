package io.agentstudio.agent.runtime.gateway.storage;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal.Binding;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class RuntimeJournalTest {
    private static final String SESSION = "exec_abc";
    private static final String OWNER = "tenant/space/user";
    private static final String DONE = "session.run_finished";
    private final JdbcDataSource db = new JdbcDataSource();
    private final byte[] key = new byte[32];
    private final String sample = UUID.randomUUID().toString();
    private final byte[] checkpoint = sample.getBytes(StandardCharsets.UTF_8);
    private final Binding binding = new Binding(
            new RuntimeChatSession("chat_abc", SESSION, SESSION, "a", "t", "n", sample,
                    RuntimeKind.PI, Instant.parse("2026-10-17T12:40:05.987654321Z")),
            OWNER,
            new RuntimeAgentSpec("a", "t", "n", "key", "agent", "model", sample, 3, "ws",
                    List.of(), List.of(), Map.of("SKILL.md", sample), JsonNodeFactory.instance.objectNode()));
    private RuntimeJournal journal;

    @BeforeEach void prepare() throws Exception {
        new SecureRandom().nextBytes(key);
        db.setURL("jdbc:h2:mem:runtime_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var input = getClass().getResourceAsStream("/db/runtime/schema.sql");
                var c = db.getConnection(); var s = c.createStatement()) {
            String ddl = new String(input.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin", "");
            for (var sql : ddl.split(";")) if (!sql.isBlank()) s.execute(sql);
        }
        journal = new RuntimeJournal(db, key, 1);
        journal.create(binding);
    }

    @Test void stagedContextMustMatchTheCommittedCiphertextAndOwner() throws Exception {
        class Cache implements RuntimeJournal.ContextCache {
            byte[] value;
            boolean offline;
            int reads;
            @Override public byte[] read(String session) {
                reads++;
                if (offline) throw new IllegalStateException();
                return value;
            }
            @Override public void stage(String session, byte[] data) {
                if (offline) throw new IllegalStateException();
                value = data;
            }
        }
        var cache = new Cache();
        try (var gateway = new RuntimeJournal(db, key, 2, cache)) {
            assertNull(gateway.begin(SESSION, OWNER, "one"));
            gateway.finish(SESSION, "one", DONE, null, checkpoint);
            assertEquals(checkpoint.length + 28, cache.value.length);
            byte[] first = cache.value.clone();
            assertThrows(IllegalStateException.class, () -> gateway.begin(SESSION, "other/space/user", "forbidden"));
            assertArrayEquals(checkpoint, gateway.begin(SESSION, OWNER, "two"));
            gateway.finish(SESSION, "two", DONE, null, new byte[]{42});
            byte[] second = cache.value.clone();
            cache.value = first;
            assertArrayEquals(new byte[]{42}, gateway.begin(SESSION, OWNER, "stale"));
            gateway.finish(SESSION, "stale", "session.run_failed", null, null);
            cache.value = second;
            cache.value[12] ^= 1;
            assertArrayEquals(new byte[]{42}, gateway.begin(SESSION, OWNER, "badTag"));
            gateway.finish(SESSION, "badTag", "session.run_cancelled", null, null);
            cache.offline = true;
            assertArrayEquals(new byte[]{42}, gateway.begin(SESSION, OWNER, "offline"));
            gateway.finish(SESSION, "offline", DONE, null, checkpoint);
            assertArrayEquals(checkpoint, gateway.begin(SESSION, OWNER, "restart"));
            assertTrue(cache.reads >= 6);
        }
    }

    @Test void versionChangeFencesStaleWorkersAndKeepsOnlyCompletedTextWhenChangingRuntime() throws Exception {
        var spec = new RuntimeAgentSpec("b", "t", "n", "key2", "agent", "model2", "new", 3, "different-file-snapshot",
                List.of(), List.of(), Map.of(), JsonNodeFactory.instance.objectNode());
        var input = JsonNodeFactory.instance.objectNode().put("text", "first");
        var answer = JsonNodeFactory.instance.objectNode().put("text", "second");
        journal.admit(SESSION, OWNER, "run", input, input, 0, "a");
        assertThrows(IllegalStateException.class, () -> journal.rebind(SESSION, OWNER, "a", spec,
                RuntimeKind.PI, RuntimeKind.PI.engineId()));
        var end = journal.complete(SESSION, "run", "reply", answer, "session.status_idle", answer, DONE, answer, checkpoint);
        assertThrows(IllegalStateException.class, () -> journal.rebind(SESSION, "other/space/user", "a", spec,
                RuntimeKind.PI, RuntimeKind.PI.engineId()));
        var latest = journal.rebind(SESSION, OWNER, "a", spec, RuntimeKind.PI, RuntimeKind.PI.engineId());
        assertEquals(binding.chat().chatId(), latest.chat().chatId());
        assertEquals(latest, journal.rebind(SESSION, OWNER, "a", spec, RuntimeKind.PI, RuntimeKind.PI.engineId()));
        assertArrayEquals(checkpoint, journal.checkpoint(SESSION, OWNER, end.seq()));
        assertThrows(IllegalStateException.class, () -> journal.admit(SESSION, OWNER, "stale", input, input, 0, "a"));
        journal.admit(SESSION, OWNER, "failed", input.deepCopy().put("text", "exclude"), input, 0, "b");
        journal.finish(SESSION, "failed", "session.run_failed", answer, null);
        var moved = journal.rebind(SESSION, OWNER, "b", binding.spec(), RuntimeKind.GOOGLE_ADK,
                RuntimeKind.GOOGLE_ADK.engineId());
        assertEquals(moved, journal.find(SESSION, OWNER));
        // ADK assigns fresh event and invocation IDs on import. Verify the transferred turn itself.
        var transfer = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(journal.checkpoint(SESSION, OWNER, end.seq()));
        assertEquals(RuntimeKind.GOOGLE_ADK.engineId(), transfer.path("engine").asText());
        var history = transfer.path("history");
        assertEquals(2, history.size());
        assertEquals("user", history.at("/0/content/role").asText());
        assertEquals("first", history.at("/0/content/parts/0/text").asText());
        assertEquals("model", history.at("/1/content/role").asText());
        assertEquals("second", history.at("/1/content/parts/0/text").asText());
        assertEquals(3, journal.messages(SESSION, OWNER, 0, 20).size());
    }

    @Test void hookIsSharedWithinTheWorkspaceAndNeverOverridesAConcurrentChange() {
        String otherUser = "tenant/space/other";
        assertEquals(new RuntimeJournal.CompactionSwitch(true, true), journal.compactionSwitch(OWNER));
        assertEquals(0, journal.compactionHook(OWNER).get("revision").asLong());
        assertEquals(1, journal.setCompactionHook(OWNER, false, 0).get("revision").asLong());
        assertFalse(journal.compactionSwitch(otherUser).enabled());
        assertEquals("HOOK_REVISION_CONFLICT", assertThrows(IllegalStateException.class,
                () -> journal.setCompactionHook(otherUser, true, 0)).getMessage());
        assertTrue(journal.compactionSwitch("tenant/other/user").enabled());
        assertTrue(journal.compactionSwitch("other/space/user").enabled());
        assertEquals(2, journal.setCompactionHook(otherUser, true, 1).get("revision").asLong());
        assertEquals("HOOK_REVISION_CONFLICT", assertThrows(IllegalStateException.class,
                () -> journal.setCompactionHook(OWNER, false, 1)).getMessage());
        assertTrue(journal.compactionSwitch(OWNER).enabled());
    }

    @Test void compactionStatusFollowsTheCommittedOutcomeAndCannotLeakInputs() throws Exception {
        var privatePayload = JsonNodeFactory.instance.objectNode().put("prompt", sample);
        var actor = "tenant/space/colleague";
        journal.begin(SESSION, OWNER, "a");
        assertThrows(IllegalStateException.class,
                () -> journal.startCompaction(SESSION, actor, "a", RuntimeKind.PI, "reply", privatePayload));
        assertTrue(journal.compactionHook(actor).get("records").isEmpty());
        journal.startCompaction(SESSION, OWNER, "a", RuntimeKind.PI, "reply", privatePayload);
        var running = journal.compactionHook(actor).at("/records/0");
        assertEquals("running", running.get("status").asText());
        assertTrue(running.get("finishedAt").isNull());
        assertEquals(SESSION, running.get("sessionId").asText());
        assertEquals("a", running.get("runId").asText());
        assertEquals("pi", running.get("runtime").asText());
        assertEquals(7, running.size());
        assertFalse(running.toString().contains(sample));
        assertTrue(journal.compactionHook("tenant/another/user").get("records").isEmpty());
        assertTrue(journal.compactionHook("another/space/user").get("records").isEmpty());
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("ALTER TABLE runtime_checkpoint ADD CONSTRAINT reject_checkpoint CHECK(checkpoint_seq < 0)");
            assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "a", DONE, null, checkpoint));
            assertEquals("running", journal.compactionHook(actor).at("/records/0/status").asText());
            s.execute("ALTER TABLE runtime_checkpoint DROP CONSTRAINT reject_checkpoint");
        }
        journal.finish(SESSION, "a", DONE, null, checkpoint);
        var done = journal.compactionHook(actor).at("/records/0");
        assertEquals(running.get("id"), done.get("id"));
        assertEquals("succeeded", done.get("status").asText());
        assertFalse(Instant.parse(done.get("finishedAt").asText()).isBefore(Instant.parse(done.get("triggeredAt").asText())));
        for (var status : List.of("failed", "cancelled")) {
            assertArrayEquals(checkpoint, journal.begin(SESSION, OWNER, status));
            journal.startCompaction(SESSION, OWNER, status, RuntimeKind.PI, "reply", privatePayload);
            journal.finish(SESSION, status, "session.run_" + status, null, null);
            var last = journal.compactionHook(actor).at("/records/0");
            assertEquals(status, last.get("status").asText());
            assertTrue(last.get("finishedAt").isTextual());
        }
        journal.begin(SESSION, OWNER, "more");
        for (int i = 0; i < 51; i++)
            journal.startCompaction(SESSION, OWNER, "more", RuntimeKind.PI, "r" + i, privatePayload);
        var page = journal.compactionHook(actor).get("records");
        assertEquals(50, page.size());
        page.forEach(r -> assertEquals("more", r.path("runId").asText()));
    }

    @Test void missingCompactionPolicyRejectsStartupAndAdmission() throws Exception {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("DROP TABLE runtime_compaction_policy");
            assertThrows(IllegalStateException.class, () -> new RuntimeJournal(db, key, 2));
            assertThrows(IllegalStateException.class, () -> journal.compactionSwitch(OWNER));
            assertThrows(IllegalStateException.class, () -> journal.setCompactionHook(OWNER, false, 0));
            assertThrows(IllegalStateException.class, () -> journal.admit(SESSION, OWNER, "blocked", null, null, 0));
            assertFalse(journal.unresolved(SESSION, OWNER, "blocked"));
            assertTrue(journal.list(SESSION, 0, 10).isEmpty());
        }
    }

    @Test void missingCompactionRecordRejectsStartupAndRollsBackCompactionEvent() throws Exception {
        journal.admit(SESSION, OWNER, "active", null, null, 0);
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("DROP TABLE runtime_compaction_record");
            assertThrows(IllegalStateException.class, () -> new RuntimeJournal(db, key, 2));
            assertThrows(IllegalStateException.class, () -> journal.compactionHook(OWNER));
            assertThrows(IllegalStateException.class, () -> journal.startCompaction(
                    SESSION, OWNER, "active", RuntimeKind.PI, "reply", JsonNodeFactory.instance.objectNode()));
            assertEquals(2, journal.list(SESSION, 0, 10).size());
        }
    }

    @Test void admissionReadsTheWorkspaceSwitchOncePerTurnAndKeepsTheAcceptedValue() {
        journal.setCompactionHook("tenant/other/user", false, 0);
        var first = journal.admit(SESSION, OWNER, "first", null, null, 0);
        journal.setCompactionHook("tenant/space/other", false, 0);
        assertEquals(new RuntimeJournal.CompactionSwitch(true, true), first.compaction());
        journal.finish(SESSION, "first", DONE, null, checkpoint);
        var second = journal.admit(SESSION, OWNER, "second", null, null, 0);
        assertEquals(new RuntimeJournal.CompactionSwitch(false, true), second.compaction());
    }

    @Test void brokenPolicySchemaCannotSilentlyEnableCompactionOrAdmitARun() throws Exception {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("ALTER TABLE runtime_compaction_policy RENAME COLUMN enabled TO unavailable");
            assertEquals("RUNTIME_JOURNAL_UNAVAILABLE", assertThrows(IllegalStateException.class,
                    () -> journal.admit(SESSION, OWNER, "failed", null, null, 0)).getMessage());
            assertFalse(journal.unresolved(SESSION, OWNER, "failed"));
            assertTrue(journal.list(SESSION, 0, 10).isEmpty());
        }
    }

    @Test void configuredLeaseDurationAppliesToAdmissionAndRenewal() throws Exception {
        var policy = new RunLeases(3600, 30, 15, 3);
        try (var custom = new RuntimeJournal(journal.orm(), key, 2, null,
                com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(0), policy);
                var c = db.getConnection(); var s = c.createStatement()) {
            var started = JsonNodeFactory.instance.objectNode().put("run_id", "custom");
            var input = custom.admit(SESSION, OWNER, "custom", null, started, 0).input();
            var events = custom.list(SESSION, input.seq(), 10);
            assertEquals(1, events.size());
            assertEquals("session.run_started", events.get(0).type());
            assertEquals(started, events.get(0).payload());
            assertEquals(input.seq() + 1, events.get(0).seq());
            // Older than the packaged lease, still valid under this gateway's policy.
            assertEquals(1, s.executeUpdate("UPDATE runtime_run SET update_time="
                    + "TIMESTAMPADD(SECOND,-180,CURRENT_TIMESTAMP(3)) WHERE run_id='custom'"));
            custom.recoverExpired((id, event) -> fail("active lease"));
            assertTrue(custom.renew(SESSION, "custom"));
            assertTrue(custom.renew(SESSION, "custom"));
            try (var rows = s.executeQuery("SELECT TIMESTAMPDIFF(SECOND,update_time,CURRENT_TIMESTAMP(3))"
                    + " FROM runtime_run WHERE run_id='custom'")) {
                assertTrue(rows.next());
                assertTrue(rows.getLong(1) >= 0 && rows.getLong(1) < 180);
            }
            custom.finish(SESSION, "custom", DONE, null, checkpoint);
            assertFalse(custom.renew(SESSION, "custom"));
        }
    }

    @Test void beginHasTheSameLeaseWithoutAddingAdmissionEvents() throws Exception {
        assertNull(journal.begin(SESSION, OWNER, "direct"));
        assertTrue(journal.list(SESSION, 0, 10).isEmpty());
        assertTrue(journal.renew(SESSION, "direct"));
        try (var c = db.getConnection(); var s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE runtime_run SET update_time='2000-01-01' WHERE run_id='direct'"));
        }
        assertFalse(journal.renew(SESSION, "direct"));
        assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "direct", DONE, null, checkpoint));
        journal.recoverExpired((id, event) -> assertEquals("session.run_failed", event.type()));
        assertFalse(journal.unresolved(SESSION, OWNER, "direct"));
        assertNull(journal.begin(SESSION, OWNER, "next"));
        journal.finish(SESSION, "next", DONE, null, checkpoint);
    }

    @Test void crashRecoveryFencesOldWorkerAndRetainsOnlyCommittedCheckpoint() throws Exception {
        journal.admit(SESSION, OWNER, "prior", null, null, 0);
        journal.finish(SESSION, "prior", DONE, null, checkpoint);
        journal.admit(SESSION, OWNER, "lost", null, null, 0);
        assertTrue(journal.renew(SESSION, "lost"));
        journal.recoverExpired((session, event) -> fail("active lease"));
        assertTrue(journal.unresolved(SESSION, OWNER, "lost"));
        try (var c = db.getConnection(); var s = c.createStatement()) {
            assertEquals(1, s.executeUpdate("UPDATE runtime_run SET update_time='2000-01-01' WHERE run_id='lost'"));
        }
        assertFalse(journal.renew(SESSION, "lost"));
        assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "lost", DONE, null, new byte[]{10}));
        try (var restarted = new RuntimeJournal(db, key, 2)) {
            var recovered = new java.util.ArrayList<String>();
            restarted.recoverExpired((session, event) -> recovered.add(event.payload().path("code").asText()));
            assertEquals(List.of("RUNTIME_RUN_INTERRUPTED"), recovered);
            journal.recoverExpired((session, event) -> fail("duplicate terminal"));
            assertThrows(IllegalStateException.class, () -> journal.admit(SESSION, OWNER, "lost", null, null, 0));
            var next = restarted.admit(SESSION, OWNER, "next", null, null, 0);
            assertArrayEquals(checkpoint, next.checkpoint());
            assertFalse(journal.renew(SESSION, "lost"));
            assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "lost", DONE, null, checkpoint));
            restarted.finish(SESSION, "next", DONE, null, checkpoint);
        }
    }

    @Test void admissionReturnsTheCommittedInputAndSkipsOnlyTheCurrentLocalCheckpoint() {
        var input = JsonNodeFactory.instance.objectNode().put("text", sample);
        var first = journal.admit(SESSION, OWNER, "first", input, null, 0);
        assertFalse(first.reusable());
        assertNull(first.checkpoint());
        var events = journal.list(SESSION, 0, 10);
        assertEquals(2, events.size());
        assertEquals("session.run_started", events.get(1).type());
        assertEquals(events.get(0), first.input());
        assertEquals(first.input(), journal.messages(SESSION, OWNER, 0, 10).get(0));
        var end = journal.finish(SESSION, "first", DONE, null, checkpoint);
        assertEquals("RUNTIME_RUN_DUPLICATE", assertThrows(IllegalStateException.class,
                () -> journal.admit(SESSION, OWNER, "first", input, null, end.seq())).getMessage());
        var next = journal.admit(SESSION, OWNER, "second", input, null, end.seq());
        assertTrue(next.reusable());
        assertNull(next.checkpoint());
        assertEquals(end.seq() + 1, next.input().seq());
        assertEquals(next.input(), journal.list(SESSION, end.seq(), 1).get(0));
        journal.finish(SESSION, "second", DONE, null, new byte[]{42});
        var stale = journal.admit(SESSION, OWNER, "third", input, null, end.seq());
        assertFalse(stale.reusable());
        assertArrayEquals(new byte[]{42}, stale.checkpoint());
    }

    @Test void failedAdmissionRollsBackRunMessageAndBothEvents() throws Exception {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("ALTER TABLE runtime_event ADD CONSTRAINT reject_start CHECK (event_type <> 'session.run_started')");
            assertThrows(IllegalStateException.class, () -> journal.admit(SESSION, OWNER, "first", null, null, 0));
            assertTrue(journal.list(SESSION, 0, 10).isEmpty());
            assertFalse(journal.unresolved(SESSION, OWNER, "first"));
            s.execute("ALTER TABLE runtime_event DROP CONSTRAINT reject_start");
            assertEquals(1, journal.admit(SESSION, OWNER, "first", null, null, 0).input().seq());
        }
    }

    @Test void admissionIncludesPolicyInFiveStatementsAndOneCommit() throws Exception {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            journal.setCompactionHook(OWNER, false, 0);
            s.execute("SET QUERY_STATISTICS TRUE");
            var admission = journal.admit(SESSION, OWNER, "first", null, null, 0);
            assertEquals(new RuntimeJournal.CompactionSwitch(false, true), admission.compaction());
            int statements = 0, commits = 0;
            try (var rs = s.executeQuery("SELECT sql_statement, execution_count FROM information_schema.query_statistics")) {
                while (rs.next()) {
                    String sql = rs.getString(1);
                    if (sql.contains("runtime_")) statements += rs.getInt(2);
                    if (sql.equals("COMMIT")) commits += rs.getInt(2);
                }
            }
            assertEquals(5, statements);
            assertEquals(1, commits);
        }
    }

    @Test void reopensPinnedBindingAndOrdersEventsWithoutTokenPreviewsInTranscript() {
        assertNull(journal.begin(SESSION, OWNER, "run"));
        var body = JsonNodeFactory.instance.objectNode().put("text", sample);
        var first = journal.emit(SESSION, "user.message", "run", null, null, body);
        journal.emit(SESSION, "agent.output.delta", "run", "reply", null, body);
        var last = journal.finish(SESSION, "run", DONE, body, checkpoint);
        journal.close();
        try (var reopened = new RuntimeJournal(db, key, 2)) {
            assertEquals(binding, reopened.find("chat_abc", OWNER));
            assertEquals(binding, reopened.find(SESSION, OWNER));
            assertEquals(1, first.seq());
            assertEquals(3, last.seq());
            assertEquals(List.of(first), reopened.list(SESSION, 0, 1));
            assertEquals(List.of(last), reopened.list(SESSION, 2, 10));
            assertEquals(List.of(first, last), reopened.transcript(SESSION, 0, 2));
            assertArrayEquals(checkpoint, reopened.begin(SESSION, OWNER, "second"));
            reopened.finish(SESSION, "second", "session.run_failed", null, null);
            assertArrayEquals(checkpoint, reopened.begin(SESSION, OWNER, "third"));
            reopened.finish(SESSION, "third", "session.run_cancelled", null, null);
            assertArrayEquals(checkpoint, reopened.begin(SESSION, OWNER, "fourth"));
        }
    }

    @Test void ownershipClosedAndUncertainSessionsRemainFenced() {
        for (String wrong : List.of("other/space/user", "tenant/other/user", "tenant/space/other")) {
            assertNull(journal.find(SESSION, wrong));
            assertNull(journal.find("chat_abc", wrong));
            assertThrows(IllegalStateException.class, () -> journal.closeSession(SESSION, wrong));
            assertThrows(IllegalStateException.class, () -> journal.begin(SESSION, wrong, "r"));
        }
        assertThrows(IllegalStateException.class, () -> journal.create(binding));
        journal.begin(SESSION, OWNER, "first");
        try (var next = new RuntimeJournal(db, key, 2)) {
            assertThrows(IllegalStateException.class, () -> next.begin(SESSION, OWNER, "other"));
            assertThrows(IllegalStateException.class, () -> next.closeSession(SESSION, OWNER));
            journal.finish(SESSION, "first", DONE, null, checkpoint);
            assertThrows(IllegalStateException.class, () -> next.begin(SESSION, OWNER, "first"));
            next.begin(SESSION, OWNER, "second");
            assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "first", DONE, null, checkpoint));
            assertThrows(IllegalStateException.class, () ->
                    journal.emit(SESSION, "user.message", "first", null, null, null));
            next.finish(SESSION, "second", DONE, null, checkpoint);
            next.closeSession(SESSION, OWNER);
            assertThrows(IllegalStateException.class, () -> journal.begin(SESSION, OWNER, "third"));
            assertEquals(2, next.list(SESSION, 0, 10).size());
        }
    }

    @Test void racingWritersHaveOneWinnerAndCannotOverwriteTerminal() throws Exception {
        var workers = Executors.newFixedThreadPool(2);
        var gate = new CyclicBarrier(2);
        try (var other = new RuntimeJournal(db, key, 2)) {
            var one = workers.submit(() -> admit(gate, journal, "left"));
            var two = workers.submit(() -> admit(gate, other, "right"));
            var a = one.get(15, TimeUnit.SECONDS);
            var b = two.get(15, TimeUnit.SECONDS);
            assertNotEquals(a == null, b == null);
            var run = a == null ? b : a;
            var emit = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return journal.emit(SESSION, "tool.call", run, null, null, null);
            });
            var concurrent = workers.submit(() -> {
                gate.await(10, TimeUnit.SECONDS);
                return other.emit(SESSION, "tool.call", run, null, null, null);
            });
            assertEquals(3, emit.get(15, TimeUnit.SECONDS).seq() + concurrent.get(15, TimeUnit.SECONDS).seq());
            assertEquals(3, other.finish(SESSION, run, DONE, null, checkpoint).seq());
            assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, run, DONE, null, checkpoint));
            assertEquals(3, journal.list(SESSION, 0, 10).size());
        } finally {
            workers.shutdownNow();
        }
    }

    private static String admit(CyclicBarrier gate, RuntimeJournal candidate, String run) throws Exception {
        gate.await(10, TimeUnit.SECONDS);
        try {
            candidate.begin(SESSION, OWNER, run);
            return run;
        } catch (IllegalStateException denied) {
            assertEquals("RUNTIME_SESSION_BUSY", denied.getMessage());
            return null;
        }
    }

    @Test void aRejectedTerminalRollsBackItsEventCheckpointAndFenceRelease() throws Exception {
        journal.begin(SESSION, OWNER, "first");
        assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "first", DONE, null, null));
        assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "first", DONE, null,
                new byte[4 * 1024 * 1024 + 1]));
        assertThrows(IllegalStateException.class, () -> journal.emit(SESSION, DONE, "first", null, null, null));
        assertThrows(IllegalStateException.class, () ->
                journal.finish(SESSION, "first", "session.run_failed", null, checkpoint));
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("ALTER TABLE runtime_run ADD CONSTRAINT reject_final CHECK (terminal_seq IS NULL)");
            assertThrows(IllegalStateException.class, () -> journal.finish(SESSION, "first", DONE, null, checkpoint));
            assertTrue(journal.list(SESSION, 0, 10).isEmpty());
            assertThrows(IllegalStateException.class, () -> journal.begin(SESSION, OWNER, "second"));
            s.execute("ALTER TABLE runtime_run DROP CONSTRAINT reject_final");
            assertEquals(1, journal.finish(SESSION, "first", "session.run_failed", null, null).seq());
            assertNull(journal.begin(SESSION, OWNER, "second"));
        }
    }

    @Test void encryptionBindsOwnerSequenceAndCipherPurposeAndFailsClosed() throws Exception {
        journal.begin(SESSION, OWNER, "first");
        var body = JsonNodeFactory.instance.objectNode().put("text", sample);
        journal.emit(SESSION, "tool.call", "first", null, null, body);
        journal.finish(SESSION, "first", DONE, body, checkpoint);
        try (var wrong = new RuntimeJournal(db, new byte[32], 2)) {
            assertThrows(IllegalStateException.class, () -> wrong.find(SESSION, OWNER));
            assertThrows(IllegalStateException.class, () -> wrong.list(SESSION, 0, 1));
            assertThrows(IllegalStateException.class, () -> wrong.begin(SESSION, OWNER, "second"));
        }
        try (var c = db.getConnection(); var s = c.createStatement()) {
            try (var rows = s.executeQuery("SELECT s.binding_cipher,p.checkpoint_cipher,e.event_cipher"
                    + " FROM runtime_session s JOIN runtime_event e ON s.id=e.session_key"
                    + " JOIN runtime_checkpoint p ON p.session_key=s.id")) {
                while (rows.next()) {
                    for (int i = 1; i <= 3; i++) {
                        assertFalse(new String(rows.getBytes(i), StandardCharsets.ISO_8859_1).contains(sample));
                    }
                }
            }
            s.execute("UPDATE runtime_event SET event_cipher=(SELECT event_cipher FROM runtime_event"
                    + " WHERE event_seq=1) WHERE event_seq=2");
            assertThrows(IllegalStateException.class, () -> journal.list(SESSION, 1, 2));
            s.execute("UPDATE runtime_checkpoint SET checkpoint_cipher=(SELECT binding_cipher FROM runtime_session)");
            assertThrows(IllegalStateException.class, () -> journal.begin(SESSION, OWNER, "second"));
            try (var rs = s.executeQuery("SELECT COUNT(*) FROM runtime_run")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    @Test void pageBudgetLeavesNextEventAtAResumableCursor() {
        journal.begin(SESSION, OWNER, "r");
        var payload = JsonNodeFactory.instance.objectNode().put("text", "x".repeat(4 * 1024 * 1024));
        journal.emit(SESSION, "agent.message", "r", null, null, payload);
        journal.finish(SESSION, "r", DONE, payload, checkpoint);
        var first = journal.page(SESSION, 0, 1000, false);
        assertEquals(1, first.events().size());
        assertTrue(first.more());
        var rest = journal.page(SESSION, first.events().get(0).seq(), 1000, false);
        assertEquals(1, rest.events().size());
        assertFalse(rest.more());
        assertEquals(DONE, rest.events().get(0).type());
    }

    @Test void validationUsesRedactedFailuresAndDisallowsUseAfterClose() {
        assertThrows(IllegalStateException.class, () -> new RuntimeJournal(db, new byte[31], 1));
        assertThrows(IllegalStateException.class, () -> new RuntimeJournal(db, key, 0));
        assertThrows(IllegalStateException.class, () -> new RuntimeJournal(db, key, 1024));
        assertThrows(IllegalStateException.class, () -> journal.begin(SESSION, OWNER, ""));
        assertThrows(IllegalStateException.class, () -> journal.create(
                new Binding(binding.chat(), " ", binding.spec())));
        journal.close();
        assertThrows(IllegalStateException.class, () -> journal.find(SESSION, OWNER));
    }

    @Test void pinnedDefinitionAndEventPreserveTypedValuesAndAbsentDefinition() {
        var definition = JsonNodeFactory.instance.objectNode().put("temperature", 0.0)
                .put("useTools", false).put("label", "").put("steps", 0)
                .put("max", Long.MAX_VALUE).put("count", 0L)
                .put("small", (short) 1).put("big", new BigInteger("999999999999999999999999999"))
                .put("ratio", 0.5f).put("a/b~c", new BigDecimal("0.1000000000000000000000000000100"));
        definition.putArray("items").addNull().add(false).add(new BigDecimal("1.00000000000000001"))
                .addObject().put("nested", new BigInteger("7"));
        var pinned = withDefinition("typed", definition);
        var absent = withDefinition("absent", null);
        var explicitNull = withDefinition("null", JsonNodeFactory.instance.nullNode());
        for (var item : List.of(pinned, absent, explicitNull)) {
            journal.create(item);
            assertEquals(item, journal.find(item.chat().chatId(), OWNER));
        }
        assertEquals("0.1000000000000000000000000000100",
                journal.find("exec_typed", OWNER).spec().rawDefinition().get("a/b~c").asText());
        journal.begin(SESSION, OWNER, "r");
        var event = journal.emit(SESSION, "tool.result", "r", "reply", "source", definition);
        assertEquals(event, journal.list(SESSION, 0, 1).get(0));
    }

    private static Binding withDefinition(String suffix, JsonNode definition) {
        return new Binding(new RuntimeChatSession("chat_" + suffix, "exec_" + suffix, "exec_" + suffix,
                "a", "t", "n", "", RuntimeKind.AGENTSCOPE, Instant.now()), OWNER,
                new RuntimeAgentSpec("a", "t", "n", "key", "agent", "model", "test", 1, "ws",
                        List.of(), List.of(), Map.of(), definition));
    }

    @Test void completeCommitsOneOrderedOutcomeAndRetainsLastSuccessAcrossFailureAndCancellation() {
        var answer = JsonNodeFactory.instance.objectNode().put("text", sample);
        var result = JsonNodeFactory.instance.objectNode().put("run_id", "first");
        var terminal = JsonNodeFactory.instance.objectNode().put("status", "succeeded").put("output", sample);
        journal.begin(SESSION, OWNER, "first");
        journal.emit(SESSION, "user.message", "first", null, null, null);
        var end = journal.complete(SESSION, "first", "reply", answer, "session.status_idle",
                result, DONE, terminal, checkpoint);
        assertEquals(4, end.seq());
        assertThrows(IllegalStateException.class, () -> journal.complete(
                SESSION, "first", "reply", answer, "session.status_idle", result, DONE, terminal, checkpoint));

        assertArrayEquals(checkpoint, journal.begin(SESSION, OWNER, "second"));
        assertThrows(IllegalStateException.class, () -> journal.complete(
                SESSION, "first", "reply", answer, "session.status_idle", result, DONE, terminal, checkpoint));
        var failure = journal.complete(SESSION, "second", null, null, "session.error",
                null, "session.run_failed", null, null);
        assertEquals(6, failure.seq());
        assertArrayEquals(checkpoint, journal.begin(SESSION, OWNER, "third"));
        var cancelled = journal.complete(SESSION, "third", null, null, "session.interrupted",
                null, "session.run_cancelled", null, null);
        assertEquals(8, cancelled.seq());

        try (var reopened = new RuntimeJournal(db, key, 2)) {
            var events = reopened.transcript(SESSION, 1, 100);
            assertEquals(List.of("agent.message", "session.status_idle", DONE, "session.error",
                    "session.run_failed", "session.interrupted", "session.run_cancelled"),
                    events.stream().map(e -> e.type()).toList());
            for (int i = 0; i < events.size(); i++) assertEquals(2 + i, events.get(i).seq());
            assertEquals("reply", events.get(0).replyId());
            assertTrue(answer.equals(events.get(0).payload()));
            assertEquals(result, events.get(1).payload());
            assertEquals(end, events.get(2));
            assertTrue(terminal.equals(end.payload()));
            assertArrayEquals(checkpoint, reopened.begin(SESSION, OWNER, "fourth"));
        }
    }

    @Test void completeRollsBackAnswerOutcomeTerminalAndOwnershipTogether() throws Exception {
        var answer = JsonNodeFactory.instance.objectNode().put("text", sample);
        journal.begin(SESSION, OWNER, "r");
        journal.emit(SESSION, "user.message", "r", null, null, null);
        assertThrows(IllegalStateException.class, () -> journal.complete(SESSION, "r", "reply",
                null, "session.status_idle", null, DONE, null, checkpoint));
        assertThrows(IllegalStateException.class, () -> journal.complete(SESSION, "r", "reply",
                answer, "session.error", null, DONE, null, checkpoint));
        assertThrows(IllegalStateException.class, () -> journal.complete(SESSION, "r", "reply",
                answer, "session.error", null, "session.run_failed", null, null));
        assertThrows(IllegalStateException.class, () -> journal.complete(SESSION, "r", null,
                null, "session.interrupted", null, "session.run_cancelled", null, checkpoint));
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.execute("ALTER TABLE runtime_session ADD CONSTRAINT fail_checkpoint CHECK (checkpoint_seq=0)");
            assertThrows(IllegalStateException.class, () -> journal.complete(SESSION, "r", "reply",
                    answer, "session.status_idle", null, DONE, null, checkpoint));
            assertTrue(journal.list(SESSION, 1, 10).isEmpty());
            assertEquals(1, journal.messages(SESSION, OWNER, 0, 10).size());
            assertNull(journal.checkpoint(SESSION, OWNER, 4));
            assertThrows(IllegalStateException.class, () -> journal.begin(SESSION, OWNER, "second"));
            try (var rs = s.executeQuery("SELECT terminal_seq FROM runtime_run")) {
                assertTrue(rs.next());
                assertNull(rs.getObject(1));
            }
            s.execute("ALTER TABLE runtime_session DROP CONSTRAINT fail_checkpoint");
            var end = journal.complete(SESSION, "r", null, null, "session.error", null,
                    "session.run_failed", null, null);
            assertEquals(3, end.seq());
            assertNull(journal.begin(SESSION, OWNER, "second"));
        }
    }

    @Test void historyPagesRequireOwnershipAndRetainOnlyTheLatestSuccessfulCheckpoint() throws Exception {
        var answer = JsonNodeFactory.instance.objectNode().put("text", sample);
        assertNull(journal.begin(SESSION, OWNER, "first"));
        assertTrue(journal.unresolved(SESSION, OWNER, "first"));
        assertFalse(journal.unresolved(SESSION, OWNER, "second"));
        journal.emit(SESSION, "user.message", "first", null, null, answer);
        journal.emit(SESSION, "agent.output.delta", "first", null, null, answer);
        journal.emit(SESSION, "tool.call", "first", null, null, answer);
        var first = journal.complete(SESSION, "first", "a", answer, "session.status_idle",
                null, DONE, null, checkpoint);
        assertFalse(journal.unresolved(SESSION, OWNER, "first"));
        assertArrayEquals(checkpoint, journal.checkpoint(SESSION, OWNER, first.seq()));
        assertArrayEquals(checkpoint, journal.begin(SESSION, OWNER, "second"));
        for (var wrong : List.of("t/space/user", "tenant/s/user", "tenant/space/u")) {
            assertNull(journal.history(SESSION, wrong));
            assertFalse(journal.unresolved(SESSION, wrong, "second"));
            assertThrows(IllegalStateException.class, () -> journal.messages(SESSION, wrong, 0, 10));
            assertThrows(IllegalStateException.class, () -> journal.checkpoint(SESSION, wrong, first.seq()));
        }
        journal.emit(SESSION, "user.message", "second", null, null, answer);
        journal.complete(SESSION, "second", null, null, "session.error", null, "session.run_failed", null, null);
        assertArrayEquals(checkpoint, journal.checkpoint(SESSION, OWNER, first.seq()));
        assertArrayEquals(checkpoint, journal.begin(SESSION, OWNER, "third"));
        journal.emit(SESSION, "user.message", "third", null, null, answer);
        byte[] replacement = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        var third = journal.complete(SESSION, "third", "b", answer, "session.status_idle",
                null, DONE, null, replacement);
        journal.closeSession(SESSION, OWNER);
        assertEquals(binding, journal.history(SESSION, OWNER));
        assertNull(journal.history(binding.chat().chatId(), OWNER));
        assertNull(journal.checkpoint(SESSION, OWNER, first.seq()));
        assertArrayEquals(replacement, journal.checkpoint(SESSION, OWNER, third.seq()));
        try (var c = db.getConnection(); var s = c.createStatement();
                var rows = s.executeQuery("SELECT p.checkpoint_seq,s.checkpoint_seq"
                        + " FROM runtime_checkpoint p JOIN runtime_session s ON p.session_key=s.id")) {
            assertTrue(rows.next());
            assertEquals(third.seq(), rows.getLong(1));
            assertEquals(third.seq(), rows.getLong(2));
            assertFalse(rows.next());
        }
        var page = journal.messagePage(SESSION, OWNER, 0, 3);
        assertTrue(page.more());
        assertEquals(List.of(11L, 10L, 7L), page.events().stream().map(e -> e.seq()).toList());
        var rest = journal.messagePage(SESSION, OWNER, 7, 2);
        assertFalse(rest.more());
        assertEquals(List.of(4L, 1L), rest.events().stream().map(e -> e.seq()).toList());
        assertTrue(journal.messages(SESSION, OWNER, 1, 2).isEmpty());
        assertTrue(journal.page(SESSION, 0, 2, true).more());
        assertEquals(List.of(1L, 3L), journal.page(SESSION, 0, 2, true).events().stream().map(e -> e.seq()).toList());
        assertFalse(journal.page(SESSION, 12, 1, false).more());
        assertThrows(IllegalStateException.class, () -> journal.messages(SESSION, OWNER, -1, 10));
        assertThrows(IllegalStateException.class, () -> journal.checkpoint(SESSION, OWNER, 0));
    }

    @Test void invalidOrMissingCheckpointRejectsReadsAndRollsBackAdmission() throws Exception {
        var answer = JsonNodeFactory.instance.objectNode().put("text", sample);
        journal.begin(SESSION, OWNER, "first");
        journal.emit(SESSION, "user.message", "first", null, null, answer);
        journal.emit(SESSION, "tool.call", "first", null, null, answer);
        var end = journal.complete(SESSION, "first", "reply", answer, "session.status_idle", null, DONE, null, checkpoint);
        try (var c = db.getConnection(); var s = c.createStatement()) {
            assertArrayEquals(checkpoint, journal.checkpoint(SESSION, OWNER, end.seq()));
            assertEquals(2, journal.messages(SESSION, OWNER, 0, 20).size());
            assertVerificationCounts(s, 0, 0, 0, 0);
            assertEquals(1, s.executeUpdate("UPDATE runtime_checkpoint SET checkpoint_cipher=X'01'"));
            assertVerificationCounts(s, 0, 0, 0, 1);
            assertRejectedCheckpoint(end.seq(), "invalid");
            assertEquals(1, s.executeUpdate("DELETE FROM runtime_checkpoint"));
            assertVerificationCounts(s, 0, 0, 1, 0);
            assertRejectedCheckpoint(end.seq(), "missing");
        }
    }

    private void assertRejectedCheckpoint(long sequence, String run) {
        assertThrows(IllegalStateException.class, () -> journal.checkpoint(SESSION, OWNER, sequence));
        assertThrows(IllegalStateException.class, () -> journal.admit(SESSION, OWNER, run, null, null, 0));
        assertFalse(journal.unresolved(SESSION, OWNER, run));
        assertTrue(journal.list(SESSION, sequence, 10).isEmpty());
    }

    private void assertVerificationCounts(java.sql.Statement statement, int... expected) throws Exception {
        try (var input = getClass().getResourceAsStream("/db/runtime/verify-messages-checkpoints.sql")) {
            assertNotNull(input);
            int i = 0;
            for (var command : new String(input.readAllBytes(), StandardCharsets.UTF_8).split(";")) {
                if (command.isBlank()) continue;
                try (var row = statement.executeQuery(command)) {
                    assertTrue(row.next());
                    assertEquals(expected[i++], row.getInt(1));
                }
            }
            assertEquals(expected.length, i);
        }
    }
}
