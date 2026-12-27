package io.agentstudio.agent.runtime.gateway.storage;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.CheckpointMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.CheckpointRow;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.EventMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.EventRow;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.MessageMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.MessageRow;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.RunMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.RunRow;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.SessionMapper;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeMappers.SessionRow;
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

/** Durable execution store backed by Spring TransactionTemplate + MyBatis-Plus. */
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
    private final RuntimeOrm orm;
    private final RuntimeCompactionStore compactionStore;
    private final RunLeases leasePolicy;
    private final JournalCipher cipher;
    private final JournalIds ids;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;

    public record Binding(RuntimeChatSession chat, String owner, RuntimeAgentSpec spec) {
        @Override public String toString() { return "Binding[protected]"; }
    }

    private record Frozen(String runtime, String engine, String runtimeSessionId, String title,
            String createdAt, RuntimeAgentSpec spec, JournalTree definition) {}

    private record Body(String replyId, String source, String occurredAt, JournalTree payload) {}

    private record Scope(long key, String session, String chat, String owner) {
        static Scope from(ResultSet row) throws SQLException {
            return new Scope(row.getLong("id"), row.getString("session_id"), row.getString("chat_id"),
                    HexFormat.of().formatHex(row.getBytes("owner_hash")));
        }

        static Scope from(SessionRow row) {
            return new Scope(row.id, row.sessionId, row.chatId, HexFormat.of().formatHex(row.ownerHash));
        }

        String context() { return key + "/" + session + "/" + chat + "/" + owner; }
    }

    public RuntimeJournal(DataSource ds, byte[] key, int workerId) {
        this(ds, key, workerId, null);
    }

    public RuntimeJournal(DataSource ds, byte[] key, int workerId, ContextCache cache) {
        this(ds == null ? null : new RuntimeOrm(ds, 15), key, workerId, cache);
    }

    public RuntimeJournal(RuntimeOrm orm, byte[] key, int workerId, ContextCache cache) {
        this(orm, key, workerId, cache, Caffeine.newBuilder().maximumSize(0));
    }

    public RuntimeJournal(RuntimeOrm orm, byte[] key, int workerId, ContextCache cache,
            Caffeine<Object, Object> bindings) {
        this(orm, key, workerId, cache, bindings, RunLeases.from(java.util.Map.of()));
    }

    public RuntimeJournal(RuntimeOrm orm, byte[] key, int workerId, ContextCache cache,
            Caffeine<Object, Object> bindings, RunLeases leasePolicy) {
        this.leasePolicy = java.util.Objects.requireNonNull(leasePolicy);
        this.verified = bindings.build();
        this.cache = cache;
        if (orm == null) throw new IllegalStateException("RUNTIME_DATASOURCE_REQUIRED");
        this.orm = orm;
        this.ids = new JournalIds(workerId);
        this.cipher = new JournalCipher(key);
        this.compactionStore = new RuntimeCompactionStore(orm, ids);
        query(RuntimeCompactionStore::requireSchema);
    }

    public RuntimeOrm orm() { return orm; }

    public record CompactionSwitch(boolean enabled, boolean tracked) {}
    private record CompactionCall(String owner, RuntimeKind runtime) {}

    private static RuntimeAgentSpec withDefinition(RuntimeAgentSpec spec, JsonNode definition) {
        return new RuntimeAgentSpec(spec.id(), spec.tenant(), spec.namespace(), spec.agentKey(),
                spec.displayName(), spec.modelId(), spec.systemPrompt(), spec.maxIters(), spec.workspaceId(),
                spec.skills(), spec.mcpServers(), spec.definitionFiles(), definition);
    }

    private static byte[] workspaceHash(String owner) throws Exception {
        if (owner == null || !owner.matches("[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}"))
            throw new Rejected("RUNTIME_OWNER_INVALID");
        return ownerHash(owner.substring(0, owner.lastIndexOf('/')));
    }

    public CompactionSwitch compactionSwitch(String owner) {
        return query(c -> compactionStore.readSwitch(workspaceHash(owner)));
    }

    public JsonNode compactionHook(String owner) {
        return tx(c -> compactionStore.snapshot(workspaceHash(owner)));
    }

    public JsonNode setCompactionHook(String owner, boolean enabled, long revision) {
        if (revision < 0 || revision > 9007199254740991L) throw new Rejected("HOOK_CONFIG_INVALID");
        if (revision == 9007199254740991L) throw new Rejected("HOOK_REVISION_CONFLICT");
        return tx(c -> compactionStore.updatePolicy(workspaceHash(owner), enabled, revision));
    }

    public void create(Binding binding) {
        var created = tx(c -> {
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
            var row = new SessionRow();
            row.id = scope.key;
            row.sessionId = scope.session;
            row.chatId = scope.chat;
            row.ownerHash = owner;
            row.bindingCipher = cipher.encode(frozen, "binding", scope.context());
            row.checkpointSeq = 0L;
            row.lastSeq = 0L;
            row.isClosed = 0;
            if (orm.mapper(SessionMapper.class).insert(row) != 1) throw new SQLException();
            return new Verified(scope, bindingDigest(row.bindingCipher), spec.id());
        });
        // Only reuse the binding we just encoded after the session insert has committed.
        verified.put(created.scope.key, created);
    }

    public Binding find(String id, String owner) {
        var found = binding(id, owner, false);
        return found == null ? null : found.binding();
    }

    private record Verified(Scope scope, String digest, String agentId) {}
    private final Cache<Long, Verified> verified;

    private static String bindingDigest(byte[] binding) throws java.security.NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(binding));
    }

    private String currentAgent(Scope scope, byte[] binding) throws Exception {
        var digest = bindingDigest(binding);
        var cached = verified.getIfPresent(scope.key);
        if (cached != null && cached.scope.equals(scope) && cached.digest.equals(digest)) return cached.agentId;
        var agentId = cipher.decode(binding, Frozen.class, "binding", scope.context()).spec.id();
        verified.put(scope.key, new Verified(scope, digest, agentId));
        return agentId;
    }

    public Binding rebind(String sessionId, String owner, String expectedAgentId, RuntimeAgentSpec target,
            RuntimeKind runtime, String engine) {
        return tx(c -> {
            var sessionMapper = orm.mapper(SessionMapper.class);
            SessionRow row = sessionMapper.lockForRebind(sessionId, ownerHash(owner));
            if (row == null) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
            if (row.isClosed != null && row.isClosed != 0) throw new Rejected("RUNTIME_SESSION_CLOSED");
            if (row.activeRunId != null) throw new Rejected("RUNTIME_SESSION_BUSY");
            var scope = Scope.from(row);
            var old = cipher.decode(row.bindingCipher, Frozen.class, "binding", scope.context());
            var next = new Frozen(runtime.id(), engine, old.runtimeSessionId, old.title, old.createdAt,
                    withDefinition(target, null), JournalTree.of(target.rawDefinition()));
            boolean same = old.spec.id().equals(target.id());
            if (!old.spec.tenant().equals(target.tenant()) || !old.spec.namespace().equals(target.namespace())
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
            long seq = row.checkpointSeq == null ? 0L : row.checkpointSeq;
            // An explicitly rebound team revision may change the membership or permissions.
            // Transfer public text only, never a previous roster's member histories or tool handles.
            if (seq > 0 && (!old.runtime.equals(runtime.id()) || !old.engine.equals(engine)
                    || old.spec.definitionFiles().containsKey("studio/fixed-team.json"))) {
                byte[] checkpoint = io.agentstudio.sandbox.worker.SessionConversation.textCheckpoint(
                        runtime, engine, successfulHistory(c, scope.key, seq));
                try {
                    byte[] sealed = cipher.seal(checkpoint, "checkpoint", scope.context(), Long.toString(seq));
                    if (orm.mapper(CheckpointMapper.class).replaceCipher(scope.key, seq, sealed) != 1)
                        throw new Rejected("RUNTIME_CHECKPOINT_INVALID");
                } finally {
                    java.util.Arrays.fill(checkpoint, (byte) 0);
                }
            }
            byte[] encodedBinding = cipher.encode(next, "binding", scope.context());
            if (sessionMapper.updateBinding(scope.key, encodedBinding) != 1) throw new SQLException();
            return new Binding(new RuntimeChatSession(scope.chat, scope.session, old.runtimeSessionId, target.id(),
                    target.tenant(), target.namespace(), old.title, runtime, Instant.parse(old.createdAt), engine),
                    owner, target);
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
            List<SessionRow> matches = orm.mapper(SessionMapper.class).findBySessionOrChat(id, ownerHash(owner));
            if (matches.isEmpty()) return null;
            if (matches.size() > 1) throw new Rejected("RUNTIME_BINDING_MISMATCH");
            SessionRow row = matches.get(0);
            var scope = Scope.from(row);
            if (history && !id.equals(scope.session)) return null;
            var f = cipher.decode(row.bindingCipher, Frozen.class, "binding", scope.context());
            long last = row.lastSeq == null ? 0L : row.lastSeq;
            var runtime = RuntimeKind.parse(f.runtime);
            if (!history && !runtime.engineId().equals(f.engine)
                    && !(runtime == RuntimeKind.PI && RuntimeKind.NATIVE_PI.equals(f.engine)))
                throw new Rejected("RUNTIME_BINDING_MISMATCH");
            var chat = new RuntimeChatSession(scope.chat, scope.session, f.runtimeSessionId,
                    f.spec.id(), f.spec.tenant(), f.spec.namespace(), f.title, runtime, Instant.parse(f.createdAt), f.engine);
            var spec = withDefinition(f.spec, f.definition == null ? null : f.definition.restore());
            return new HistoryHead(new Binding(chat, owner, spec), last);
        });
    }

    public boolean unresolved(String sessionId, String owner, String runId) {
        return query(c -> {
            validateId(sessionId);
            validateId(runId);
            return orm.mapper(SessionMapper.class).findUnresolvedRun(sessionId, ownerHash(owner), runId) != null;
        });
    }

    public record Page(List<RuntimeEvent> events, boolean more) {
        public Page { events = List.copyOf(events); }
        @Override public String toString() { return "Page[size=" + events.size() + ",more=" + more + "]"; }
    }

    public Page page(String sessionId, long after, int limit, boolean transcript) {
        return page(sessionId, after, limit, transcript, null);
    }

    public Page page(String sessionId, long after, int limit, boolean transcript, String debugRun) {
        String select = "SELECT e.id,e.event_seq,OCTET_LENGTH(e.event_cipher) AS bytes_used"
                + " FROM runtime_session s JOIN runtime_event e ON s.id=e.session_key"
                + " WHERE s.session_id=? AND e.event_seq>?"
                + (transcript ? " AND e.event_type<>'agent.output.delta'" : "")
                + " ORDER BY e.event_seq LIMIT ?";
        int size = limit <= 0 ? 200 : Math.min(limit, 1000);
        return query(c -> read(c, select, sessionId, after, size, false, debugRun));
    }

    public List<RuntimeEvent> messages(String sessionId, String owner, long before, int limit) {
        return messagePage(sessionId, owner, before, limit).events();
    }

    public Page messagePage(String sessionId, String owner, long before, int limit) {
        if (before < 0) throw new Rejected("RUNTIME_CURSOR_INVALID");
        String select = "SELECT e.id,e.event_seq,OCTET_LENGTH(e.event_cipher) AS bytes_used"
                + " FROM runtime_message m JOIN runtime_event e"
                + " ON e.id=m.id AND e.session_key=m.session_key AND e.event_seq=m.event_seq"
                + " AND e.event_type=m.message_type WHERE m.session_key=? AND m.event_seq<?"
                + " AND m.message_type IN ('user.message','agent.message') ORDER BY m.event_seq DESC LIMIT ?";
        return tx(c -> {
            validateId(sessionId);
            Long sessionKey = orm.mapper(SessionMapper.class).findIdByOwner(sessionId, ownerHash(owner));
            if (sessionKey == null) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
            return read(c, select, sessionKey, before == 0 ? Long.MAX_VALUE : before,
                    limit <= 0 ? 50 : Math.min(limit, 200), true);
        });
    }

    public byte[] checkpoint(String sessionId, String owner, long seq) {
        if (seq <= 0) throw new Rejected("RUNTIME_CURSOR_INVALID");
        return query(c -> {
            validateId(sessionId);
            try (var q = prepare(c, "SELECT s.id,s.session_id,s.chat_id,s.owner_hash,s.checkpoint_seq,"
                    + "p.checkpoint_seq AS stored_seq,p.checkpoint_cipher AS stored_cipher"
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
        boolean missing = rs.wasNull();
        if (seq == 0 && missing) return null;
        byte[] bytes = rs.getBytes("stored_cipher");
        if (missing || seq <= 0 || stored != seq || bytes == null || bytes.length <= 28
                || bytes.length > CHECKPOINT_LIMIT + 28)
            throw new Rejected("RUNTIME_CHECKPOINT_INVALID");
        return cipher.open(bytes, "checkpoint", scope.context(), Long.toString(seq));
    }

    public record Admission(RuntimeEvent input, byte[] checkpoint, boolean reusable, CompactionSwitch compaction) {
        @Override public String toString() { return "Admission[protected]"; }
    }

    public Admission admit(String sessionId, String owner, String runId, JsonNode input, JsonNode started,
            long cachedSequence) {
        return admit(sessionId, owner, runId, input, started, cachedSequence, null);
    }

    public Admission admit(String sessionId, String owner, String runId, JsonNode input, JsonNode started,
            long cachedSequence, String expectedAgentId) {
        return reserve(sessionId, owner, runId, List.of(new Pending("user.message", null, null, input),
                new Pending("session.run_started", null, null, started)), cachedSequence, expectedAgentId);
    }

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
            // Keep policy outside the locking query block. Other sessions in the same workspace
            // can be admitted concurrently. The low-level begin() path needs no policy.
            byte[] workspace = events.isEmpty() ? null : workspaceHash(owner);
            boolean tracked = workspace != null;
            String policy = tracked ? "(SELECT enabled FROM runtime_compaction_policy WHERE workspace_hash=?)" : "?";
            try (var q = prepare(c, "SELECT s.id,s.session_id,s.chat_id,s.owner_hash,s.active_run_id,s.is_closed,"
                    + "s.binding_cipher,s.last_seq,s.checkpoint_seq,p.checkpoint_seq AS stored_seq,"
                    + policy + " AS compaction_enabled,"
                    + "CASE WHEN (p.checkpoint_seq=? AND p.checkpoint_seq>0)"
                    + " OR SUBSTRING(p.checkpoint_cipher,1,12)=? THEN NULL ELSE p.checkpoint_cipher END"
                    + " AS stored_cipher, SUBSTRING(p.checkpoint_cipher,1,12)=? AS cache_match,"
                    + "EXISTS (SELECT 1 FROM runtime_run r"
                    + " WHERE r.session_key=s.id AND r.run_id=?) AS duplicate_run FROM runtime_session s"
                    + " LEFT JOIN runtime_checkpoint p ON p.session_key=s.id"
                    + " WHERE s.session_id=? AND s.owner_hash=? FOR UPDATE", tracked ? workspace : 1,
                    cachedSequence, nonce, nonce, runId,
                    sessionId, ownerHash(owner));
                    var rs = q.executeQuery()) {
                if (!rs.next()) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
                if (rs.getBoolean("is_closed")) throw new Rejected("RUNTIME_SESSION_CLOSED");
                if (rs.getString("active_run_id") != null) throw new Rejected("RUNTIME_SESSION_BUSY");
                if (rs.getBoolean("duplicate_run")) throw new Rejected("RUNTIME_RUN_DUPLICATE");
                var scope = Scope.from(rs);
                if (expectedAgentId != null && !currentAgent(scope, rs.getBytes("binding_cipher")).equals(expectedAgentId))
                    throw new Rejected("RUNTIME_BINDING_MISMATCH");
                var compaction = new CompactionSwitch(rs.getBoolean("compaction_enabled") || rs.wasNull(), tracked);
                long version = rs.getLong("checkpoint_seq");
                boolean reusable = cachedSequence > 0 && version == cachedSequence
                        && rs.getLong("stored_seq") == version;
                long last = rs.getLong("last_seq");
                var run = new RunRow();
                run.id = ids.next();
                run.sessionKey = scope.key;
                run.runId = runId;
                if (orm.mapper(RunMapper.class).insert(run) != 1) throw new SQLException();
                var written = events.isEmpty() ? List.<RuntimeEvent>of() : insertEvents(scope, runId, last, events);
                if (orm.mapper(SessionMapper.class).reserveRun(scope.key, runId, Math.addExact(last, written.size())) != 1)
                    throw new SQLException();
                return new Admission(written.isEmpty() ? null : written.get(0),
                        reusable ? null : admittedState(c, scope, version, rs, candidate), reusable, compaction);
            }
        });
    }

    public void closeSession(String sessionId, String owner) {
        tx(c -> {
            var mapper = orm.mapper(SessionMapper.class);
            var row = mapper.lockForClose(sessionId, ownerHash(owner));
            if (row == null) throw new Rejected("RUNTIME_SESSION_NOT_FOUND");
            if (row.activeRunId != null) throw new Rejected("RUNTIME_SESSION_BUSY");
            if (row.isClosed == null || row.isClosed == 0) {
                if (mapper.markClosed(row.id) != 1) throw new SQLException();
            }
            return null;
        });
    }

    private record Pending(String type, String replyId, String source, JsonNode payload) {
        @Override public String toString() { return "Pending[protected]"; }
    }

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
                List.of(new Pending("span.model_request_start", replyId, evidence.path("member_key").textValue(), evidence)),
                new CompactionCall(owner, runtime));
    }

    private RuntimeEvent append(String sessionId, String runId, byte[] checkpoint, List<Pending> batch,
            CompactionCall compaction) {
        return append(sessionId, runId, checkpoint, batch, compaction, false);
    }

    public RunLeases leasePolicy() { return leasePolicy; }

    public boolean renew(String sessionId, String runId) {
        return tx(c -> leasePolicy.renew(orm.mapper(RunMapper.class), sessionId, runId));
    }

    // Lock in the same order as normal appends. A competing reaper may have already closed it.
    public void recoverExpired(java.util.function.BiConsumer<String, RuntimeEvent> notify) {
        for (var lost : query(leasePolicy::expired)) {
            var error = JsonNodeFactory.instance.objectNode().put("run_id", lost.run());
            error.putObject("error").put("code", "RUNTIME_RUN_INTERRUPTED")
                    .put("message", "运行中断，已保留上次成功的会话。请核对已执行的操作。");
            var failed = JsonNodeFactory.instance.objectNode().put("run_id", lost.run())
                    .put("status", "failed").put("code", "RUNTIME_RUN_INTERRUPTED")
                    .put("business_status", "unknown");
            try {
                var event = append(lost.session(), lost.run(), null, List.of(
                        new Pending("session.error", null, null, error),
                        new Pending("session.run_failed", null, null, failed)), null, true);
                if (event != null) notify.accept(lost.session(), event);
            } catch (RuntimeException unavailable) {
                // A lost commit response must not block unrelated sessions or cause a replay.
                org.slf4j.LoggerFactory.getLogger(RuntimeJournal.class).warn("RUNTIME_RECOVERY_UNCONFIRMED");
            }
        }
    }

    private RuntimeEvent append(String sessionId, String runId, byte[] checkpoint, List<Pending> batch,
            CompactionCall compaction, boolean recovering) {
        return tx(c -> {
            validateId(runId);
            var sessionMapper = orm.mapper(SessionMapper.class);
            var row = sessionMapper.lockActiveRun(sessionId, runId, leasePolicy.seconds(), recovering);
            if (recovering && row == null) return null;
            if (row == null) throw new Rejected("RUNTIME_RUN_INACTIVE");
            var scope = Scope.from(row);
            if (compaction != null) {
                if (!MessageDigest.isEqual(ownerHash(compaction.owner()), row.ownerHash))
                    throw new Rejected("RUNTIME_OWNER_INVALID");
                compactionStore.recordCompaction(workspaceHash(compaction.owner()), scope.key, runId, compaction.runtime());
            }
            var written = insertEvents(scope, runId, row.lastSeq == null ? 0L : row.lastSeq, batch);
            var last = written.get(written.size() - 1);
            long seq = last.seq();
            if (TERMINALS.contains(last.type())) {
                if (orm.mapper(RunMapper.class).markTerminal(scope.key, runId, last.type(), seq) != 1)
                    throw new SQLException();
                if (checkpoint != null) {
                    byte[] sealed = cipher.seal(checkpoint, "checkpoint", scope.context(), Long.toString(seq));
                    if (cache != null) {
                        try { cache.stage(sessionId, sealed.clone()); }
                        catch (RuntimeException ignored) { /* The database remains authoritative. */ }
                    }
                    saveCheckpoint(scope.key, seq, sealed);
                    if (sessionMapper.releaseRunWithCheckpoint(scope.key, seq, seq) != 1) throw new SQLException();
                } else {
                    if (sessionMapper.releaseRun(scope.key, seq) != 1) throw new SQLException();
                }
            } else {
                if (sessionMapper.advanceSeq(scope.key, seq) != 1) throw new SQLException();
            }
            return last;
        });
    }

    private void saveCheckpoint(long session, long seq, byte[] sealed) throws SQLException {
        var mapper = orm.mapper(CheckpointMapper.class);
        if (mapper.advanceCheckpoint(session, seq, sealed) == 0) {
            var cp = new CheckpointRow();
            cp.id = ids.next();
            cp.sessionKey = session;
            cp.checkpointSeq = seq;
            cp.checkpointCipher = sealed;
            if (mapper.insert(cp) != 1) throw new SQLException();
        }
    }

    private List<RuntimeEvent> insertEvents(Scope scope, String runId, long seq, List<Pending> batch)
            throws Exception {
        var rows = new ArrayList<EventRow>(batch.size());
        var written = new ArrayList<RuntimeEvent>(batch.size());
        var messageMapper = orm.mapper(MessageMapper.class);
        for (var item : batch) {
            seq = Math.addExact(seq, 1);
            var id = UUID.randomUUID().toString();
            var time = Instant.now();
            JsonNode value = item.payload == null ? JsonNodeFactory.instance.objectNode() : item.payload.deepCopy();
            var body = new Body(item.replyId, item.source, time.toString(), JournalTree.of(value));
            var encrypted = cipher.encode(body, "event", scope.context(), Long.toString(seq), id, runId, item.type);
            long eventKey = ids.next();
            if ("agent.message".equals(item.type) || "user.message".equals(item.type)) {
                var msg = new MessageRow();
                msg.id = eventKey;
                msg.sessionKey = scope.key;
                msg.eventSeq = seq;
                msg.messageType = item.type;
                if (messageMapper.insert(msg) != 1) throw new SQLException();
            }
            var eventRow = new EventRow();
            eventRow.id = eventKey;
            eventRow.sessionKey = scope.key;
            eventRow.eventSeq = seq;
            eventRow.eventId = id;
            eventRow.runId = runId;
            eventRow.eventType = item.type;
            eventRow.eventCipher = encrypted;
            rows.add(eventRow);
            written.add(new RuntimeEvent(seq, id, item.type, runId, item.replyId, item.source, time, value));
        }
        if (rows.isEmpty() || orm.mapper(EventMapper.class).insertBatch(rows) != rows.size())
            throw new SQLException();
        return written;
    }

    @Override public List<RuntimeEvent> list(String sessionId, long after, int limit) {
        return page(sessionId, after, limit, false).events();
    }

    public List<RuntimeEvent> transcript(String sessionId, long after, int limit) {
        return page(sessionId, after, limit, true).events();
    }

    private Page read(Connection c, String select, Object scopeKey, long cursor, int size, boolean reverse)
            throws Exception {
        return read(c, select, scopeKey, cursor, size, reverse, null);
    }

    private Page read(Connection c, String select, Object scopeKey, long cursor, int size, boolean reverse,
            String debugRun) throws Exception {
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
                var payload = body.payload.restore();
                // Normal history, streams, messages and control-plane export never receive private I/O.
                if ((debugRun == null || !debugRun.equals(run))
                        && payload instanceof com.fasterxml.jackson.databind.node.ObjectNode object)
                    object.remove("debugDetails");
                events.add(new RuntimeEvent(seq, id, type, run, body.replyId, body.source,
                        Instant.parse(body.occurredAt), payload));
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
            verified.invalidateAll();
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

    static final class Rejected extends IllegalStateException {
        Rejected(String code) { super(code); }
    }

    private <T> T tx(RuntimeOrm.ConnectionWork<T> work) { return access(true, work); }

    private <T> T query(RuntimeOrm.ConnectionWork<T> work) { return access(false, work); }

    private <T> T access(boolean transactional, RuntimeOrm.ConnectionWork<T> work) {
        lifecycle.readLock().lock();
        try {
            if (closed) throw new Rejected("RUNTIME_JOURNAL_CLOSED");
            return transactional ? orm.inTransaction(work) : orm.inRead(work);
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
