package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.Executor;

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
    private static final String SESSIONS = """
              FROM studio_agent_session_view s
              JOIN studio_agent_delivery_view o ON o.tenant_id=s.tenant_id AND o.workspace_id=s.workspace_id
               AND o.user_id=s.user_id AND o.session_id=s.session_id AND o.delivery_status='acknowledged'
            """;
    private static final String OWNER = """
             WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=?
               AND s.official_session_id IS NOT NULL
               AND NOT EXISTS (SELECT 1 FROM studio_agent_delivery_view d WHERE
            """ + SAME_SESSION + " AND " + ORIGIN_MARKER + " AND d.request_key<>o.request_key)";
    // A gateway release may continue a conversation from this same deployment.
    // An unrelated release, a debug marker or an unmarked channel session is never a grant.
    private static String plazaFilter(boolean pinDeployment) {
        return """
                AND o.request_key LIKE 'origin:plaza:%' AND EXISTS (
                  SELECT 1 FROM studio_agent_deployment_view p
                  JOIN studio_agent_release_view active_release
                    ON active_release.tenant_id=p.tenant_id AND active_release.space_id=p.space_id
                   AND active_release.user_id=p.user_id AND active_release.agent_id=p.agent_id
                   AND active_release.id=p.release_id
                  JOIN studio_agent_release_view original_release
                    ON original_release.tenant_id=p.tenant_id AND original_release.space_id=p.space_id
                   AND original_release.user_id=p.user_id AND original_release.agent_id=p.agent_id
                 WHERE p.tenant_id=s.tenant_id AND p.space_id=s.workspace_id AND p.user_id=s.user_id
                   AND p.agent_id=s.agent_id AND original_release.configuration_revision=s.configuration_revision
                   AND o.request_key=CONCAT('origin:plaza:',original_release.id)
                   AND (original_release.id=p.release_id OR (
                       EXISTS (SELECT 1 FROM studio_agent_binding b
                                WHERE b.tenant_id=p.tenant_id AND b.space_id=p.space_id AND b.agent_id=p.agent_id
                                  AND b.revision=active_release.configuration_revision AND b.binding_type IN ('execution_model','decision_model'))
                       AND EXISTS (SELECT 1 FROM studio_agent_deploy_log h
                                    WHERE h.tenant_id=p.tenant_id AND h.space_id=p.space_id AND h.user_id=p.user_id
                                      AND h.agent_id=p.agent_id AND h.deployment_id=p.id
                                      AND h.release_id=original_release.id AND h.revision<p.revision)))
                """ + (pinDeployment ? " AND p.id=? AND p.release_id=?" : "") + ")";
    }
    private static final String COLUMNS = "SELECT s.session_id,s.agent_id,s.created_at,s.configuration_revision,"
            + " s.official_session_id,s.official_runtime_session_id,s.engine,o.request_key AS origin,"
            + " (SELECT COUNT(*) FROM studio_agent_delivery_view d WHERE " + SAME_SESSION
            + " AND d.request_key NOT LIKE '%:%' AND d.delivery_status='acknowledged') AS admitted,"
            + " (SELECT COUNT(*) FROM studio_agent_delivery_view d WHERE " + SAME_SESSION
            + " AND d.delivery_status NOT IN ('acknowledged','not_dispatched')) AS unresolved ";
    private static final String SELECT = COLUMNS + SESSIONS + OWNER;
    // The index is a projection, never an authorization source or a deletion precondition.
    private static final String PAGE = COLUMNS + ",v.value_text AS sealed_summary,h.digest AS summary_digest "
            + SESSIONS + SessionSummaryIndex.JOIN + OWNER;
    private static final String BUILDER_PAGE = """
            SELECT b.session_id,'studio-internal-builder-v2' AS agent_id,
                CONCAT(REPLACE(CAST(TIMESTAMPADD(SECOND,FLOOR(b.updated_at/1000),
                    TIMESTAMP '1970-01-01 00:00:00') AS CHAR(19)),' ','T'),
                    '.',LPAD(MOD(b.updated_at,1000),3,'0'),'Z') AS created_at,
                b.revision AS configuration_revision,NULL AS official_session_id,NULL AS official_runtime_session_id,
                NULL AS engine,'builder' AS origin,0 AS admitted,0 AS unresolved,NULL AS sealed_summary,
                NULL AS summary_digest,b.title,b.last_run,b.created_at AS started_at
            FROM (
            """ + io.agentstudio.platform.persistence.BuilderStore.HISTORY + ") b";
    private static final String UNKNOWN = "SESSION_STATE_UNKNOWN";
    private static final String ACTIVE = "SESSION_ACTIVE";
    private final Jdbc db;
    private final ExecutionLinks execution;
    private final SessionSummaryIndex index;

    public DebugSessionHistory(Resources resources, ExecutionLinks execution, Executor readers) {
        this.db = resources.db;
        this.execution = execution;
        this.index = new SessionSummaryIndex(resources, readers);
        execution.sessionHistory = this;
    }

    static boolean activePlaza(Connection c, WorkspacePrincipal p, String id) throws SQLException {
        return one(c, "SELECT s.session_id " + SESSIONS + OWNER + " AND s.session_id=? " + plazaFilter(false),
                p.tenantId(), p.workspaceId(), p.userId(), id) != null;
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
        String filter() {
            return deployment == null ? " AND o.request_key IN " + ORIGINS : " " + plazaFilter(true);
        }

        Object[] args(Object... tail) {
            var values = new ArrayList<Object>(List.of(actor.tenantId(), actor.spaceId(), actor.userId()));
            if (deployment != null) Collections.addAll(values, deployment, release);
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
        int size = positive(query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT), DirectoryPageSize.MAX);
        var result = ConfigurationStore.JSON.createObjectNode().put("page", page).put("pageSize", size);
        var items = result.putArray("items");
        var sessions = db.tx(c -> {
            var scope = scope(c, actor, app, query.get("deploymentId"), false);
            String filter = scope.filter() + (app == null ? "" : " AND s.agent_id=?");
            if (app == null) {
                // Ordinary created_at is ISO UTC. Builder timestamps are UTC epoch milliseconds.
                var bothScopes = scope.args(scope.args());
                var count = one(c, "SELECT (SELECT COUNT(*) " + SESSIONS + OWNER + filter
                        + ") + (SELECT COUNT(*) FROM studio_builder_session_view WHERE tenant_id=?"
                        + " AND space_id=? AND user_id=? AND revision>0) AS n", bothScopes);
                result.put("total", number(count, "n"));
                var args = new ArrayList<Object>();
                args.add(SessionSummaryIndex.scope(actor.principal()));
                Collections.addAll(args, bothScopes);
                String queryPage = COLUMNS + ",v.value_text AS sealed_summary,h.digest AS summary_digest,"
                        + " NULL AS title,NULL AS last_run,NULL AS started_at " + SESSIONS
                        + SessionSummaryIndex.JOIN + OWNER + filter + " UNION ALL " + BUILDER_PAGE
                        + " ORDER BY created_at DESC,session_id DESC";
                return io.agentstudio.platform.persistence.PlatformOrm.page(c, queryPage, args, (long)(page - 1) * size, size);
            }
            var count = one(c, "SELECT COUNT(*) AS n " + SESSIONS + OWNER + filter, scope.args());
            result.put("total", number(count, "n"));
            var args = new ArrayList<Object>();
            args.add(SessionSummaryIndex.scope(actor.principal()));
            Collections.addAll(args, scope.args(size, (page - 1) * size));
            return rows(c, PAGE + filter + " ORDER BY s.created_at DESC,s.session_id DESC LIMIT ? OFFSET ?",
                    args.toArray());
        });
        // Never fetch or schedule a transcript simply because its row was listed.
        for (var row : sessions) {
            if ("builder".equals(row.get("origin"))) {
                items.add(BuilderObservation.summary(actor.principal(), row));
                continue;
            }
            var item = index.read(actor.principal(), row);
            if (app == null) item.put("agentId", text(row, "agent_id"));
            items.add(item);
        }
        return result;
    }

    /** An explicit request for a single visible session may populate its missing summary. */
    public ObjectNode summary(Accounts.Actor actor, String app, String deployment, String id) throws Exception {
        var row = db.read(c -> {
            var scope = scope(c, actor, app, deployment, false);
            var args = new ArrayList<Object>();
            args.add(SessionSummaryIndex.scope(actor.principal()));
            Collections.addAll(args, scope.args(id));
            return one(c, PAGE + scope.filter() + " AND s.agent_id=? AND s.session_id=?", args.toArray());
        });
        if (row == null) throw fail(404, "SESSION_NOT_FOUND");
        var stored = index.read(actor.principal(), row);
        if (!stored.path("summaryPending").asBoolean()) return stored;
        return liveSummary(actor.principal(), row, true);
    }

    /** Called only with a complete authorized runtime snapshot, after private markers were stripped. */
    public void observe(WorkspacePrincipal owner, JsonNode link, JsonNode raw) {
        index.observe(owner, link, raw);
    }

    void firstAccepted(WorkspacePrincipal owner, JsonNode link, String input) {
        index.firstAccepted(owner, link, title(input));
    }

    static Map<String, Object> observed(Connection c, WorkspacePrincipal owner, JsonNode link) throws SQLException {
        return one(c, COLUMNS + SESSIONS + OWNER
                + " AND (o.request_key IN " + ORIGINS + " OR o.request_key LIKE 'origin:plaza:%')"
                + " AND s.session_id=? AND s.agent_id=? AND s.configuration_revision=?"
                + " AND s.official_session_id=? AND s.official_runtime_session_id=? AND s.engine=?",
                owner.tenantId(), owner.workspaceId(), owner.userId(), link.path("id").textValue(),
                link.path("agentId").textValue(), link.path("configurationRevision").asLong(),
                link.path("officialSessionId").textValue(), link.path("officialRuntimeSessionId").textValue(),
                link.path("engine").textValue());
    }

    static ObjectNode unavailable(Map<String, Object> row) {
        return ConfigurationStore.JSON.createObjectNode()
                .put("sessionId", text(row, "session_id")).put("title", "未命名会话")
                .put("createdAt", text(row, "created_at")).put("updatedAt", text(row, "created_at"))
                .putNull("lastRunId").putNull("traceId")
                .put("canDelete", false).put("deleteBlockedReason", UNKNOWN);
    }

    private ObjectNode liveSummary(WorkspacePrincipal owner, Map<String, Object> row, boolean remember) {
        try {
            var raw = execution.historyEvents(owner, text(row, "session_id"));
            var item = project(owner, row, raw);
            if (remember) {
                if (!item.hasNonNull("lastRunId")) return item.put("summaryPending", true);
                index.remember(owner, row, raw, item);
            }
            return item;
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
            return unavailable(row).put("summaryPending", true);
        }
    }

    static String title(String input) {
        String text = input.replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
        return text.substring(0, text.offsetByCodePoints(0, Math.min(60, text.codePointCount(0, text.length()))));
    }

    static ObjectNode project(WorkspacePrincipal owner, Map<String, Object> row, JsonNode raw) {
        var item = unavailable(row);
        String id = text(row, "session_id");
        var runs = LegacyExecutionProjection.runs(node(Map.of("id", id)),
                node(Map.of("id", text(row, "agent_id"))), raw);
        var roots = new HashSet<String>();
        for (var event : raw) {
            if (!LegacyExecutionProjection.root(event)
                    || !LegacyExecutionProjection.type(event).equals("session.run_started")) continue;
            String runId = event.at("/payload/run_id").asText("");
            if (runId.isBlank() || runId.length() > 128 || !roots.add(runId)) return item;
        }
        // Do not present an earlier turn's trace as current when admissions outpace the transcript.
        if (number(row, "unresolved") != 0 || roots.size() != number(row, "admitted") || roots.isEmpty())
            return item;
        String reason = null;
        JsonNode last = null;
        boolean titled = false;
        for (var run : runs) {
            if (!roots.contains(run.path("id").asText())) continue;
            last = run;
            if (!titled && !run.path("input").asText().isBlank()) {
                String title = title(run.path("input").asText());
                if (!title.isEmpty()) {
                    item.put("title", title);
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
            item.put("traceId", OfficialRunExport.traceId(owner, id, runId));
        for (String field : List.of("endedAt", "startedAt", "createdAt"))
            if (!last.path(field).asText().isBlank()) {
                item.put("updatedAt", last.get(field).asText());
                break;
            }
        if (reason == null) {
            item.put("canDelete", true).remove("deleteBlockedReason");
        } else item.put("deleteBlockedReason", reason);
        return item;
    }

    private static Map<String, Object> scoped(Connection c, Scope scope, String id) throws SQLException {
        var row = one(c, SELECT + scope.filter() + " AND s.agent_id=? AND s.session_id=?", scope.args(id));
        if (row == null) throw fail(404, "SESSION_NOT_FOUND");
        return row;
    }

    public void requireSession(Accounts.Actor actor, String app, String deployment, String id) throws Exception {
        db.read(c -> scoped(c, scope(c, actor, app, deployment, false), RequestFields.uuid(id)));
    }

    public Map<String, Object> delete(Accounts.Actor actor, String app, String deployment, String id) throws Exception {
        var scope = db.read(c -> scope(c, actor, app, deployment, false));
        var before = db.read(c -> scoped(c, scope, id));
        var state = liveSummary(actor.principal(), before, false);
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
