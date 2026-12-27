package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.ConfigurationStore.hash;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;

/**
 * Pending user commands have private q: keys, distinct from the qb- execution receipts. All
 * mutations, including claim and finish, hold the owning session lock first.
 */
record BuilderQueue(WorkspacePrincipal p, String id) {
    private enum Outcome {
        SUCCEEDED,
        CANCELLED,
        RETRIED
    }

    private static final String ENTRY_PREFIX = "q:";
    private static final int CAPACITY = 20;
    private static final String SCOPE = "tenant_id=? AND space_id=? AND user_id=? AND session_id=?";
    private static final String ACTIVE =
            " AND action_code IN ('queue_start','queue_message')"
                    + " AND state_code IN ('queued','failed')";
    private static final String TABLE = "studio_builder_operation_view";
    private static final String ORDER = " ORDER BY created_at,request_key";

    record SessionLock(long revision, String pendingKey, String currentKey, boolean inserted) {}

    private boolean insertSession(Connection c, String pending) throws SQLException {
        long now = System.currentTimeMillis();
        try {
            update(
                    c,
                    "INSERT INTO studio_builder_session_view"
                        + " (tenant_id,space_id,user_id,session_id,revision,agent_name,created_at,updated_at,pending_key)"
                        + " VALUES (?,?,?,?,0,'',?,?,?)",
                    p.tenantId(),
                    p.workspaceId(),
                    p.userId(),
                    id,
                    now,
                    now,
                    pending);
            return true;
        } catch (SQLException conflict) {
            if (conflict.getErrorCode() == 1062 || "23505".equals(conflict.getSQLState())) return false;
            throw conflict;
        }
    }

    SessionLock lock(Connection c, boolean create) throws SQLException {
        return lock(c, create, null);
    }

    SessionLock lock(Connection c, boolean create, String initialPending) throws SQLException {
        // A successful insert owns the new row until commit. Never infer this from
        // an upsert's affected row count, which depends on the MySQL client flags.
        if (create && insertSession(c, initialPending)) return new SessionLock(0, initialPending, null, true);
        var row =
                one(
                        c,
                        "SELECT revision,pending_key,current_key FROM studio_builder_session_view WHERE "
                                + SCOPE
                                + " FOR UPDATE",
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        id);
        if (row == null) throw fail(404, "BUILDER_SESSION_NOT_FOUND");
        return new SessionLock(number(row, "revision"), (String) row.get("pending_key"),
                (String) row.get("current_key"), false);
    }

    private Map<String, Object> entry(Connection c, String key) throws SQLException {
        return one(
                c,
                "SELECT request_key,request_digest,expected_revision,action_code,state_code,"
                        + "response_json AS root_ref,created_at,error_code FROM "
                        + TABLE
                        + " WHERE "
                        + SCOPE
                        + " AND request_key=?",
                p.tenantId(),
                p.workspaceId(),
                p.userId(),
                id,
                ENTRY_PREFIX + key);
    }

    // Bounded at write time. Never hydrate attachment bodies for status polling.
    private static final String SNAPSHOT =
            """
            SELECT o.request_key,o.action_code,o.state_code,o.error_code,v.field_name,v.value_text
            FROM studio_builder_operation_view o
            JOIN studio_value_node v ON v.root_id=o.response_json
              AND ((v.parent_id=v.root_id AND v.field_name IN ('input','mode','builderDeploymentId'))
                OR v.field_name='name')
            WHERE o.tenant_id=? AND o.space_id=? AND o.user_id=? AND o.session_id=?
            """
                    + ACTIVE
                    + " ORDER BY o.created_at,o.request_key,v.position_no";

    ObjectNode snapshot(Connection c, SessionLock session) throws SQLException {
        var result = JSON.createObjectNode();
        var items = result.putArray("items");
        String running = session.pendingKey();
        if (running != null) result.put("runningKey", running);
        try (var query = statement(c, SNAPSHOT, p.tenantId(), p.workspaceId(), p.userId(), id);
                var rows = query.executeQuery()) {
            ObjectNode item = null;
            while (rows.next()) {
                String key = rows.getString("request_key").substring(ENTRY_PREFIX.length());
                if (item == null || !item.path("id").asText().equals(key)) {
                    String action =
                            rows.getString("action_code").equals("queue_start")
                                    ? "start"
                                    : "message";
                    boolean executing = (BuilderStore.DISPATCH_PREFIX + key).equals(running);
                    item =
                            items.addObject()
                                    .put("id", key)
                                    .put("action", action)
                                    .put(
                                            "state",
                                            executing ? "running" : rows.getString("state_code"));
                    String error = rows.getString("error_code");
                    if (error != null) item.put("error", error);
                    item.putArray("attachmentNames");
                }
                String field = rows.getString("field_name");
                String value = rows.getString("value_text");
                if (field.equals("name")) item.withArray("attachmentNames").add(value);
                else item.put(field, value);
            }
        }
        return result;
    }

