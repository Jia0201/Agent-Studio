package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.commons.logging.ObservationText;

import org.apache.ibatis.exceptions.PersistenceException;
import org.springframework.dao.DataAccessException;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A builder session points at its last successful operation. Pending work never replaces a draft.
 */
public final class BuilderStore {
    public static final String DISPATCH_PREFIX = "qb-";
    private static final String OWNER = "tenant_id=? AND space_id=? AND user_id=?";
    private static final String SESSION = OWNER + " AND session_id=?";
    private static final Set<String> MODES = Set.of("auto", "step", "smart");
    private final Jdbc db;

    public BuilderStore(Jdbc db) {
        this.db = db;
    }

    public record Lease(
            WorkspacePrincipal owner,
            String id,
            long revision,
            String key,
            String hash,
            String action,
            long startedAt,
            JsonNode state,
            JsonNode replay,
            JsonNode queuedCommand) {
        @Override
        public String toString() {
            return "Lease[revision=" + revision + ", action=" + action + "]";
        }
    }

    public JsonNode get(WorkspacePrincipal p, String id) throws Exception {
        return run(false, c -> state(c, p, id));
    }

    public void enqueue(WorkspacePrincipal p, String id, String key, JsonNode body)
            throws Exception {
        run(
                true,
                c -> {
                    new BuilderQueue(p, id).enqueue(c, key, body);
                    return null;
                });
    }

    public void removeQueued(WorkspacePrincipal p, String id, String key) throws Exception {
        run(
                true,
                c -> {
                    new BuilderQueue(p, id).cancelOrRetry(c, key, null);
                    return null;
                });
    }

    public void retryQueued(WorkspacePrincipal p, String id, String previous, String key)
            throws Exception {
        run(
                true,
                c -> {
                    new BuilderQueue(p, id).cancelOrRetry(c, previous, key);
                    return null;
                });
    }

    public ObjectNode snapshot(WorkspacePrincipal p, String id) throws Exception {
        return run(
                true,
                c -> {
                    var queue = new BuilderQueue(p, id);
                    var head = queue.lock(c, false);
                    var pending = queue.snapshot(c, head);
                    ObjectNode result;
                    if (head.revision() == 0) {
                        var first = pending.at("/items/0");
                        if (!"start".equals(first.path("action").asText()))
                            throw fail(404, "BUILDER_SESSION_NOT_FOUND");
                        result = JSON.createObjectNode().put("id", id).put("revision", 0);
                        result.set("mode", first.get("mode"));
                        result.set("builderDeploymentId", first.get("builderDeploymentId"));
                    } else result = (ObjectNode) state(c, p, id);
                    result.set("queue", pending);
                    return result;
                });
    }

    public record QueuePage(JsonNode items, boolean hasNext) {}

    public QueuePage queuedSessions(WorkspacePrincipal p, int page, int size) throws Exception {
        return run(
                false,
                c -> {
                    var list = JSON.createArrayNode();
                    var rows =
                            PlatformOrm.page(
                                    c,
                                    """
                                    SELECT s.session_id,s.agent_name,COUNT(*) AS total
                                    FROM studio_builder_session_view s JOIN studio_builder_operation_view o
                                    ON o.tenant_id=s.tenant_id AND o.space_id=s.space_id AND o.user_id=s.user_id
                                    AND o.session_id=s.session_id
                                    WHERE s.tenant_id=? AND s.space_id=? AND s.user_id=?
                                    AND o.action_code IN ('queue_start','queue_message') AND o.state_code IN ('queued','failed')
                                    GROUP BY s.session_id,s.agent_name ORDER BY MAX(o.created_at) DESC,s.session_id
                                    """,
                                    List.of(p.tenantId(), p.workspaceId(), p.userId()),
                                    (page - 1L) * size,
                                    size + 1);
                    for (var row : rows) {
                        if (list.size() == size) break;
                        list.addObject()
                                .put("id", text(row, "session_id"))
                                .put("name", text(row, "agent_name"))
                                .put("count", number(row, "total"));
                    }
                    return new QueuePage(list, rows.size() > size);
                });
    }

