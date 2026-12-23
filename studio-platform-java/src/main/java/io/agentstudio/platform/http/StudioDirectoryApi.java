package io.agentstudio.platform.http;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.commons.cache.SingleFlight;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.commons.concurrent.StudioExecutors;
import io.agentstudio.platform.commons.concurrent.StudioExecutors.Lane;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.DebugSessionHistory;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;

import java.util.*;
import java.util.concurrent.*;

/** Read-only scoped directory. Official events remain the only source of Agent run outcomes. */
public final class StudioDirectoryApi implements AutoCloseable {
    @FunctionalInterface
    interface EventReader {
        JsonNode read(Accounts.Actor actor, String sessionId) throws Exception;
    }

    static final int SESSION_LIMIT = 12;
    final Jdbc db;
    final EventReader events;
    final long budgetMillis;

    private final RecentRunsCache cache;
    final SingleFlight<WorkspacePrincipal, ObjectNode> reads = new SingleFlight<>(128);
    final ThreadPoolExecutor readers;

    /** Share the bounded history reader lane, owned and closed by this directory. */
    public Executor historyReaders() {
        return readers::execute;
    }

    public StudioDirectoryApi(
            Resources resources, ConfigurationStore store, ExecutionLinks execution) {
        this(resources, store, execution, StudioExecutors.defaults(), (String) null);
    }

    public StudioDirectoryApi(
            Resources resources,
            ConfigurationStore store,
            ExecutionLinks execution,
            StudioExecutors pools,
            PlatformConfiguration config) {
        this(resources.db, (a, s) -> execution.runtimeEvents(a.principal(), s, "0"), 3000, pools, new RecentRunsCache(config));
    }

    public StudioDirectoryApi(
            Resources resources,
            ConfigurationStore store,
            ExecutionLinks execution,
            StudioExecutors pools,
            String redisFile) {
        this(resources.db, (a, s) -> execution.runtimeEvents(a.principal(), s, "0"), 3000, pools, new RecentRunsCache(redisFile));
    }

    StudioDirectoryApi(Jdbc db, EventReader events, long budgetMillis) {
        this(db, events, budgetMillis, StudioExecutors.defaults(), (String) null);
    }

    StudioDirectoryApi(
            Jdbc db, EventReader events, long budgetMillis, StudioExecutors pools, String redisFile) {
        this(db, events, budgetMillis, pools, new RecentRunsCache(redisFile));
    }

    private StudioDirectoryApi(
            Jdbc db, EventReader events, long budgetMillis, StudioExecutors pools, RecentRunsCache cache) {
        this.cache = cache;
        this.db = db;
        this.events = events;
        this.budgetMillis = budgetMillis;
        readers = pools.workers(Lane.DIRECTORY);
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        if (!x.getRequestMethod().equals("GET")) return null;
        return switch (x.getRequestURI().getPath()) {
            case "/api/studio/overview" ->
                    HttpApi.ok(
                            "activity"
                                            .equals(
                                                    HttpApi.query(x.getRequestURI().getRawQuery())
                                                            .get("section"))
                                    ? cachedRuns(actor)
                                    : overview(actor));
            case "/api/studio/gallery" -> HttpApi.ok(gallery(actor));
            default -> null;
        };
    }

