package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

/** Owner-only history. Server-reserved origins separate personal debugging and plaza releases. */
public final class DebugSessionHistory {
    private static final String ORIGINS = "('origin:python_debug','origin:debug')";
    private static final String ORIGIN_MARKER = "(request_key IN " + ORIGINS + " OR request_key LIKE 'origin:plaza:%')";
    private static final String SAME_SESSION = """
            d.tenant_id=s.tenant_id AND d.workspace_id=s.workspace_id
            AND d.user_id=s.user_id AND d.session_id=s.session_id
            """;
    public static final String VISIBLE = "NOT EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE "
            + SAME_SESSION + " AND " + ORIGIN_MARKER + " AND d.delivery_status='deleted')";
    static final String DEBUG = "EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE "
            + SAME_SESSION + " AND d.request_key IN " + ORIGINS + " AND d.delivery_status='acknowledged')";
    private static final String SCOPED = """
             FROM studio_agent_session_view s
            WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=?
              AND s.official_session_id IS NOT NULL
              AND EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE
            """ + SAME_SESSION + " AND d.request_key IN (?,?) AND d.delivery_status='acknowledged')"
            + " AND (?=0 OR s.configuration_revision=?)";
    private static final String SELECT = "SELECT s.session_id,s.agent_id,s.created_at,"
            + " (SELECT COUNT(*) FROM studio_agent_delivery_view d WHERE " + SAME_SESSION
            + " AND d.request_key NOT LIKE '%:%' AND d.delivery_status='acknowledged') AS admitted,"
            + " (SELECT COUNT(*) FROM studio_agent_delivery_view d WHERE " + SAME_SESSION
            + " AND d.delivery_status NOT IN ('acknowledged','not_dispatched')) AS unresolved " + SCOPED;
    private static final String UNKNOWN = "SESSION_STATE_UNKNOWN";
    private static final String ACTIVE = "SESSION_ACTIVE";
    private final Jdbc db;
    private final ExecutionLinks execution;
    private final Executor readers;

    public DebugSessionHistory(Jdbc db, ExecutionLinks execution, Executor readers) {
        this.db = db;
        this.execution = execution;
        this.readers = readers;
    }

    static boolean activePlaza(Connection c, WorkspacePrincipal p, String id) throws SQLException {
        return one(c, """
                SELECT s.session_id FROM studio_agent_session_view s
                  JOIN studio_agent_deployment_view p
                    ON p.tenant_id=s.tenant_id AND p.space_id=s.workspace_id AND p.user_id=s.user_id
                   AND p.agent_id=s.agent_id
                  JOIN studio_agent_release_view r
                    ON r.tenant_id=s.tenant_id AND r.space_id=s.workspace_id AND r.user_id=s.user_id
                   AND r.agent_id=s.agent_id AND r.id=p.release_id AND r.configuration_revision=s.configuration_revision
                  JOIN studio_agent_delivery_view d
                    ON d.tenant_id=s.tenant_id AND d.workspace_id=s.workspace_id AND d.user_id=s.user_id
                   AND d.session_id=s.session_id AND d.request_key=CONCAT('origin:plaza:',r.id)
                   AND d.delivery_status='acknowledged'
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=? AND s.session_id=?
                """, p.tenantId(), p.workspaceId(), p.userId(), id) != null;
    }

    static String plazaRelease(Connection c, WorkspacePrincipal p, String id) throws SQLException {
        var row = one(c, """
                SELECT request_key FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND delivery_status='acknowledged' AND request_key LIKE 'origin:plaza:%'
                """, p.tenantId(), p.workspaceId(), p.userId(), id);
        return row == null ? null : text(row, "request_key").substring("origin:plaza:".length());
    }

    private record Scope(Accounts.Actor actor, String app, String deployment, String release, long revision) {
        Object[] args(Object... tail) {
            var values = new ArrayList<Object>(List.of(actor.tenantId(), actor.spaceId(), actor.userId(),
                    release == null ? "origin:debug" : "origin:plaza:" + release,
                    release == null ? "origin:python_debug" : "origin:plaza:" + release,
                    revision, revision));
            if (app != null) values.add(app);
            Collections.addAll(values, tail);
            return values.toArray();
        }
    }