    private void insert(
            Connection c,
            String key,
            String digest,
            long revision,
            String action,
            long created,
            Object root)
            throws SQLException {
        try {
            update(
                    c,
                    "INSERT INTO studio_builder_operation_view"
                        + " (tenant_id,space_id,user_id,session_id,request_key,request_digest,expected_revision,action_code,state_code,created_at,response_json)"
                        + " VALUES (?,?,?,?,?,?,?,?,'queued',?,?)",
                    p.tenantId(),
                    p.workspaceId(),
                    p.userId(),
                    id,
                    ENTRY_PREFIX + key,
                    digest,
                    revision,
                    action,
                    created,
                    root);
        } catch (SQLException e) {
            if (e.getErrorCode() == 1062 || "23505".equals(e.getSQLState()))
                throw fail(409, "IDEMPOTENCY_CONFLICT");
            throw e;
        }
    }

    // The caller owns the session lock and has proved the queue is empty.
    void insertHead(Connection c, String key, long revision, JsonNode command, long created) throws Exception {
        String payload = json(command);
        insert(c, key, hash(payload), revision, revision == 0 ? "queue_start" : "queue_message",
                created, document(c, payload));
    }

    void enqueue(Connection c, String key, JsonNode cmd) throws Exception {
        boolean start = cmd.path("action").asText().equals("start");
        var session = lock(c, start);
        // The operation's unique key still guards against a key reused across sessions.
        if (session.inserted()) {
            insertHead(c, key, 0, cmd, System.currentTimeMillis());
            return;
        }
        String payload = json(cmd), digest = hash(payload);
        // A retired entry must still deduplicate, but must not count towards capacity.
        var count =
                one(
                        c,
                        "SELECT (SELECT request_digest FROM " + TABLE + " WHERE " + SCOPE
                                + " AND request_key=?) AS prior_digest,"
                                + " COUNT(*) AS total,MAX(created_at) AS last_at FROM "
                                + TABLE
                                + " WHERE "
                                + SCOPE
                                + ACTIVE,
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        id,
                        ENTRY_PREFIX + key,
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        id);
        if (count.get("prior_digest") != null) {
            if (!digest.equals(text(count, "prior_digest"))) throw fail(409, "IDEMPOTENCY_CONFLICT");
            return;
        }
        long revision = session.revision();
        long size = number(count, "total");
        if (start && (revision != 0 || size > 0 || session.pendingKey() != null)
                || !start && revision == 0 && size == 0) throw fail(409, "BUILDER_QUEUE_CHANGED");
        if (size >= CAPACITY) throw fail(409, "BUILDER_QUEUE_FULL");
        // Only the session lock orders producers. Millisecond clocks can collide or go backwards.
        long created =
                Math.max(System.currentTimeMillis(), size == 0 ? 0 : number(count, "last_at") + 1);
        insert(
                c,
                key,
                digest,
                revision,
                start ? "queue_start" : "queue_message",
                created,
                document(c, payload));
    }

    record Reservation(Map<String, Object> receipt, Map<String, Object> first, Map<String, Object> saved) {
        JsonNode requireHead(String key, String action) throws Exception {
            if (key == null && first == null) return null;
            if (key == null || !(ENTRY_PREFIX + key).equals(text(first, "request_key"))
                    || !"queued".equals(text(first, "state_code"))
                    || !("queue_" + action).equals(text(first, "action_code")))
                throw fail(409, "BUILDER_QUEUE_CHANGED");
            return JSON.readTree(text(first, "response_json"));
        }

        JsonNode state() throws Exception {
            if (saved == null) throw fail(404, "BUILDER_SESSION_NOT_FOUND");
            return JSON.readTree(text(saved, "response_json"));
        }
    }

    private static final String COLUMNS =
            "request_key,session_id,expected_revision,request_digest,action_code,state_code,"
                    + "error_status,error_code,created_at,";
    private static final String RECEIPT =
            "SELECT 'receipt' AS part," + COLUMNS + "response_json FROM " + TABLE
                    + " WHERE tenant_id=? AND space_id=? AND user_id=? AND request_key=?";
    private static final String FIRST =
            " UNION ALL (SELECT 'first'," + COLUMNS
                    + "CASE WHEN request_key=? AND state_code='queued' THEN response_json END"
                    + " FROM " + TABLE + " WHERE " + SCOPE + ACTIVE + ORDER + " LIMIT 1)";
    private static final String SAVED =
            " UNION ALL SELECT 'saved'," + COLUMNS + "response_json FROM " + TABLE
                    + " WHERE " + SCOPE + " AND request_key=? AND state_code='succeeded'";