    private JsonNode state(Connection c, WorkspacePrincipal p, String id) throws Exception {
        var row =
                one(
                        c,
                        """
                        SELECT o.response_json FROM studio_builder_session_view s
                        JOIN studio_builder_operation_view o
                          ON o.tenant_id=s.tenant_id AND o.space_id=s.space_id AND o.user_id=s.user_id
                          AND o.session_id=s.session_id AND o.request_key=s.current_key
                        WHERE s.tenant_id=? AND s.space_id=? AND s.user_id=? AND s.session_id=?
                          AND o.state_code='succeeded' AND s.revision>0
                        """,
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        id);
        if (row == null) throw fail(404, "BUILDER_SESSION_NOT_FOUND");
        return JSON.readTree(text(row, "response_json"));
    }

    /** The first user question names clarification-only threads that do not have an agent name yet. */
    public static final String HISTORY = """
            SELECT b.session_id,b.revision,b.draft_mode,b.created_at,b.updated_at,
              COALESCE(NULLIF(b.agent_name,''),(
                SELECT n.value_text FROM studio_value_node t
                JOIN studio_value_node q ON q.parent_id=t.id
                JOIN studio_value_node n ON n.parent_id=q.id AND n.field_name='input'
                WHERE t.parent_id=o.response_json AND t.field_name='turns'
                ORDER BY q.position_no LIMIT 1),'新建 Agent') AS title,
              (SELECT n.value_text FROM studio_value_node t
                JOIN studio_value_node q ON q.parent_id=t.id
                JOIN studio_value_node n ON n.parent_id=q.id AND n.field_name='runId'
                WHERE t.parent_id=o.response_json AND t.field_name='turns'
                ORDER BY q.position_no DESC LIMIT 1) AS last_run
            FROM studio_builder_session_view b JOIN studio_builder_operation_view o
              ON o.tenant_id=b.tenant_id AND o.space_id=b.space_id AND o.user_id=b.user_id
              AND o.session_id=b.session_id AND o.request_key=b.current_key
            WHERE b.tenant_id=? AND b.space_id=? AND b.user_id=? AND b.revision>0 AND o.state_code='succeeded'
            """;

    public ObjectNode history(WorkspacePrincipal p, int page, int size) throws Exception {
        return run(false, c -> {
            var result = JSON.createObjectNode().put("page", page).put("pageSize", size);
            var items = result.putArray("items");
            var args = List.of(p.tenantId(), p.workspaceId(), p.userId());
            var count = one(c, "SELECT COUNT(*) AS n FROM studio_builder_session_view WHERE "
                    + OWNER + " AND revision>0", args.toArray());
            result.put("total", number(count, "n"));
            for (var row : PlatformOrm.page(c, HISTORY + " ORDER BY b.updated_at DESC,b.session_id DESC",
                    args, (long) (page - 1) * size, size)) {
                items.addObject().put("id", text(row, "session_id"))
                        .put("name", ObservationText.title(text(row, "title"), 100, "新建 Agent"))
                        .put("revision", number(row, "revision")).put("mode", text(row, "draft_mode"))
                        .put("updatedAt", time(row, "updated_at"));
            }
            return result;
        });
    }

    public JsonNode readTurns(WorkspacePrincipal p, String id) throws Exception {
        return run(false, c -> state(c, p, id).path("turns"));
    }