    private static Scope scope(Connection c, Accounts.Actor actor, String app, String deployment, boolean lock)
            throws SQLException {
        if (deployment == null) return new Scope(actor, app, null, null, 0);
        if (app == null) throw fail(400, "APPLICATION_ID_REQUIRED");
        var active = one(c, """
                SELECT d.release_id, r.configuration_revision
                  FROM studio_agent_deployment_view d JOIN studio_agent_release_view r
                    ON d.tenant_id=r.tenant_id AND d.space_id=r.space_id AND d.user_id=r.user_id
                   AND d.agent_id=r.agent_id AND d.release_id=r.id
                 WHERE d.tenant_id=? AND d.space_id=? AND d.user_id=? AND d.agent_id=? AND d.id=?
                """ + (lock ? " FOR UPDATE" : ""), actor.tenantId(), actor.spaceId(), actor.userId(),
                app, RequestFields.uuid(deployment));
        if (active == null) throw fail(404, "AGENT_DEPLOYMENT_NOT_FOUND");
        return new Scope(actor, app, deployment, text(active, "release_id"), number(active, "configuration_revision"));
    }

    static boolean isDebug(Connection c, WorkspacePrincipal p, String id) throws SQLException {
        return one(c, """
                SELECT session_id FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND delivery_status='acknowledged' AND request_key IN
                """ + ORIGINS, p.tenantId(), p.workspaceId(), p.userId(), id) != null;
    }

    // A turn claim and a soft delete serialize on the same origin. No I/O under this lock.
    static void lockVisible(Connection c, WorkspacePrincipal p, String id) throws SQLException {
        var marker = one(c, """
                SELECT delivery_status FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND
                """ + ORIGIN_MARKER + " FOR UPDATE", p.tenantId(), p.workspaceId(), p.userId(), id);
        if (marker != null && !"acknowledged".equals(text(marker, "delivery_status")))
            throw fail(404, "SESSION_NOT_FOUND");
    }

    private static int positive(String value, int max) {
        if (!value.matches("[1-9][0-9]{0,6}") || Integer.parseInt(value) > max)
            throw fail(400, "INVALID_PAGINATION");
        return Integer.parseInt(value);
    }

    public ObjectNode page(Accounts.Actor actor, String app, Map<String, String> query) throws Exception {
        if (!Set.of("page", "pageSize", "deploymentId").containsAll(query.keySet()))
            throw fail(400, "INVALID_PAGINATION");
        int page = positive(query.getOrDefault("page", "1"), 1_000_000);
        int size = positive(query.getOrDefault("pageSize", "10"), 20);
        var result = ConfigurationStore.JSON.createObjectNode().put("page", page).put("pageSize", size);
        var items = result.putArray("items");
        String filter = app == null ? "" : " AND s.agent_id=?";
        var sessions = db.tx(c -> {
            var scope = scope(c, actor, app, query.get("deploymentId"), false);
            var count = one(c, "SELECT COUNT(*) AS n " + SCOPED + filter, scope.args());
            result.put("total", number(count, "n"));
            return rows(c, SELECT + filter + " ORDER BY s.created_at DESC,s.session_id DESC LIMIT ? OFFSET ?",
                    scope.args(size, (page - 1) * size));
        });
        // One deadline for the entire page. A slow runtime never hides the other sessions.
        var pending = new ArrayList<CompletableFuture<ObjectNode>>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (var row : sessions) {
            try {
                pending.add(CompletableFuture.supplyAsync(() -> summary(actor, text(row, "agent_id"), row), readers));
            } catch (RejectedExecutionException busy) {
                pending.add(CompletableFuture.completedFuture(unavailable(row)));
            }
        }
        try {
            for (int i = 0; i < sessions.size(); i++) {
                var row = sessions.get(i);
                ObjectNode item;
                try {
                    item = pending.get(i).get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                } catch (TimeoutException | ExecutionException unavailable) {
                    item = unavailable(row);
                }
                if (app == null) item.put("agentId", text(row, "agent_id"));
                items.add(item);
            }
        } finally {
            pending.forEach(f -> f.cancel(false));
        }
        return result;
    }