    // Hold the session lock first. Each branch returns at most one row, so Jdbc can load
    // the command and previous draft together. A stale revision can only be a replay.
    Reservation reservation(Connection c, SessionLock session, long revision, String key, boolean sending)
            throws SQLException {
        String sql = RECEIPT;
        var args = new ArrayList<Object>();
        Collections.addAll(args, p.tenantId(), p.workspaceId(), p.userId(), key);
        if (session.revision() == revision && session.pendingKey() == null) {
            if (sending) {
                sql += FIRST;
                String target = key.startsWith(BuilderStore.DISPATCH_PREFIX)
                        ? ENTRY_PREFIX + key.substring(BuilderStore.DISPATCH_PREFIX.length()) : null;
                Collections.addAll(args, target, p.tenantId(), p.workspaceId(), p.userId(), id);
            }
            if (revision > 0) {
                sql += SAVED;
                Collections.addAll(args, p.tenantId(), p.workspaceId(), p.userId(), id, session.currentKey());
            }
        }
        Map<String, Object> receipt = null, first = null, saved = null;
        for (var row : rows(c, sql, args.toArray())) {
            switch (text(row, "part")) {
                case "receipt" -> receipt = row;
                case "first" -> first = row;
                case "saved" -> saved = row;
                default -> throw new SQLException("Unknown builder reservation row");
            }
        }
        return new Reservation(receipt, first, saved);
    }

    void cancelOrRetry(Connection c, String key, String replacement) throws Exception {
        var session = lock(c, false);
        if ((BuilderStore.DISPATCH_PREFIX + key).equals(session.pendingKey()))
            throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
        var item = entry(c, key);
        if (item == null) throw fail(409, "BUILDER_QUEUE_CHANGED");
        String state = text(item, "state_code");
        if (replacement != null) {
            String digest = hash("retry:" + key);
            var prior = entry(c, replacement);
            if (prior != null) {
                if (!digest.equals(text(prior, "request_digest")))
                    throw fail(409, "IDEMPOTENCY_CONFLICT");
                return;
            }
            if (!"failed".equals(state)) throw fail(409, "BUILDER_QUEUE_CHANGED");
            insert(
                    c,
                    replacement,
                    digest,
                    session.revision(),
                    text(item, "action_code"),
                    number(item, "created_at"),
                    item.get("root_ref"));
            retire(c, item, Outcome.RETRIED);
        } else {
            if ("cancelled".equals(state)) return;
            if (!"queued".equals(state) && !"failed".equals(state))
                throw fail(409, "BUILDER_QUEUE_CHANGED");
            if ("queue_start".equals(text(item, "action_code"))) {
                var next =
                        one(
                                c,
                                "SELECT request_key FROM "
                                        + TABLE
                                        + " WHERE "
                                        + SCOPE
                                        + ACTIVE
                                        + " AND request_key<>? LIMIT 1",
                                p.tenantId(),
                                p.workspaceId(),
                                p.userId(),
                                id,
                                ENTRY_PREFIX + key);
                if (next != null) throw fail(409, "BUILDER_QUEUE_START_REQUIRED");
            }
            retire(c, item, Outcome.CANCELLED);
        }
    }

    void finish(Connection c, String key, String error) throws SQLException {
        if (error != null) {
            int changed =
                    update(
                            c,
                            "UPDATE "
                                    + TABLE
                                    + " SET state_code='failed',error_code=?,finished_at=? WHERE "
                                    + SCOPE
                                    + " AND request_key=? AND state_code='queued'",
                            error,
                            System.currentTimeMillis(),
                            p.tenantId(),
                            p.workspaceId(),
                            p.userId(),
                            id,
                            ENTRY_PREFIX + key);
            if (changed != 1) throw fail(409, "BUILDER_QUEUE_CHANGED");
            return;
        }
        var item = entry(c, key);
        if (!"queued".equals(text(item, "state_code"))) throw fail(409, "BUILDER_QUEUE_CHANGED");
        retire(c, item, Outcome.SUCCEEDED);
    }

    private void retire(Connection c, Map<String, Object> item, Outcome outcome)
            throws SQLException {
        int changed =
                update(
                        c,
                        "UPDATE "
                                + TABLE
                                + " SET state_code=?,response_json=NULL,finished_at=? WHERE "
                                + SCOPE
                                + " AND request_key=?"
                                + ACTIVE,
                        outcome.name().toLowerCase(java.util.Locale.ROOT),
                        System.currentTimeMillis(),
                        p.tenantId(),
                        p.workspaceId(),
                        p.userId(),
                        id,
                        item.get("request_key"));
        if (changed != 1) throw fail(409, "BUILDER_QUEUE_CHANGED");
        // Each queue payload has a private structured root, never shared with the execution
        // receipt.
        if (outcome != Outcome.RETRIED)
            update(c, "DELETE FROM studio_value_node WHERE root_id=?", item.get("root_ref"));
    }
}
