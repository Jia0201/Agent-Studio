package io.agentstudio.agent.runtime.gateway.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import javax.sql.DataSource;

/** Durable execution store. The gateway must authorize the session before exposing event cursors. */
public final class RuntimeJournal implements RuntimeEventSink, AutoCloseable {
    private static final int PAGE_BYTES = 8 * 1024 * 1024;
    private static final int CHECKPOINT_LIMIT = 4 * 1024 * 1024;
    private static final String SUCCESS = "session.run_finished";
    private static final Set<String> TERMINALS = Set.of(SUCCESS, "session.run_failed", "session.run_cancelled");
    private final DataSource ds;
    private final JournalCipher cipher;
    private final JournalIds ids;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;

    public record Binding(RuntimeChatSession chat, String owner, RuntimeAgentSpec spec) {
        @Override public String toString() { return "Binding[protected]"; }
    }

    private record Frozen(String runtime, String engine, String runtimeSessionId, String title,
            String createdAt, RuntimeAgentSpec spec, JournalTree definition) {}

    private static RuntimeAgentSpec withDefinition(RuntimeAgentSpec spec, JsonNode definition) {
        return new RuntimeAgentSpec(spec.id(), spec.tenant(), spec.namespace(), spec.agentKey(),
                spec.displayName(), spec.modelId(), spec.systemPrompt(), spec.maxIters(), spec.workspaceId(),
                spec.skills(), spec.mcpServers(), spec.definitionFiles(), definition);
    }

    private record Body(String replyId, String source, String occurredAt, JournalTree payload) {}

    private record Scope(long key, String session, String chat, String owner) {
        static Scope from(ResultSet row) throws SQLException {
            return new Scope(row.getLong("id"), row.getString("session_id"), row.getString("chat_id"),
                    HexFormat.of().formatHex(row.getBytes("owner_hash")));
        }

        String context() {
            return key + "/" + session + "/" + chat + "/" + owner;
        }
    }

    public RuntimeJournal(DataSource ds, byte[] key, int workerId) {
        if (ds == null) throw new IllegalStateException("RUNTIME_DATASOURCE_REQUIRED");
        this.ds = ds;
        ids = new JournalIds(workerId);
        cipher = new JournalCipher(key);
    }

    public void create(Binding binding) {
        tx(c -> {
            var chat = binding.chat();
            var spec = binding.spec();
            validateId(chat.sessionId());
            validateId(chat.chatId());
            if (chat.sessionId().equals(chat.chatId()) || !chat.agentId().equals(spec.id())
                    || !chat.tenant().equals(spec.tenant()) || !chat.namespace().equals(spec.namespace()))
                throw new Rejected("RUNTIME_BINDING_INVALID");
            byte[] owner = ownerHash(binding.owner());
            var scope = new Scope(ids.next(), chat.sessionId(), chat.chatId(), HexFormat.of().formatHex(owner));
            var frozen = new Frozen(chat.runtimeKind().id(), chat.engineId(), chat.runtimeSessionId(),
                    chat.title(), chat.createdAt().toString(), withDefinition(spec, null), JournalTree.of(spec.rawDefinition()));
            update(c, "INSERT INTO runtime_session(id,session_id,chat_id,owner_hash,binding_cipher)"
                    + " VALUES (?,?,?,?,?)", scope.key, scope.session, scope.chat, owner,
                    cipher.encode(frozen, "binding", scope.context()));
            return null;
        });
    }

    public Binding find(String id, String owner) {
        var found = binding(id, owner, false);
        return found == null ? null : found.binding();
    }

    /** Read-only ownership recovery. Never attach this handle to a live engine. */
    public Binding history(String sessionId, String owner) {
        var found = historyHead(sessionId, owner);
        return found == null ? null : found.binding();
    }

    public record HistoryHead(Binding binding, long lastSequence) {}

    public HistoryHead historyHead(String sessionId, String owner) {
        return binding(sessionId, owner, true);
    }