    private static ObjectNode unavailable(Map<String, Object> row) {
        return ConfigurationStore.JSON.createObjectNode()
                .put("sessionId", text(row, "session_id")).put("title", "未命名会话")
                .put("createdAt", text(row, "created_at")).put("updatedAt", text(row, "created_at"))
                .putNull("lastRunId").putNull("traceId")
                .put("canDelete", false).put("deleteBlockedReason", UNKNOWN);
    }

    private ObjectNode summary(Accounts.Actor actor, String app, Map<String, Object> row) {
        var item = unavailable(row);
        String id = text(row, "session_id");
        try {
            var raw = execution.historyEvents(actor.principal(), id);
            var runs = LegacyExecutionProjection.runs(node(Map.of("id", id)), node(Map.of("id", app)), raw);
            var roots = new HashSet<String>();
            for (var event : raw)
                if (LegacyExecutionProjection.root(event)
                        && LegacyExecutionProjection.type(event).equals("session.run_started"))
                    roots.add(event.at("/payload/run_id").asText());
            String reason = number(row, "unresolved") != 0 || roots.size() != number(row, "admitted")
                    || roots.isEmpty() ? UNKNOWN : null;
            JsonNode last = null;
            boolean titled = false;
            for (var run : runs) {
                if (!roots.contains(run.path("id").asText())) continue;
                last = run;
                if (!titled && !run.path("input").asText().isBlank()) {
                    String title = run.path("input").asText().replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
                    if (!title.isEmpty()) {
                        item.put("title", title.substring(0, title.offsetByCodePoints(0,
                                Math.min(60, title.codePointCount(0, title.length())))));
                        titled = true;
                    }
                }
                String state = run.path("status").asText();
                if (state.equals("running") || state.equals("interrupt_requested")) reason = ACTIVE;
                else if (!ACTIVE.equals(reason) && (!Set.of("succeeded", "failed", "cancelled", "timed_out").contains(state)
                        || run.path("errorCode").asText("").endsWith("_UNKNOWN"))) reason = UNKNOWN;
            }
            if (last == null) return item;
            String runId = last.path("id").asText();
            item.put("lastRunId", runId);
            if (LegacyExecutionProjection.uuid(runId))
                item.put("traceId", OfficialRunExport.traceId(actor.principal(), id, runId));
            for (String field : List.of("endedAt", "startedAt", "createdAt"))
                if (!last.path(field).asText().isBlank()) {
                    item.put("updatedAt", last.get(field).asText());
                    break;
                }
            if (reason == null) {
                item.put("canDelete", true).remove("deleteBlockedReason");
            } else item.put("deleteBlockedReason", reason);
            return item;
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            return unavailable(row);
        }
    }

    private static Map<String, Object> scoped(Connection c, Scope scope, String id) throws SQLException {
        var row = one(c, SELECT + " AND s.agent_id=? AND s.session_id=?", scope.args(id));
        if (row == null) throw fail(404, "SESSION_NOT_FOUND");
        return row;
    }

    public void requireSession(Accounts.Actor actor, String app, String deployment, String id) throws Exception {
        db.read(c -> scoped(c, scope(c, actor, app, deployment, false), RequestFields.uuid(id)));
    }

    public Map<String, Object> delete(Accounts.Actor actor, String app, String deployment, String id) throws Exception {
        var scope = db.read(c -> scope(c, actor, app, deployment, false));
        var before = db.read(c -> scoped(c, scope, id));
        var state = summary(actor, app, before);
        if (!state.path("canDelete").asBoolean()) throw fail(409, state.path("deleteBlockedReason").asText());
        return db.tx(c -> {
            if (!scope.equals(scope(c, actor, app, deployment, true))) throw fail(409, UNKNOWN);
            lockVisible(c, actor.principal(), id);
            // A new in-flight or acknowledged turn invalidates the prior runtime observation.
            if (!before.equals(scoped(c, scope, id))) throw fail(409, UNKNOWN);
            if (update(c, """
                    UPDATE studio_agent_delivery_view SET delivery_status='deleted'
                     WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                       AND delivery_status='acknowledged' AND
                    """ + ORIGIN_MARKER, actor.tenantId(), actor.spaceId(), actor.userId(), id) != 1)
                throw fail(409, UNKNOWN);
            audit(c, actor, deployment == null ? "agent.session.delete" : "plaza.session.delete", id);
            return Map.of("deleted", true, "sessionId", id);
        });
    }
}
