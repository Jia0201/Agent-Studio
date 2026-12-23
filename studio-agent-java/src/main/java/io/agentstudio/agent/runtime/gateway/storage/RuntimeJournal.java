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
    /** Opaque, untrusted, best-effort ciphertext cache. No authority over the run fence. */
    public interface ContextCache {
        byte[] read(String session);
        void stage(String session, byte[] ciphertext);
    }

    private final ContextCache cache;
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
        this(ds, key, workerId, null);
    }

    public RuntimeJournal(DataSource ds, byte[] key, int workerId, ContextCache cache) {
        this.cache = cache;
        if (ds == null) throw new IllegalStateException("RUNTIME_DATASOURCE_REQUIRED");
        this.ds = ds;
        ids = new JournalIds(workerId);
        cipher = new JournalCipher(key);
    }

    public record CompactionSwitch(boolean enabled, boolean tracked) {}
    private record CompactionCall(String owner, RuntimeKind runtime) {}

    private static byte[] workspaceHash(String owner) throws Exception {
        if (owner == null || !owner.matches("[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}"))
            throw new Rejected("RUNTIME_OWNER_INVALID");
        return ownerHash(owner.substring(0, owner.lastIndexOf('/')));
    }

    /** Only an uninstalled hook is optional. A failed policy read must not re-enable compression. */
    public CompactionSwitch compactionSwitch(String owner) {
        return query(c -> {
            try (var q = prepare(c, "SELECT enabled FROM runtime_compaction_policy WHERE workspace_hash=?",
                    workspaceHash(owner)); var rs = q.executeQuery()) {
                return new CompactionSwitch(!rs.next() || rs.getBoolean(1), true);
            } catch (SQLException e) {
                // MySQL/H2 table not found (older five-table databases).
                if ("42S02".equals(e.getSQLState()) || "42S04".equals(e.getSQLState()))
                    return new CompactionSwitch(true, false);
                throw e;
            }
        });
    }

    public JsonNode compactionHook(String owner) {
        return tx(c -> compactionSnapshot(c, workspaceHash(owner)));
    }

    public JsonNode setCompactionHook(String owner, boolean enabled, long revision) {
        if (revision < 0 || revision > 9007199254740991L) throw new Rejected("HOOK_CONFIG_INVALID");
        if (revision == 9007199254740991L) throw new Rejected("HOOK_REVISION_CONFLICT");
        return tx(c -> {
            byte[] workspace = workspaceHash(owner);
            if (revision == 0) {
                try {
                    update(c, "INSERT INTO runtime_compaction_policy(id,workspace_hash,enabled,revision)"
                            + " VALUES (?,?,?,1)", ids.next(), workspace, enabled ? 1 : 0);
                } catch (SQLException e) {
                    if (e.getErrorCode() == 1062 || "23505".equals(e.getSQLState()))
                        throw new Rejected("HOOK_REVISION_CONFLICT");
                    throw e;
                }
            } else {
                try (var q = prepare(c, "UPDATE runtime_compaction_policy SET enabled=?,revision=revision+1"
                        + " WHERE workspace_hash=? AND revision=?", enabled ? 1 : 0, workspace, revision)) {
                    if (q.executeUpdate() != 1) throw new Rejected("HOOK_REVISION_CONFLICT");
                }
            }
            return compactionSnapshot(c, workspace);
        });
    }

    private static JsonNode compactionSnapshot(Connection c, byte[] workspace) throws SQLException {
        var result = JsonNodeFactory.instance.objectNode().put("enabled", true).put("revision", 0);
        try (var q = prepare(c, "SELECT enabled,revision FROM runtime_compaction_policy WHERE workspace_hash=?",
                workspace); var rs = q.executeQuery()) {
            if (rs.next()) result.put("enabled", rs.getBoolean(1)).put("revision", rs.getLong(2));
        }
        var records = result.putArray("records");
        // A summary alone never commits new context. Its outcome is that of the fenced run,
        // whose terminal marker and checkpoint are written in the same transaction.
        try (var q = prepare(c, "SELECT h.id,h.engine_kind,s.session_id,h.run_id,r.terminal_type,"
                + "UNIX_TIMESTAMP(h.create_time) AS started,UNIX_TIMESTAMP(r.update_time) AS finished"
                + " FROM runtime_compaction_record h JOIN runtime_session s ON s.id=h.session_key"
                + " JOIN runtime_run r ON r.session_key=h.session_key AND r.run_id=h.run_id"
                + " WHERE h.workspace_hash=? ORDER BY h.create_time DESC,h.id DESC LIMIT 50", workspace);
                var rs = q.executeQuery()) {
            while (rs.next()) {
                String terminal = rs.getString("terminal_type");
                String status = terminal == null ? "running" : switch (terminal) {
                    case SUCCESS -> "succeeded";
                    case "session.run_failed" -> "failed";
                    case "session.run_cancelled" -> "cancelled";
                    default -> throw new SQLException();
                };
                var row = records.addObject().put("id", rs.getString("id"))
                        .put("runtime", rs.getString("engine_kind")).put("sessionId", rs.getString("session_id"))
                        .put("runId", rs.getString("run_id")).put("status", status)
                        .put("triggeredAt", utcTime(rs, "started"));
                if (terminal == null) row.putNull("finishedAt");
                else row.put("finishedAt", utcTime(rs, "finished"));
            }
        }
        return result;
    }

    private static String utcTime(ResultSet rs, String column) throws SQLException {
        return Instant.ofEpochMilli(rs.getBigDecimal(column).movePointRight(3).longValueExact()).toString();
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

    private record Verified(String digest, String agentId) {}
    private final java.util.Map<Long, Verified> verified = Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<Long, Verified> entry) {
                    return size() > 512;
                }
            });

    private String currentAgent(Scope scope, byte[] binding) throws Exception {
        var digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binding));
        var cached = verified.get(scope.key);
        if (cached != null && cached.digest.equals(digest)) return cached.agentId;
        var agentId = cipher.decode(binding, Frozen.class, "binding", scope.context()).spec.id();
        verified.put(scope.key, new Verified(digest, agentId));
        return agentId;
    }

    /** Change only the registered revision. Active turns and completed transcript rows are immutable. */
    public Binding rebind(String sessionId, String owner, String expectedAgentId, RuntimeAgentSpec target,
            RuntimeKind runtime, String engine) {
        return tx(c -> {
            try (var q = prepare(c, "SELECT id,session_id,chat_id,owner_hash,binding_cipher,active_run_id,"
                    + "is_closed,checkpoint_seq FROM runtime_session WHERE session_id=? AND owner_hash=? FOR UPDATE",
                    sessionId, ownerHash(owner)); var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                if (rs.getBoolean("is_closed")) throw new Rejected("RUNTIME_SESSION_CLOSED");
                if (rs.getString("active_run_id") != null) throw new Rejected("RUNTIME_SESSION_BUSY");
                var scope = Scope.from(rs);
                var old = cipher.decode(rs.getBytes("binding_cipher"), Frozen.class, "binding", scope.context());
                var next = new Frozen(runtime.id(), engine, old.runtimeSessionId, old.title, old.createdAt,
                        withDefinition(target, null), JournalTree.of(target.rawDefinition()));
                boolean same = old.spec.id().equals(target.id());
                if (!old.spec.tenant().equals(target.tenant()) || !old.spec.namespace().equals(target.namespace())
                        // workspaceId identifies staged files and changes on every revision. Owner hash
                        // scopes the user workspace. Registry registration verifies the staged file owner.
                        || (!same && !old.spec.id().equals(expectedAgentId))
                        || (same && (!old.engine.equals(engine) || !old.runtime.equals(runtime.id())
                            || !old.spec.agentKey().equals(target.agentKey()))))
                    throw new Rejected("RUNTIME_BINDING_MISMATCH");
                if (same) {
                    var restored = withDefinition(old.spec, old.definition == null ? null : old.definition.restore());
                    return new Binding(new RuntimeChatSession(scope.chat, scope.session, old.runtimeSessionId, restored.id(),
                            restored.tenant(), restored.namespace(), old.title, runtime, Instant.parse(old.createdAt), engine),
                            owner, restored);
                }
                long seq = rs.getLong("checkpoint_seq");
                if (seq > 0 && (!old.runtime.equals(runtime.id()) || !old.engine.equals(engine))) {
                    byte[] checkpoint = io.agentstudio.sandbox.worker.SessionConversation.textCheckpoint(
                            runtime, engine, successfulHistory(c, scope.key, seq));
                    try {
                        byte[] sealed = cipher.seal(checkpoint, "checkpoint", scope.context(), Long.toString(seq));
                        try (var statement = prepare(c, "UPDATE runtime_checkpoint SET checkpoint_cipher=?"
                                + " WHERE session_key=? AND checkpoint_seq=?", sealed, scope.key, seq)) {
                            if (statement.executeUpdate() == 0)
                                update(c, "INSERT INTO runtime_checkpoint(id,session_key,checkpoint_seq,checkpoint_cipher)"
                                        + " VALUES(?,?,?,?)", ids.next(), scope.key, seq, sealed);
                        }
                    } finally {
                        java.util.Arrays.fill(checkpoint, (byte) 0);
                    }
                }
                update(c, "UPDATE runtime_session SET binding_cipher=?,checkpoint_cipher="
                        + (old.engine.equals(engine) ? "checkpoint_cipher" : "NULL") + " WHERE id=?",
                        cipher.encode(next, "binding", scope.context()), scope.key);
                return new Binding(new RuntimeChatSession(scope.chat, scope.session, old.runtimeSessionId, target.id(),
                        target.tenant(), target.namespace(), old.title, runtime, Instant.parse(old.createdAt), engine),
                        owner, target);
            }
        });
    }

    private List<String> successfulHistory(Connection c, long key, long seq) throws Exception {
        var select = "SELECT e.id,e.event_seq,OCTET_LENGTH(e.event_cipher) AS bytes_used"
                + " FROM runtime_message m JOIN runtime_event e ON e.id=m.id AND e.session_key=m.session_key"
                + " AND e.event_seq=m.event_seq AND e.event_type=m.message_type WHERE m.session_key=?"
                + " AND m.event_seq<? ORDER BY m.event_seq DESC LIMIT ?";
        var history = new ArrayList<String>();
        long before = seq;
        long chars = 0;
        RuntimeEvent answer = null;
        while (true) {
            var rows = read(c, select, key, before, 200, true);
            for (var event : rows.events()) {
                before = event.seq();
                if ("agent.message".equals(event.type())) answer = event;
                else if (answer != null && "user.message".equals(event.type()) && answer.runId().equals(event.runId())) {
                    history.add(answer.payload().path("text").asText());
                    history.add(event.payload().path("text").asText());
                    answer = null;
                    chars += history.get(history.size() - 1).length() + history.get(history.size() - 2).length();
                    if (history.size() > 4096 || chars > CHECKPOINT_LIMIT) throw new Rejected("RUNTIME_CONTEXT_LIMIT");
                }
            }
            if (rows.events().isEmpty() || !rows.more()) break;
        }
        Collections.reverse(history);
        return history;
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
        return admit(sessionId, owner, runId, input, started, cachedSequence, null);
    }

    public Admission admit(String sessionId, String owner, String runId, JsonNode input, JsonNode started,
            long cachedSequence, String expectedAgentId) {
        return reserve(sessionId, owner, runId, List.of(new Pending("user.message", null, null, input),
                new Pending("session.run_started", null, null, started)), cachedSequence, expectedAgentId);
    }

    /** A crash retains the active run reservation. Recovery must never infer that a tool did not run. */
    public byte[] begin(String sessionId, String owner, String runId) {
        return reserve(sessionId, owner, runId, List.of(), 0, null).checkpoint();
    }

    private byte[] cached(String session) {
        if (cache == null) return null;
        try {
            byte[] candidate = cache.read(session);
            return candidate != null && candidate.length > 28 && candidate.length <= CHECKPOINT_LIMIT + 28
                    ? candidate : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    // A cache writer can race a rollback, another node or an engine rebind at the same
    // sequence. Match the exact committed envelope's nonce and authenticate all of it.
    private byte[] admittedState(Connection c, Scope scope, long seq, ResultSet rs, byte[] candidate)
            throws Exception {
        if (candidate == null || seq <= 0 || rs.getLong("stored_seq") != seq
                || !rs.getBoolean("cache_match")) return openCheckpoint(scope, seq, rs);
        try {
            return cipher.open(candidate, "checkpoint", scope.context(), Long.toString(seq));
        } catch (java.security.GeneralSecurityException corrupted) {
            try (var q = prepare(c, "SELECT checkpoint_cipher AS stored_cipher, checkpoint_seq AS stored_seq"
                    + " FROM runtime_checkpoint WHERE session_key=? AND checkpoint_seq=?", scope.key, seq);
                    var current = q.executeQuery()) {
                if (!current.next()) throw new Rejected("RUNTIME_CHECKPOINT_INVALID");
                return openCheckpoint(scope, seq, current);
            }
        }
    }

    private Admission reserve(String sessionId, String owner, String runId, List<Pending> events,
            long cachedSequence, String expectedAgentId) {
        byte[] candidate = cachedSequence == 0 ? cached(sessionId) : null;
        byte[] nonce = candidate == null ? null : java.util.Arrays.copyOf(candidate, 12);
        return tx(c -> {
            validateId(runId);
            try (var q = prepare(c, "SELECT s.id,s.session_id,s.chat_id,s.owner_hash,s.active_run_id,s.is_closed,"
                    + "s.binding_cipher,s.last_seq,s.checkpoint_seq,s.checkpoint_cipher,p.checkpoint_seq AS stored_seq,"
                    + "CASE WHEN (p.checkpoint_seq=? AND p.checkpoint_seq>0)"
                    + " OR SUBSTRING(p.checkpoint_cipher,1,12)=? THEN NULL ELSE p.checkpoint_cipher END"
                    + " AS stored_cipher, SUBSTRING(p.checkpoint_cipher,1,12)=? AS cache_match,"
                    + "EXISTS (SELECT 1 FROM runtime_run r"
                    + " WHERE r.session_key=s.id AND r.run_id=?) AS duplicate_run FROM runtime_session s"
                    + " LEFT JOIN runtime_checkpoint p ON p.session_key=s.id"
                    + " WHERE s.session_id=? AND s.owner_hash=? FOR UPDATE", cachedSequence, nonce, nonce, runId,
                    sessionId, ownerHash(owner));
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                if (rs.getBoolean("is_closed")) throw new Rejected("RUNTIME_SESSION_CLOSED");
                if (rs.getString("active_run_id") != null) throw new Rejected("RUNTIME_SESSION_BUSY");
                if (rs.getBoolean("duplicate_run")) throw new Rejected("RUNTIME_RUN_DUPLICATE");
                var scope = Scope.from(rs);
                // Other gateway processes can still hold a previous chat in memory.
                if (expectedAgentId != null && !currentAgent(scope, rs.getBytes("binding_cipher")).equals(expectedAgentId))
                    throw new Rejected("RUNTIME_BINDING_MISMATCH");
                long version = rs.getLong("checkpoint_seq");
                boolean reusable = cachedSequence > 0 && version == cachedSequence
                        && rs.getLong("stored_seq") == version;
                long last = rs.getLong("last_seq");
                update(c, "INSERT INTO runtime_run(id,session_key,run_id) VALUES (?,?,?)", ids.next(), scope.key, runId);
                var written = events.isEmpty() ? List.<RuntimeEvent>of() : insertEvents(c, scope, runId, last, events);
                update(c, "UPDATE runtime_session SET active_run_id=?,last_seq=? WHERE id=?",
                        runId, Math.addExact(last, written.size()), scope.key);
                return new Admission(written.isEmpty() ? null : written.get(0),
                        reusable ? null : admittedState(c, scope, version, rs, candidate), reusable);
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
        return append(sessionId, runId, checkpoint, batch, null);
    }

    public RuntimeEvent startCompaction(String sessionId, String owner, String runId,
            RuntimeKind runtime, String replyId, JsonNode evidence) {
        return append(sessionId, runId, null,
                List.of(new Pending("span.model_request_start", replyId, null, evidence)),
                new CompactionCall(owner, runtime));
    }

    private RuntimeEvent append(String sessionId, String runId, byte[] checkpoint, List<Pending> batch,
            CompactionCall compaction) {
        return tx(c -> {
            validateId(runId);
            try (var q = prepare(c, "SELECT id,session_id,chat_id,owner_hash,last_seq FROM runtime_session"
                    + " WHERE session_id=? AND active_run_id=? AND is_closed=0 FOR UPDATE", sessionId, runId);
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_RUN_INACTIVE");
                var scope = Scope.from(rs);
                if (compaction != null) {
                    if (!MessageDigest.isEqual(ownerHash(compaction.owner()), rs.getBytes("owner_hash")))
                        throw new Rejected("RUNTIME_OWNER_INVALID");
                    update(c, "INSERT INTO runtime_compaction_record(id,workspace_hash,session_key,run_id,engine_kind)"
                            + " VALUES (?,?,?,?,?)", ids.next(), workspaceHash(compaction.owner()),
                            scope.key, runId, compaction.runtime().id());
                }
                var written = insertEvents(c, scope, runId, rs.getLong("last_seq"), batch);
                var last = written.get(written.size() - 1);
                long seq = last.seq();
                if (TERMINALS.contains(last.type())) {
                    update(c, "UPDATE runtime_run SET terminal_type=?,terminal_seq=?"
                            + " WHERE session_key=? AND run_id=? AND terminal_seq IS NULL", last.type(), seq, scope.key, runId);
                    if (checkpoint != null) {
                        byte[] sealed = cipher.seal(checkpoint, "checkpoint", scope.context(), Long.toString(seq));
                        if (cache != null) {
                            // Non-blocking. Redis availability never delays a row lock or decides success.
                            try { cache.stage(sessionId, sealed.clone()); }
                            catch (RuntimeException ignored) { /* The database remains authoritative. */ }
                        }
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