    /** Read one owned run from the current receipt without hydrating the response_json root. */
    public ObjectNode readRunSteps(WorkspacePrincipal p, String id, String runId) throws Exception {
        return run(false, c -> {
            var sql = """
                    SELECT q.id AS turn_id, r.value_text AS run_id, e.id AS step_id,
                           f.field_name, f.value_type, f.value_text
                    FROM studio_builder_session_view s
                    JOIN studio_builder_operation_view o ON o.tenant_id=s.tenant_id
                      AND o.space_id=s.space_id AND o.user_id=s.user_id
                      AND o.session_id=s.session_id AND o.request_key=s.current_key
                    JOIN studio_value_node t ON t.parent_id=o.response_json AND t.field_name='turns' AND t.value_type='array'
                    JOIN studio_value_node q ON q.parent_id=t.id AND q.value_type='object'
                    JOIN studio_value_node r ON r.parent_id=q.id AND r.field_name='runId'
                      AND r.value_type='string' AND r.value_text=?
                    LEFT JOIN studio_value_node a ON a.parent_id=q.id AND a.field_name='agentSteps' AND a.value_type='array'
                    LEFT JOIN studio_value_node e ON e.parent_id=a.id AND e.value_type='object'
                    LEFT JOIN studio_value_node f ON f.parent_id=e.id
                      AND f.field_name IN ('step','seq','kind','at','iteration','tool','failed')
                    WHERE s.tenant_id=? AND s.space_id=? AND s.user_id=? AND s.session_id=?
                      AND s.revision>0 AND o.state_code='succeeded'
                    ORDER BY q.position_no,e.position_no,f.position_no
                    """;
            try (var st = statement(c, sql, runId, p.tenantId(), p.workspaceId(), p.userId(), id);
                    var rs = st.executeQuery()) {
                if (!rs.next()) throw fail(404, "BUILDER_RUN_NOT_FOUND");
                var turn = JSON.createObjectNode().put("runId", runId);
                var steps = turn.putArray("agentSteps");
                long turnId = rs.getLong("turn_id"), stepId = 0;
                ObjectNode step = null;
                do {
                    if (rs.getLong("turn_id") != turnId || !runId.equals(rs.getString("run_id")))
                        throw fail(404, "BUILDER_RUN_NOT_FOUND");
                    if (rs.getObject("step_id") == null) continue;
                    if (step == null || stepId != rs.getLong("step_id")) {
                        stepId = rs.getLong("step_id");
                        step = steps.addObject();
                    }
                    String field = rs.getString("field_name");
                    if (field == null) continue;
                    String value = rs.getString("value_text");
                    switch (rs.getString("value_type")) {
                        case "string" -> step.put(field, value);
                        case "number", "boolean" -> step.set(field, JSON.readTree(value));
                    }
                } while (rs.next());
                return turn;
            }
        });
    }

    public List<JsonNode> list(WorkspacePrincipal p) throws Exception {
        return run(
                false,
                c -> {
                    var result = new ArrayList<JsonNode>();
                    for (var row :
                            PlatformOrm.page(
                                    c,
                                    "SELECT session_id,revision,draft_mode,agent_name,updated_at"
                                            + " FROM studio_builder_session_view WHERE "
                                            + OWNER
                                            + " AND revision>0 ORDER BY updated_at DESC,session_id"
                                            + " DESC",
                                    List.of(p.tenantId(), p.workspaceId(), p.userId()),
                                    0,
                                    50)) {
                        result.add(
                                JSON.createObjectNode()
                                        .put("id", text(row, "session_id"))
                                        .put("revision", number(row, "revision"))
                                        .put("mode", text(row, "draft_mode"))
                                        .put("name", text(row, "agent_name"))
                                        .put("updatedAt", time(row, "updated_at")));
                    }
                    return result;
                });
    }