    private HistoryHead binding(String id, String owner, boolean history) {
        return query(c -> {
            validateId(id);
            try (var q = prepare(c, "SELECT id,session_id,chat_id,owner_hash,binding_cipher,last_seq FROM runtime_session"
                    + " WHERE (session_id=? OR chat_id=?) AND owner_hash=?", id, id, ownerHash(owner));
                    var rs = q.executeQuery()) {
                if (!rs.next()) return null;
                var scope = Scope.from(rs);
                if (history && !id.equals(scope.session)) return null;
                var f = cipher.decode(rs.getBytes("binding_cipher"), Frozen.class, "binding", scope.context());
                long last = rs.getLong("last_seq");
                var runtime = RuntimeKind.parse(f.runtime);
                if (rs.next() || (!history && !runtime.engineId().equals(f.engine)
                        && !(runtime == RuntimeKind.PI && RuntimeKind.NATIVE_PI.equals(f.engine))))
                    throw new Rejected("RUNTIME_BINDING_MISMATCH");
                var chat = new RuntimeChatSession(scope.chat, scope.session, f.runtimeSessionId,
                        f.spec.id(), f.spec.tenant(), f.spec.namespace(), f.title, runtime, Instant.parse(f.createdAt), f.engine);
                var spec = withDefinition(f.spec, f.definition == null ? null : f.definition.restore());
                return new HistoryHead(new Binding(chat, owner, spec), last);
            }
        });
    }

    public boolean unresolved(String sessionId, String owner, String runId) {
        return query(c -> {
            validateId(sessionId);
            validateId(runId);
            try (var q = prepare(c, "SELECT s.id FROM runtime_session s JOIN runtime_run r"
                    + " ON r.session_key=s.id AND r.run_id=s.active_run_id"
                    + " WHERE s.session_id=? AND s.owner_hash=? AND s.active_run_id=? AND r.terminal_seq IS NULL",
                    sessionId, ownerHash(owner), runId); var rs = q.executeQuery()) {
                return rs.next();
            }
        });
    }

    public record Page(List<RuntimeEvent> events, boolean more) {
        public Page { events = List.copyOf(events); }
        @Override public String toString() { return "Page[size=" + events.size() + ",more=" + more + "]"; }
    }

    public Page page(String sessionId, long after, int limit, boolean transcript) {
        String select = "SELECT e.id,e.event_seq,OCTET_LENGTH(e.event_cipher) AS bytes_used"
                + " FROM runtime_session s JOIN runtime_event e ON s.id=e.session_key"
                + " WHERE s.session_id=? AND e.event_seq>?"
                + (transcript ? " AND e.event_type<>'agent.output.delta'" : "")
                + " ORDER BY e.event_seq LIMIT ?";
        int size = limit <= 0 ? 200 : Math.min(limit, 1000);
        return query(c -> read(c, select, sessionId, after, size, false));
    }

    public List<RuntimeEvent> messages(String sessionId, String owner, long before, int limit) {
        return messagePage(sessionId, owner, before, limit).events();
    }