    public Object homeTotals(WorkspaceScope scope) throws Exception {
        return db.read(
                c -> {
                    long now = System.currentTimeMillis();
                    var args = new ArrayList<Object>();
                    String authority = scope.authority(args, now);
                    // Aggregate each collection independently, so a page with many cards and agents
                    // stays linear.
                    String apps =
                            "SELECT sc.last_seen,'applications' AS part,COUNT(g.agent_id) AS"
                                + " total,COUNT(p.id) AS published,COUNT(CASE WHEN g.agent_id IS"
                                + " NOT NULL AND (p.id IS NULL OR"
                                + " p.configuration_revision<>g.current_revision) THEN 1 END) AS"
                                + " pending FROM ("
                                    + authority
                                    + ") sc LEFT JOIN studio_agent_app_view g ON g.tenant_id=sc.tenant_id"
                                    + " AND g.workspace_id=sc.space_id AND g.created_by=sc.user_id"
                                    + " LEFT JOIN studio_agent_deployment_view d ON"
                                    + " d.tenant_id=g.tenant_id AND d.space_id=g.workspace_id AND"
                                    + " d.agent_id=g.agent_id AND d.user_id=g.created_by LEFT JOIN"
                                    + " studio_agent_release_view p ON p.id=d.release_id AND"
                                    + " p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND"
                                    + " p.user_id=d.user_id AND p.agent_id=g.agent_id GROUP BY"
                                    + " sc.last_seen";
                    String cards =
                            "SELECT sc.last_seen,'cards' AS part,COUNT(r.id) AS"
                                + " total,COALESCE(SUM(CASE WHEN r.kind='a2ui-card-guide' THEN 1 WHEN"
                                + " NULLIF(NULLIF(JSON_VALUE(v.body_json,'$.publishedVersionId'),''),'null')"
                                + " IS NOT NULL THEN 1 ELSE 0 END),0) AS published,0 AS pending FROM ("
                                    + scope.authority(args, now)
                                    + ") sc LEFT JOIN (studio_res_item_view r JOIN"
                                    + " studio_res_version_view v ON v.resource_id=r.id AND"
                                    + " v.revision=r.revision) ON r.tenant_id=sc.tenant_id AND"
                                    + " r.space_id=sc.space_id AND r.owner_id=sc.user_id AND"
                                    + " r.kind IN ('a2ui-card-guide','result-card') AND"
                                    + " r.deleted=FALSE GROUP BY sc.last_seen";
                    var records = rows(c, apps + " UNION ALL " + cards, args.toArray());
                    scope.verify(c, records, now);
                    var result = ConfigurationStore.JSON.createObjectNode();
                    for (var row : records) {
                        String part = text(row, "part");
                        var counts =
                                result.putObject(part)
                                        .put("total", number(row, "total"))
                                        .put("published", number(row, "published"));
                        if (part.equals("applications"))
                            counts.put("draft", number(row, "pending"));
                    }
                    return result;
                });
    }