    public String preference(WorkspacePrincipal p) throws Exception {
        return run(
                false,
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT draft_mode FROM studio_builder_preference_view WHERE "
                                            + OWNER,
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId());
                    return row == null ? "smart" : text(row, "draft_mode");
                });
    }

    public JsonNode activity(WorkspacePrincipal p) throws Exception {
        return run(
                false,
                c -> {
                    var result = JSON.createArrayNode();
                    for (var row :
                            PlatformOrm.page(
                                    c,
                                    "SELECT session_id,action_code,state_code,created_at"
                                            + " FROM studio_builder_operation_view WHERE "
                                            + OWNER
                                            + " AND action_code NOT IN"
                                            + " ('queue_start','queue_message') ORDER BY created_at"
                                            + " DESC,request_key DESC",
                                    List.of(p.tenantId(), p.workspaceId(), p.userId()),
                                    0,
                                    50)) {
                        result.addObject()
                                .put("sessionId", text(row, "session_id"))
                                .put("action", text(row, "action_code"))
                                .put("status", text(row, "state_code"))
                                .put("createdAt", time(row, "created_at"));
                    }
                    return result;
                });
    }

    private static String time(Map<String, Object> row, String key) {
        return Instant.ofEpochMilli(number(row, key)).toString();
    }

    /**
     * Reserve one revision in a short transaction before invoking the model or writing resources.
     * An unresolved request stays pending across restarts to prevent a second execution.
     */
    public Lease begin(
            WorkspacePrincipal p,
            String id,
            long expectedRevision,
            String key,
            String hash,
            String action)
            throws Exception {
        if (key != null && key.startsWith(DISPATCH_PREFIX))
            throw fail(400, "INVALID_BUILDER_COMMAND");
        return reserve(p, id, expectedRevision, key, hash, action, false, null);
    }

    public Lease claim(WorkspacePrincipal p, String id, long revision, String key, String hash)
            throws Exception {
        return claim(p, id, revision, key, hash, null);
    }

    public Lease claim(WorkspacePrincipal p, String id, long revision, String key, String hash,
            JsonNode enqueue) throws Exception {
        if (key == null
                || !key.startsWith(DISPATCH_PREFIX)
                || key.length() == DISPATCH_PREFIX.length())
            throw fail(400, "INVALID_BUILDER_COMMAND");
        String action = revision == 0 ? "start" : "message";
        if (enqueue != null && !action.equals(enqueue.path("action").asText()))
            throw fail(400, "INVALID_BUILDER_COMMAND");
        return reserve(p, id, revision, key, hash, action, true, enqueue);
    }

    private static Lease priorReceipt(
            Map<String, Object> prior,
            WorkspacePrincipal p,
            String id,
            long expectedRevision,
            String key,
            String hash,
            String action)
            throws Exception {
        if (prior == null) return null;
        if (!id.equals(text(prior, "session_id"))
                || expectedRevision != number(prior, "expected_revision")
                || !action.equals(text(prior, "action_code"))
                || !hash.equals(text(prior, "request_digest")))
            throw fail(409, "IDEMPOTENCY_CONFLICT");
        return switch (text(prior, "state_code")) {
            case "succeeded" ->
                    new Lease(
                            p,
                            id,
                            expectedRevision,
                            key,
                            hash,
                            action,
                            number(prior, "created_at"),
                            null,
                            JSON.readTree(text(prior, "response_json")),
                            null);
            case "failed" ->
                    throw fail((int) number(prior, "error_status"), text(prior, "error_code"));
            default -> throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
        };
    }

    private Lease reserve(
            WorkspacePrincipal p,
            String id,
            long expectedRevision,
            String key,
            String hash,
            String action,
            boolean queued,
            JsonNode enqueue)
            throws Exception {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(400, "INVALID_BUILDER_SESSION_ID");
        if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (expectedRevision < 0 || expectedRevision > Integer.MAX_VALUE - 1L)
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        if (hash == null
                || !hash.matches("[a-fA-F0-9]{64}")
                || action == null
                || !action.matches("[A-Za-z0-9_-]{1,48}"))
            throw fail(400, "INVALID_BUILDER_OPERATION");
        return run(
                true,
                c -> {
                    long now = System.currentTimeMillis();
                    var queue = new BuilderQueue(p, id);
                    var head = queue.lock(c, expectedRevision == 0 && (!queued || enqueue != null), key);
                    boolean sending = action.equals("start") || action.equals("message");
                    var inputs = head.inserted()
                            ? new BuilderQueue.Reservation(null, null, null)
                            : queue.reservation(c, head, expectedRevision, key, sending);
                    var replay = priorReceipt(inputs.receipt(), p, id, expectedRevision, key, hash, action);
                    if (replay != null) return replay;
                    if (head.revision() != expectedRevision)
                        throw fail(409, "REVISION_CONFLICT");
                    if (!head.inserted() && head.pendingKey() != null)
                        throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
                    JsonNode command = null;
                    if (sending)
                        command =
                                inputs.requireHead(
                                        queued && enqueue == null ? key.substring(DISPATCH_PREFIX.length()) : null,
                                        action);
                    JsonNode state = expectedRevision == 0 ? null : inputs.state();
                    if (queued && state != null && state.has("pending"))
                        throw fail(409, "BUILDER_PENDING_CONFIRMATION");
                    if (enqueue != null) {
                        queue.insertHead(c, key.substring(DISPATCH_PREFIX.length()), expectedRevision, enqueue, now);
                        command = enqueue;
                    }
                    try {
                        update(
                                c,
                                "INSERT INTO studio_builder_operation_view"
                                    + " (tenant_id,space_id,user_id,request_key,session_id,expected_revision,request_digest,action_code,state_code,created_at)"
                                    + " VALUES (?,?,?,?,?,?,?,?,'processing',?)",
                                p.tenantId(),
                                p.workspaceId(),
                                p.userId(),
                                key,
                                id,
                                expectedRevision,
                                hash,
                                action,
                                now);
                    } catch (SQLException e) {
                        // A concurrent request used this key in a different session.
                        if (e.getErrorCode() == 1062 || "23505".equals(e.getSQLState()))
                            throw fail(409, "IDEMPOTENCY_CONFLICT");
                        throw e;
                    }
                    if (!head.inserted()) changed(
                            update(
                                    c,
                                    "UPDATE studio_builder_session_view SET pending_key=? WHERE "
                                            + SESSION
                                            + " AND revision=? AND pending_key IS NULL",
                                    key,
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId(),
                                    id,
                                    expectedRevision));
                    return new Lease(
                            p, id, expectedRevision, key, hash, action, now, state, null, command);
                });
    }

    public void complete(WorkspacePrincipal p, Lease lease, JsonNode next, boolean updatePreference)
            throws Exception {
        run(
                true,
                c -> {
                    complete(c, p, lease, next, updatePreference);
                    return null;
                });
    }

    /** Commit the final receipt inside the same transaction as the new Agent configuration. */
    public void complete(
            Connection c,
            WorkspacePrincipal p,
            Lease lease,
            JsonNode next,
            boolean updatePreference)
            throws Exception {
        if (c.getAutoCommit())
            throw new IllegalStateException("Builder completion requires a matching transaction");
        ensureOwner(p, lease);
        String mode = next.path("mode").asText();
        String name = next.path("draft").path("name").asText("");
        if (!lease.id.equals(next.path("id").asText())
                || !next.path("revision").isIntegralNumber()
                || next.path("revision").longValue() != lease.revision + 1
                || !MODES.contains(mode)
                || name.codePointCount(0, name.length()) > 255)
            throw fail(409, "INVALID_BUILDER_STATE");
        long now = System.currentTimeMillis();
        changed(
                update(
                        c,
                        "UPDATE studio_builder_session_view SET revision=?,draft_mode=?,"
                                + "agent_name=?,current_key=?,pending_key=NULL,updated_at=? WHERE "
                                + SESSION
                                + " AND revision=? AND pending_key=?",
                        lease.revision + 1,
                        mode,
                        name,
                        lease.key,
                        now,
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        lease.id,
                        lease.revision,
                        lease.key));
        finish(c, lease, now, "succeeded", document(c, json(next)), null, null);
        if (updatePreference) rememberPreference(c, p, mode, lease.startedAt);
    }

    static void rememberPreference(Connection c, WorkspacePrincipal p, String mode, long startedAt)
            throws Exception {
        if (!MODES.contains(mode)) throw fail(409, "INVALID_BUILDER_STATE");
        // The first model call can finish after another session has already changed mode.
        // Prefer the last successful user selection by request time, not completion time.
        update(
                c,
                "INSERT INTO studio_builder_preference_view"
                    + " (tenant_id,space_id,user_id,draft_mode,updated_at) VALUES (?,?,?,?,?)"
                    + " ON DUPLICATE KEY UPDATE draft_mode=CASE WHEN updated_at<=? THEN ? ELSE"
                    + " draft_mode END,updated_at=GREATEST(updated_at,?)",
                p.tenantId(),
                p.workspaceId(),
                p.userId(),
                mode,
                startedAt,
                startedAt,
                mode,
                startedAt);
    }

    public void failOperation(WorkspacePrincipal p, Lease lease, int status, String code)
            throws Exception {
        ensureOwner(p, lease);
        run(
                true,
                c -> {
                    changed(
                            update(
                                    c,
                                    "UPDATE studio_builder_session_view SET pending_key=NULL WHERE "
                                            + SESSION
                                            + " AND revision=? AND pending_key=?",
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId(),
                                    lease.id,
                                    lease.revision,
                                    lease.key));
                    finish(
                            c,
                            lease,
                            System.currentTimeMillis(),
                            "failed",
                            null,
                            status >= 400 && status < 600 ? status : 500,
                            code != null && code.matches("[A-Z0-9_]{1,96}")
                                    ? code
                                    : "BUILDER_OPERATION_FAILED");
                    return null;
                });
    }

    private static void ensureOwner(WorkspacePrincipal p, Lease lease) {
        if (!p.equals(lease.owner)) throw fail(404, "BUILDER_SESSION_NOT_FOUND");
        if (lease.replay != null) throw fail(409, "REVISION_CONFLICT");
    }

    private static void changed(int count) {
        if (count != 1) throw fail(409, "REVISION_CONFLICT");
    }

    private static void finish(
            Connection c,
            Lease lease,
            long now,
            String state,
            Object response,
            Integer status,
            String code)
            throws SQLException {
        var p = lease.owner;
        changed(
                update(
                        c,
                        "UPDATE studio_builder_operation_view SET state_code=?,finished_at=?,"
                                + "response_json=?,error_status=?,error_code=? WHERE "
                                + SESSION
                                + " AND request_key=? AND expected_revision=? AND request_digest=?"
                                + " AND action_code=? AND state_code='processing'",
                        state,
                        now,
                        response,
                        status,
                        code,
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        lease.id,
                        lease.key,
                        lease.revision,
                        lease.hash,
                        lease.action));
        if (lease.key.startsWith(DISPATCH_PREFIX))
            new BuilderQueue(p, lease.id)
                    .finish(c, lease.key.substring(DISPATCH_PREFIX.length()), code);
    }

    private <T> T run(boolean write, Jdbc.Work<T> work) throws Exception {
        try {
            return write ? db.tx(work) : db.read(work);
        } catch (SQLException | PersistenceException | DataAccessException e) {
            // MyBatis and Spring wrap the same schema errors that JDBC exposes directly.
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof SQLException sql && missingSchema(sql))
                    throw fail(503, "BUILDER_SCHEMA_REQUIRED");
            }
            throw e;
        }
    }

    private static boolean missingSchema(SQLException error) {
        return "42S02".equals(error.getSQLState())
                || "42S22".equals(error.getSQLState())
                || error.getErrorCode() == 42102
                || error.getErrorCode() == 42104;
    }
}