    /** Newest first. A zero cursor starts a page. Resume strictly before the oldest message returned. */
    public Page messagePage(String sessionId, String owner, long before, int limit) {
        if (before < 0) throw new Rejected("RUNTIME_CURSOR_INVALID");
        String select = "SELECT e.id,e.event_seq,OCTET_LENGTH(e.event_cipher) AS bytes_used"
                + " FROM runtime_message m JOIN runtime_event e"
                + " ON e.id=m.id AND e.session_key=m.session_key AND e.event_seq=m.event_seq"
                + " AND e.event_type=m.message_type WHERE m.session_key=? AND m.event_seq<?"
                + " AND m.message_type IN ('user.message','agent.message') ORDER BY m.event_seq DESC LIMIT ?";
        return tx(c -> {
            validateId(sessionId);
            try (var q = prepare(c, "SELECT id FROM runtime_session WHERE session_id=? AND owner_hash=?",
                    sessionId, ownerHash(owner)); var rows = q.executeQuery()) {
                if (!rows.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                return read(c, select, rows.getLong("id"), before == 0 ? Long.MAX_VALUE : before,
                        limit <= 0 ? 50 : Math.min(limit, 200), true);
            }
        });
    }

    /** Internal inspection only. Callers clear returned bytes. Older messages outlive their checkpoints. */
    public byte[] checkpoint(String sessionId, String owner, long seq) {
        if (seq <= 0) throw new Rejected("RUNTIME_CURSOR_INVALID");
        return query(c -> {
            validateId(sessionId);
            try (var q = prepare(c, "SELECT s.id,s.session_id,s.chat_id,s.owner_hash,s.checkpoint_seq,"
                    + "s.checkpoint_cipher,p.checkpoint_seq AS stored_seq,p.checkpoint_cipher AS stored_cipher"
                    + " FROM runtime_session s LEFT JOIN runtime_checkpoint p ON p.session_key=s.id"
                    + " WHERE s.session_id=? AND s.owner_hash=?", sessionId, ownerHash(owner));
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                if (rs.getLong("checkpoint_seq") != seq) return null;
                return openCheckpoint(Scope.from(rs), seq, rs);
            }
        });
    }

    private byte[] openCheckpoint(Scope scope, long seq, ResultSet rs) throws Exception {
        long stored = rs.getLong("stored_seq");
        boolean legacy = rs.wasNull();
        if (!legacy && stored != seq) throw new Rejected("RUNTIME_CHECKPOINT_INVALID");
        byte[] bytes = rs.getBytes(legacy ? "checkpoint_cipher" : "stored_cipher");
        if (seq == 0 && legacy && bytes == null) return null;
        if (seq <= 0 || bytes == null || bytes.length <= 28 || bytes.length > CHECKPOINT_LIMIT + 28)
            throw new Rejected("RUNTIME_CHECKPOINT_INVALID");
        return cipher.open(bytes, "checkpoint", scope.context(), Long.toString(seq));
    }

    public record Admission(RuntimeEvent input, byte[] checkpoint, boolean reusable) {
        @Override public String toString() { return "Admission[protected]"; }
    }

    /** The input and start event must be visible together with the run fence, never before commit.
     * A positive hint identifies this session's last locally committed native state. */
    public Admission admit(String sessionId, String owner, String runId, JsonNode input, JsonNode started,
            long cachedSequence) {
        return reserve(sessionId, owner, runId, List.of(new Pending("user.message", null, null, input),
                new Pending("session.run_started", null, null, started)), cachedSequence);
    }

    /** A crash retains the active run reservation. Recovery must never infer that a tool did not run. */
    public byte[] begin(String sessionId, String owner, String runId) {
        return reserve(sessionId, owner, runId, List.of(), 0).checkpoint();
    }

    private Admission reserve(String sessionId, String owner, String runId, List<Pending> events,
            long cachedSequence) {
        return tx(c -> {
            validateId(runId);
            try (var q = prepare(c, "SELECT s.id,s.session_id,s.chat_id,s.owner_hash,s.active_run_id,s.is_closed,"
                    + "s.last_seq,s.checkpoint_seq,s.checkpoint_cipher,p.checkpoint_seq AS stored_seq,"
                    + "CASE WHEN p.checkpoint_seq=? AND p.checkpoint_seq>0 THEN NULL ELSE p.checkpoint_cipher END"
                    + " AS stored_cipher,EXISTS (SELECT 1 FROM runtime_run r"
                    + " WHERE r.session_key=s.id AND r.run_id=?) AS duplicate_run FROM runtime_session s"
                    + " LEFT JOIN runtime_checkpoint p ON p.session_key=s.id"
                    + " WHERE s.session_id=? AND s.owner_hash=? FOR UPDATE", cachedSequence, runId,
                    sessionId, ownerHash(owner));
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                if (rs.getBoolean("is_closed")) throw new Rejected("RUNTIME_SESSION_CLOSED");
                if (rs.getString("active_run_id") != null) throw new Rejected("RUNTIME_SESSION_BUSY");
                if (rs.getBoolean("duplicate_run")) throw new Rejected("RUNTIME_RUN_DUPLICATE");
                var scope = Scope.from(rs);
                long version = rs.getLong("checkpoint_seq");
                boolean reusable = cachedSequence > 0 && version == cachedSequence
                        && rs.getLong("stored_seq") == version;
                long last = rs.getLong("last_seq");
                update(c, "INSERT INTO runtime_run(id,session_key,run_id) VALUES (?,?,?)", ids.next(), scope.key, runId);
                var written = events.isEmpty() ? List.<RuntimeEvent>of() : insertEvents(c, scope, runId, last, events);
                update(c, "UPDATE runtime_session SET active_run_id=?,last_seq=? WHERE id=?",
                        runId, Math.addExact(last, written.size()), scope.key);
                return new Admission(written.isEmpty() ? null : written.get(0),
                        reusable ? null : openCheckpoint(scope, version, rs), reusable);
            }
        });
    }

    public void closeSession(String sessionId, String owner) {
        tx(c -> {
            try (var q = prepare(c, "SELECT id,is_closed,active_run_id FROM runtime_session"
                    + " WHERE session_id=? AND owner_hash=? FOR UPDATE", sessionId, ownerHash(owner));
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                if (rs.getString("active_run_id") != null) throw new Rejected("RUNTIME_SESSION_BUSY");
                if (!rs.getBoolean("is_closed"))
                    update(c, "UPDATE runtime_session SET is_closed=1 WHERE id=?", rs.getLong("id"));
            }
            return null;
        });
    }

    private record Pending(String type, String replyId, String source, JsonNode payload) {
        @Override public String toString() { return "Pending[protected]"; }
    }

    /** Publish a completed turn only when the entire outcome and checkpoint have been committed. */
    public RuntimeEvent complete(String sessionId, String runId, String replyId, JsonNode answer,
            String outcomeType, JsonNode outcome, String terminalType, JsonNode terminal, byte[] checkpoint) {
        checkTerminal(terminalType, checkpoint);
        String expected = switch (terminalType) {
            case SUCCESS -> "session.status_idle";
            case "session.run_failed" -> "session.error";
            case "session.run_cancelled" -> "session.interrupted";
            default -> throw new Rejected("RUNTIME_TERMINAL_INVALID");
        };
        boolean success = SUCCESS.equals(terminalType);
        if (!expected.equals(outcomeType) || success != (answer != null) || (success && answer.isNull()))
            throw new Rejected("RUNTIME_TERMINAL_INVALID");
        var result = new Pending(outcomeType, null, null, outcome);
        var end = new Pending(terminalType, null, null, terminal);
        return append(sessionId, runId, checkpoint, success
                ? List.of(new Pending("agent.message", replyId, null, answer), result, end)
                : List.of(result, end));
    }

    /** The terminal event, success checkpoint and release of the run fence commit together. */
    public RuntimeEvent finish(String sessionId, String runId, String type, JsonNode payload, byte[] checkpoint) {
        checkTerminal(type, checkpoint);
        return append(sessionId, runId, checkpoint, List.of(new Pending(type, null, null, payload)));
    }

    private static void checkTerminal(String type, byte[] checkpoint) {
        if (type == null || !TERMINALS.contains(type) || SUCCESS.equals(type) != (checkpoint != null)
                || (checkpoint != null && (checkpoint.length == 0 || checkpoint.length > CHECKPOINT_LIMIT)))
            throw new Rejected("RUNTIME_TERMINAL_INVALID");
    }

    @Override
    public RuntimeEvent emit(String sessionId, String type, String runId, String replyId, String source, JsonNode payload) {
        if (type == null || type.length() > 96 || !type.matches("[a-zA-Z0-9_.-]+") || TERMINALS.contains(type))
            throw new Rejected("RUNTIME_EVENT_INVALID");
        return append(sessionId, runId, null, List.of(new Pending(type, replyId, source, payload)));
    }

    private RuntimeEvent append(String sessionId, String runId, byte[] checkpoint, List<Pending> batch) {
        return tx(c -> {
            validateId(runId);
            try (var q = prepare(c, "SELECT id,session_id,chat_id,owner_hash,last_seq FROM runtime_session"
                    + " WHERE session_id=? AND active_run_id=? AND is_closed=0 FOR UPDATE", sessionId, runId);
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_RUN_INACTIVE");
                var scope = Scope.from(rs);
                var written = insertEvents(c, scope, runId, rs.getLong("last_seq"), batch);
                var last = written.get(written.size() - 1);
                long seq = last.seq();
                if (TERMINALS.contains(last.type())) {
                    update(c, "UPDATE runtime_run SET terminal_type=?,terminal_seq=?"
                            + " WHERE session_key=? AND run_id=? AND terminal_seq IS NULL", last.type(), seq, scope.key, runId);
                    if (checkpoint != null) {
                        byte[] sealed = cipher.seal(checkpoint, "checkpoint", scope.context(), Long.toString(seq));
                        saveCheckpoint(c, scope.key, seq, sealed);
                        update(c, "UPDATE runtime_session SET last_seq=?,active_run_id=NULL,checkpoint_seq=?,"
                                + "checkpoint_cipher=NULL WHERE id=?", seq, seq, scope.key);
                    } else {
                        update(c, "UPDATE runtime_session SET last_seq=?,active_run_id=NULL WHERE id=?", seq, scope.key);
                    }
                } else {
                    update(c, "UPDATE runtime_session SET last_seq=? WHERE id=?", seq, scope.key);
                }
                return last;
            }
        });
    }

    private void saveCheckpoint(Connection c, long session, long seq, byte[] sealed) throws SQLException {
        // append() holds the session lock. A stale cursor must never replace a newer checkpoint.
        try (var q = prepare(c, "UPDATE runtime_checkpoint SET checkpoint_seq=?,checkpoint_cipher=?"
                + " WHERE session_key=? AND checkpoint_seq<?", seq, sealed, session, seq)) {
            if (q.executeUpdate() == 0)
                update(c, "INSERT INTO runtime_checkpoint(id,session_key,checkpoint_seq,checkpoint_cipher)"
                        + " VALUES (?,?,?,?)", ids.next(), session, seq, sealed);
        }
    }

    private List<RuntimeEvent> insertEvents(Connection c, Scope scope, String runId, long seq, List<Pending> batch)
            throws Exception {
        // One INSERT for up to three rows, independent of driver-specific batch rewriting.
        String sql = "INSERT INTO runtime_event(id,session_key,event_seq,event_id,run_id,event_type,event_cipher)"
                + " VALUES " + String.join(",", Collections.nCopies(batch.size(), "(?,?,?,?,?,?,?)"));
        try (var q = c.prepareStatement(sql)) {
            int index = 1;
            List<RuntimeEvent> written = new ArrayList<>(batch.size());
            for (var item : batch) {
                seq = Math.addExact(seq, 1);
                var id = UUID.randomUUID().toString();
                var time = Instant.now();
                JsonNode value = item.payload == null ? JsonNodeFactory.instance.objectNode() : item.payload.deepCopy();
                var body = new Body(item.replyId, item.source, time.toString(), JournalTree.of(value));
                var encrypted = cipher.encode(body, "event", scope.context(), Long.toString(seq), id, runId, item.type);
                long eventKey = ids.next();
                if ("agent.message".equals(item.type) || "user.message".equals(item.type)) {
                    update(c, "INSERT INTO runtime_message(id,session_key,event_seq,message_type) VALUES (?,?,?,?)",
                            eventKey, scope.key, seq, item.type);
                }
                q.setLong(index++, eventKey);
                q.setLong(index++, scope.key);
                q.setLong(index++, seq);
                q.setString(index++, id);
                q.setString(index++, runId);
                q.setString(index++, item.type);
                q.setBytes(index++, encrypted);
                written.add(new RuntimeEvent(seq, id, item.type, runId, item.replyId, item.source, time, value));
            }
            if (q.executeUpdate() != batch.size() || written.isEmpty()) throw new SQLException();
            return written;
        }
    }

    @Override public List<RuntimeEvent> list(String sessionId, long after, int limit) {
        return page(sessionId, after, limit, false).events();
    }

    public List<RuntimeEvent> transcript(String sessionId, long after, int limit) {
        return page(sessionId, after, limit, true).events();
    }

    private Page read(Connection c, String select, Object scopeKey, long cursor, int size, boolean reverse)
            throws Exception {
        // Cap IDs first. A single extra row detects truncation even if the byte budget runs out early.
        // Mask its ciphertext in SQL so the JDBC driver cannot buffer a page of oversized payloads.
        String order = reverse ? " DESC" : " ASC";
        String sql = "WITH page_ids AS (" + select + "), sized AS (SELECT id,"
                + "SUM(bytes_used) OVER(ORDER BY event_seq" + order + ") AS used_total,"
                + "ROW_NUMBER() OVER(ORDER BY event_seq" + order + ") AS ordinal_no FROM page_ids)"
                + " SELECT s.id,s.session_id,s.chat_id,s.owner_hash,e.event_seq,e.event_id,e.run_id,e.event_type,"
                + "CASE WHEN p.used_total<=? AND p.ordinal_no<=? THEN e.event_cipher END AS event_cipher"
                + " FROM sized p JOIN runtime_event e ON p.id=e.id"
                + " JOIN runtime_session s ON s.id=e.session_key ORDER BY e.event_seq" + order;
        List<RuntimeEvent> events = new ArrayList<>();
        try (var q = prepare(c, sql, scopeKey, cursor, size + 1, PAGE_BYTES, size);
                var rs = q.executeQuery()) {
            while (rs.next()) {
                var encrypted = rs.getBytes("event_cipher");
                if (encrypted == null) {
                    if (events.isEmpty()) throw new Rejected("RUNTIME_EVENT_TOO_LARGE");
                    return new Page(events, true);
                }
                var scope = Scope.from(rs);
                long seq = rs.getLong("event_seq");
                String id = rs.getString("event_id");
                String run = rs.getString("run_id");
                String type = rs.getString("event_type");
                var body = cipher.decode(encrypted, Body.class,
                        "event", scope.context(), Long.toString(seq), id, run, type);
                events.add(new RuntimeEvent(seq, id, type, run, body.replyId, body.source,
                        Instant.parse(body.occurredAt), body.payload.restore()));
            }
        }
        return new Page(events, false);
    }

    @Override public AutoCloseable subscribe(String sessionId, long after, Consumer<RuntimeEvent> listener) {
        throw new UnsupportedOperationException("Use the gateway stream adapter");
    }

    @Override public void close() {
        lifecycle.writeLock().lock();
        try {
            closed = true;
            cipher.clear();
        } finally {
            lifecycle.writeLock().unlock();
        }
    }

    private static byte[] ownerHash(String owner) throws Exception {
        if (owner == null || owner.isBlank() || owner.length() > 194) throw new Rejected("RUNTIME_OWNER_INVALID");
        return MessageDigest.getInstance("SHA-256").digest(owner.getBytes(StandardCharsets.UTF_8));
    }

    private static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}")) throw new Rejected("RUNTIME_ID_INVALID");
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        var q = c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) q.setObject(i + 1, args[i]);
            return q;
        } catch (SQLException failure) {
            q.close();
            throw failure;
        }
    }

    private static void update(Connection c, String sql, Object... args) throws SQLException {
        try (var q = prepare(c, sql, args)) {
            if (q.executeUpdate() != 1) throw new SQLException();
        }
    }

    private static final class Rejected extends IllegalStateException {
        Rejected(String code) { super(code); }
    }

    private interface Work<T> { T apply(Connection c) throws Exception; }

    private <T> T tx(Work<T> work) { return access(true, work); }

    private <T> T query(Work<T> work) { return access(false, work); }

    private <T> T access(boolean writeOrSnapshot, Work<T> work) {
        lifecycle.readLock().lock();
        try {
            if (closed) throw new Rejected("RUNTIME_JOURNAL_CLOSED");
            try (Connection c = ds.getConnection()) {
                if (!writeOrSnapshot) return work.apply(c);
                c.setAutoCommit(false);
                try {
                    T result = work.apply(c);
                    c.commit();
                    return result;
                } catch (Exception failure) {
                    c.rollback();
                    throw failure;
                }
            }
        } catch (Rejected failure) {
            throw new IllegalStateException(failure.getMessage());
        } catch (Exception failure) {
            // Commit may have succeeded. Never retry or expose driver messages, SQL or serialized user data.
            throw new IllegalStateException("RUNTIME_JOURNAL_UNAVAILABLE");
        } finally {
            lifecycle.readLock().unlock();
        }
    }
}
