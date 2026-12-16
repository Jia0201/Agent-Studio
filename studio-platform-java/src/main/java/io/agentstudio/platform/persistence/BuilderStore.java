package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.context.WorkspacePrincipal;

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
            JsonNode replay) {}

    public JsonNode get(WorkspacePrincipal p, String id) throws Exception {
        return run(false, c -> state(c, p, id));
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

    public List<JsonNode> list(WorkspacePrincipal p) throws Exception {
        return run(
                false,
                c -> {
                    var result = new ArrayList<JsonNode>();
                    for (var row :
                            rows(
                                    c,
                                    "SELECT session_id,revision,draft_mode,agent_name,updated_at"
                                            + " FROM studio_builder_session_view WHERE "
                                            + OWNER
                                            + " AND revision>0 ORDER BY updated_at DESC,session_id"
                                            + " DESC LIMIT 50",
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId())) {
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
                            rows(
                                    c,
                                    "SELECT session_id,action_code,state_code,created_at"
                                            + " FROM studio_builder_operation_view WHERE "
                                            + OWNER
                                            + " ORDER BY created_at DESC,request_key DESC LIMIT 50",
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId())) {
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
                    if (expectedRevision == 0) {
                        update(
                                c,
                                "INSERT INTO studio_builder_session_view"
                                    + " (tenant_id,space_id,user_id,session_id,revision,agent_name,created_at,updated_at)"
                                    + " VALUES (?,?,?,?,0,'',?,?) ON DUPLICATE KEY UPDATE"
                                    + " session_id=?",
                                p.tenantId(),
                                p.workspaceId(),
                                p.userId(),
                                id,
                                now,
                                now,
                                id);
                    }
                    var head =
                            one(
                                    c,
                                    "SELECT revision,pending_key FROM studio_builder_session_view"
                                            + " WHERE "
                                            + SESSION
                                            + " FOR UPDATE",
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId(),
                                    id);
                    if (head == null) throw fail(404, "BUILDER_SESSION_NOT_FOUND");
                    var prior =
                            one(
                                    c,
                                    "SELECT"
                                        + " session_id,expected_revision,request_digest,action_code,state_code,error_status,error_code,response_json,created_at"
                                        + " FROM studio_builder_operation_view WHERE "
                                            + OWNER
                                            + " AND request_key=?",
                                    p.tenantId(),
                                    p.workspaceId(),
                                    p.userId(),
                                    key);
                    if (prior != null) {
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
                                            JSON.readTree(text(prior, "response_json")));
                            case "failed" ->
                                    throw fail(
                                            (int) number(prior, "error_status"),
                                            text(prior, "error_code"));
                            default -> throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
                        };
                    }
                    if (number(head, "revision") != expectedRevision)
                        throw fail(409, "REVISION_CONFLICT");
                    if (head.get("pending_key") != null)
                        throw fail(409, "BUILDER_OPERATION_IN_PROGRESS");
                    JsonNode state = expectedRevision == 0 ? null : state(c, p, id);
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
                    update(
                            c,
                            "UPDATE studio_builder_session_view SET pending_key=? WHERE " + SESSION,
                            key,
                            p.tenantId(),
                            p.workspaceId(),
                            p.userId(),
                            id);
                    return new Lease(p, id, expectedRevision, key, hash, action, now, state, null);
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
        if (updatePreference) {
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
                    lease.startedAt,
                    lease.startedAt,
                    mode,
                    lease.startedAt);
        }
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
    }

    private <T> T run(boolean write, Jdbc.Work<T> work) throws Exception {
        try {
            return write ? db.tx(work) : db.read(work);
        } catch (SQLException e) {
            if ("42S02".equals(e.getSQLState())
                    || "42S22".equals(e.getSQLState())
                    || e.getErrorCode() == 42102
                    || e.getErrorCode() == 42104) throw fail(503, "BUILDER_SCHEMA_REQUIRED");
            throw e;
        }
    }
}