    Object overview(Accounts.Actor a) throws Exception {
        var result = ConfigurationStore.JSON.createObjectNode();
        var totals =
                db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT COUNT(*) AS total, COALESCE(SUM(CASE WHEN p.id IS"
                                            + " NOT NULL THEN 1 ELSE 0 END),0) AS published,"
                                            + " COALESCE(SUM(CASE WHEN p.id IS NULL OR"
                                            + " p.configuration_revision<>g.current_revision THEN 1"
                                            + " ELSE 0 END),0) AS pending FROM studio_agent_app_view g"
                                            + " LEFT JOIN studio_agent_deployment_view d ON"
                                            + " d.tenant_id=g.tenant_id AND"
                                            + " d.space_id=g.workspace_id AND d.agent_id=g.agent_id"
                                            + " AND d.user_id=g.created_by LEFT JOIN"
                                            + " studio_agent_release_view p ON p.id=d.release_id"
                                            + " AND p.tenant_id=d.tenant_id AND"
                                            + " p.space_id=d.space_id AND p.user_id=d.user_id AND"
                                            + " p.agent_id=g.agent_id WHERE g.tenant_id=? AND"
                                            + " g.workspace_id=? AND g.created_by=?",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId()));
        result.putObject("applications")
                .put("total", number(totals, "total"))
                .put("draft", number(totals, "pending"))
                .put("published", number(totals, "published"));
        var resources =
                result.putObject("resources").put("skill", 0).put("mcp", 0).put("memory", 0);
        for (var row :
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT JSON_VALUE(v.body_json,'$.type') AS"
                                            + " resource_type,COUNT(*) AS total FROM"
                                            + " studio_res_item_view r JOIN"
                                            + " studio_res_version_view v ON v.resource_id=r.id"
                                            + " AND v.revision=r.revision WHERE r.tenant_id=? AND"
                                            + " r.space_id=? AND r.owner_id=? AND"
                                            + " r.kind='agent-resource' AND r.deleted=FALSE GROUP"
                                            + " BY JSON_VALUE(v.body_json,'$.type')",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId())))
            if (Set.of("skill", "mcp", "memory").contains(text(row, "resource_type")))
                resources.put(text(row, "resource_type"), number(row, "total"));
        var templates = result.putArray("templates");
        for (var row :
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT r.id,v.body_json FROM studio_res_item_view r JOIN"
                                            + " studio_res_version_view v ON v.resource_id=r.id"
                                            + " AND v.revision=r.revision WHERE r.tenant_id=? AND"
                                            + " r.space_id=? AND r.owner_id=? AND"
                                            + " r.kind='application-template' AND r.deleted=FALSE"
                                            + " ORDER BY r.created_at DESC LIMIT 100",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId()))) {
            var template = ConfigurationStore.JSON.readTree(text(row, "body_json"));
            templates
                    .addObject()
                    .put("id", text(row, "id"))
                    .put("name", template.path("name").asText())
                    .put("description", template.path("description").asText(""));
        }
        result.put("templatesStatus", "resource-directory");
        result.setAll(cachedRuns(a));
        return result;
    }

    Object gallery(Accounts.Actor a) throws Exception {
        // Read the release's immutable definition, never the current editing revision.
        var records =
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT g.agent_id,p.id AS"
                                            + " release_id,p.application_version_id,d.id AS"
                                            + " deployment_id,p.version_number,v.definition_json"
                                            + " FROM studio_agent_app_view g JOIN"
                                            + " studio_agent_deployment_view d ON"
                                            + " d.tenant_id=g.tenant_id AND"
                                            + " d.space_id=g.workspace_id AND d.agent_id=g.agent_id"
                                            + " AND d.user_id=g.created_by JOIN"
                                            + " studio_agent_release_view p ON p.id=d.release_id"
                                            + " AND p.tenant_id=d.tenant_id AND"
                                            + " p.space_id=d.space_id AND p.user_id=d.user_id AND"
                                            + " p.agent_id=g.agent_id JOIN studio_agent_config_view"
                                            + " v ON v.tenant_id=g.tenant_id AND"
                                            + " v.workspace_id=g.workspace_id AND"
                                            + " v.agent_id=g.agent_id AND"
                                            + " v.revision=p.configuration_revision AND"
                                            + " v.created_by=g.created_by WHERE g.tenant_id=? AND"
                                            + " g.workspace_id=? AND g.created_by=? ORDER BY"
                                            + " d.updated_at DESC,g.agent_id",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId()));
        var response = ConfigurationStore.JSON.createObjectNode();
        var items = response.putArray("items");
        for (var row : records) {
            var definition = ConfigurationStore.JSON.readTree(text(row, "definition_json"));
            var item =
                    items.addObject()
                            .put("id", text(row, "agent_id"))
                            .put("name", definition.path("name").asText())
                            .put("goal", definition.at("/presentation/goal").asText(""))
                            .put("applicationVersionId", text(row, "application_version_id"))
                            .put("releaseId", text(row, "release_id"))
                            .put("deploymentId", text(row, "deployment_id"))
                            .put("version", number(row, "version_number"))
                            .put("memberCount", definition.path("members").size());
            var icon = definition.at("/presentation/icon");
            if (!icon.isMissingNode() && !icon.isNull()) item.set("icon", icon);
        }
        response.putNull("nextCursor");
        return response;
    }

    ObjectNode cachedRuns(Accounts.Actor a) throws Exception {
        var scope = a.principal();
        try {
            return reads.get(scope, budgetMillis + 1000,
                    () -> cache.read(scope, () -> loadRuns(a))).deepCopy();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return unavailableRuns("官方运行记录读取已中断，请刷新重试。");
        } catch (RejectedExecutionException busy) {
            return unavailableRuns("官方运行记录读取繁忙，请稍后刷新。");
        } catch (ExecutionException | TimeoutException unavailable) {
            return unavailableRuns("官方运行记录读取尚未完成，请刷新重试。");
        }
    }

    private ObjectNode loadRuns(Accounts.Actor actor) {
        var snapshot = ConfigurationStore.JSON.createObjectNode();
        try {
            recentRuns(actor, snapshot);
            return snapshot;
        } catch (Exception unavailable) {
            return unavailableRuns("官方运行记录未能读取，请刷新重试。");
        }
    }

    static ObjectNode unavailableRuns(String message) {
        var result = ConfigurationStore.JSON.createObjectNode();
        result.putArray("recentRuns");
        result.put("recentRunsError", message);
        result.putObject("recentRunsScope")
                .put("sessionLimit", SESSION_LIMIT)
                .put("complete", false)
                .put("basis", "latest-created-sessions");
        return result;
    }

    void recentRuns(Accounts.Actor a, ObjectNode result) throws Exception {
        var sessions =
                db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT"
                                            + " s.session_id,s.agent_id,s.configuration_revision,v.definition_json"
                                            + " FROM studio_agent_session_view s JOIN studio_agent_app_view"
                                            + " g ON g.tenant_id=s.tenant_id AND"
                                            + " g.workspace_id=s.workspace_id AND"
                                            + " g.agent_id=s.agent_id AND g.created_by=s.user_id"
                                            + " JOIN studio_agent_config_view v ON"
                                            + " v.tenant_id=s.tenant_id AND"
                                            + " v.workspace_id=s.workspace_id AND"
                                            + " v.agent_id=s.agent_id AND"
                                            + " v.revision=s.configuration_revision AND"
                                            + " v.created_by=s.user_id WHERE s.tenant_id=? AND"
                                            + " s.workspace_id=? AND s.user_id=? AND"
                                            + " s.official_session_id IS NOT NULL"
                                            + " AND " + DebugSessionHistory.VISIBLE + " ORDER BY"
                                            + " s.created_at DESC,s.session_id LIMIT 12",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId()));
        var pending = new ArrayList<Future<ArrayNode>>();
        var actual = new ArrayList<JsonNode>();
        int completed = 0;
        boolean error = false;
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        try {
            for (var session : sessions)
                try {
                    pending.add(
                            readers.submit(
                                    () -> {
                                        var raw = events.read(a, text(session, "session_id"));
                                        if (raw == null || !raw.isArray())
                                            throw fail(502, "OFFICIAL_EVENTS_INVALID");
                                        var configuration =
                                                ConfigurationStore.JSON
                                                        .createObjectNode()
                                                        .put("id", text(session, "agent_id"));
                                        configuration.set(
                                                "definition",
                                                ConfigurationStore.JSON.readTree(
                                                        text(session, "definition_json")));
                                        var link =
                                                ConfigurationStore.JSON
                                                        .createObjectNode()
                                                        .put("id", text(session, "session_id"));
                                        var runs =
                                                LegacyExecutionProjection.runs(
                                                        link, configuration, raw);
                                        for (var run : runs)
                                            ((ObjectNode) run)
                                                    .put("applicationId", text(session, "agent_id"))
                                                    .put(
                                                            "applicationName",
                                                            configuration
                                                                    .at("/definition/name")
                                                                    .asText());
                                        return runs;
                                    }));
                } catch (RejectedExecutionException busy) {
                    error = true;
                }
            // A single request budget, not one timeout per session. Already-complete results
            // survive slow peers.
            for (var future : pending) {
                try {
                    long remaining = end - System.nanoTime();
                    ArrayNode rows =
                            future.isDone()
                                    ? future.get()
                                    : future.get(Math.max(1, remaining), TimeUnit.NANOSECONDS);
                    rows.forEach(actual::add);
                    completed++;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    error = true;
                    break;
                } catch (ExecutionException
                        | TimeoutException
                        | CancellationException unavailable) {
                    error = true;
                }
            }
        } finally {
            for (var future : pending) if (!future.isDone()) future.cancel(true);
            readers.purge();
        }
        actual.sort(
                Comparator.comparing((JsonNode run) -> run.path("createdAt").asText())
                        .reversed()
                        .thenComparing(run -> run.path("id").asText()));
        var list = result.putArray("recentRuns");
        actual.stream().limit(12).forEach(list::add);
        result.putObject("recentRunsScope")
                .put("sessionLimit", SESSION_LIMIT)
                .put("selectedSessions", sessions.size())
                .put("readSessions", completed)
                .put("complete", !error)
                .put("basis", "latest-created-sessions");
        if (error) result.put("recentRunsError", "部分官方运行记录未能读取，请刷新重试；当前记录与数量不代表完整结果。");
    }

    @Override
    public void close() {
        StudioExecutors.stop(readers);
        cache.close();
    }
}
