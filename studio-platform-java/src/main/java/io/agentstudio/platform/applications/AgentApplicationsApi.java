package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.WorkbenchDispatch;
import io.agentstudio.platform.execution.DebugSessionHistory;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.commons.logging.JdbcTiming;
import io.agentstudio.platform.commons.logging.JdbcTiming.SavePhase;
import io.agentstudio.platform.commons.logging.JdbcTiming.TurnPhase;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/** Existing Agent workbench HTTP contract backed by Java configurations and official execution. */
public final class AgentApplicationsApi {
    final ConfigurationStore store;
    final Resources resources;
    final LegacyDefinitions definitions;
    final ExecutionLinks execution;
    final LegacyExecutionProjection projection;
    public final BuilderPreloader builders;
    private final DebugSessionHistory history;

    public AgentApplicationsApi(
            ConfigurationStore store, Resources resources, ExecutionLinks execution) {
        this(store, resources, execution, null);
    }

    public AgentApplicationsApi(ConfigurationStore store, Resources resources,
            ExecutionLinks execution, java.util.concurrent.Executor readers) {
        this.store = store;
        this.history = execution == null ? null : new DebugSessionHistory(resources, execution,
                readers == null ? Runnable::run : readers);
        this.builders = new BuilderPreloader(resources, execution, readers);
        this.resources = resources;
        this.definitions = new LegacyDefinitions(resources);
        this.execution = execution;
        this.projection =
                execution == null
                        ? null
                        : new LegacyExecutionProjection(resources.db, store, execution);
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath().substring(4), method = x.getRequestMethod();
        String[] p = path.split("/");
        var query = HttpApi.query(x.getRequestURI().getRawQuery());
        if (path.equals("/agent-debug/sessions") && method.equals("GET")) {
            runtime();
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return HttpApi.ok(history.page(actor, null, query));
        }
        if (path.equals("/agent-python") && method.equals("GET")) {
            var saved = store.get(actor.principal(), RequestFields.uuid(query.getOrDefault("applicationId", "")), null);
            String session = query.get("sessionId");
            return HttpApi.ok(Map.of("enabled", execution != null
                    && (session == null || execution.pythonSession(actor.principal(), RequestFields.uuid(session),
                            saved.get("id").asText(), saved.get("revision").asLong()))
                    && execution.pythonEnabled(actor.principal(), saved)));
        }
        if (p.length == 4 && "agent-python".equals(p[1]) && "approvals".equals(p[2]) && method.equals("GET")) {
            runtime();
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return HttpApi.ok(execution.previewPython(actor.principal(),
                    RequestFields.uuid(query.getOrDefault("sessionId","")),
                    RequestFields.uuid(query.getOrDefault("runId","")), RequestFields.uuid(p[3])));
        }
        if (path.equals("/agent-applications")) {
            if (method.equals("GET")) return HttpApi.ok(list(actor, query));
            if (method.equals("POST"))
                return new HttpApi.Result(
                        201,
                        create(
                                actor,
                                HttpApi.body(x),
                                x.getRequestHeaders().getFirst("Idempotency-Key")));
        }
        if (p.length >= 3 && p[1].equals("agent-applications")) {
            String id = RequestFields.uuid(p[2]);
            if (p.length == 3 && method.equals("GET"))
                return HttpApi.ok(detail(actor, store.get(actor.principal(), id, null)));
            if (p.length == 3 && method.equals("DELETE")) {
                store.delete(actor.principal(), id);
                return HttpApi.ok(Map.of("deleted", true, "id", id));
            }
            if (p.length == 4 && p[3].equals("draft") && method.equals("PATCH")) {
                JdbcTiming.beginAgentSave();
                try {
                    long revision = RequestFields.revision(x.getRequestHeaders().getFirst("If-Match"));
                    return HttpApi.ok(save(actor, id, revision, HttpApi.body(x)));
                } finally {
                    JdbcTiming.finishAgentSave();
                }
            }
            if (p.length == 4 && p[3].equals("compile") && method.equals("POST")) {
                var body = HttpApi.body(x);
                fields(body, "expectedRevision");
                long revision = RequestFields.revision(body.path("expectedRevision").asText());
                var saved = store.get(actor.principal(), id, null);
                if (saved.path("revision").asLong() != revision)
                    throw fail(409, "REVISION_CONFLICT");
                if (execution == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
                execution.validate(actor.principal(), saved);
                return HttpApi.ok(
                        Map.of(
                                "versionId",
                                versionId(saved),
                                "version",
                                revision,
                                "sourceDraftRevision",
                                revision));
            }
            if (p.length >= 4 && p[3].equals("sessions")) {
                runtime();
                x.getResponseHeaders().set("Cache-Control", "private, no-store");
                store.requireApplication(actor.principal(), id);
                if (p.length == 4 && method.equals("GET"))
                    return HttpApi.ok(history.page(actor, id, query));
                if (p.length == 5 && method.equals("GET"))
                    return HttpApi.ok(history.summary(actor, id, query.get("deploymentId"), RequestFields.uuid(p[4])));
                if (p.length == 5 && method.equals("DELETE"))
                    return HttpApi.ok(history.delete(actor, id, query.get("deploymentId"), RequestFields.uuid(p[4])));
            }
            if (p.length == 4 && p[3].equals("runs") && method.equals("GET")) {
                runtime();
                store.requireApplication(actor.principal(), id);
                if (query.containsKey("sessionId") || query.containsKey("deploymentId"))
                    history.requireSession(actor, id, query.get("deploymentId"), query.getOrDefault("sessionId", ""));
                return HttpApi.ok(
                        Map.of("items", projection.list(actor, id, query.get("sessionId"))));
            }
            if (p.length == 4
                    && Set.of("versions", "releases").contains(p[3])
                    && method.equals("GET")) {
                store.get(actor.principal(), id, null);
                throw fail(501, "AGENT_PUBLICATION_NOT_MIGRATED");
            }
        }
        if (path.equals("/agent-runs") && method.equals("POST")) {
            JdbcTiming.mark(TurnPhase.AUTH);
            runtime();
            var body = HttpApi.body(x, 4 << 20);
            fields(body, "applicationVersionId", "sessionId", "input", "attachments", "fileAccess", "scriptMode");
            var files = execution.files(body);
            String key = x.getRequestHeaders().getFirst("Idempotency-Key");
            if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
                throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            var revision = store.forDebug(actor.principal(), RequestFields.uuid(required(body, "applicationVersionId", 64)));
            var saved = revision.saved();
            execution.checkAttachments(saved, files);
            var python = execution.pythonTurn(actor.principal(), saved, body.get("scriptMode"));
            JdbcTiming.mark(TurnPhase.VALIDATE);
            String preference = x.getRequestHeaders().getFirst("Prefer");
            if (execution.deferred(preference)) {
                var ticket = execution.startWorkbench(revision, body.path("sessionId").asText(null), null,
                        key, key, key, required(body, "input", 32768), files, python);
                x.getResponseHeaders().set("Preference-Applied", WorkbenchDispatch.PREFERENCE);
                JdbcTiming.reportTurnTiming(x);
                return new HttpApi.Result(202, ticket);
            }
            boolean async = "respond-async".equalsIgnoreCase(preference)
                    || WorkbenchDispatch.PREFERENCE.equalsIgnoreCase(preference);
            var submission = execution.submitWorkbench(revision, body.path("sessionId").asText(null), null,
                    key, key, required(body, "input", 32768), files, python, async);
            String sessionId = submission.sessionId();
            var receipt = submission.receipt();
            JdbcTiming.mark(TurnPhase.ACK);
            var response =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("accepted", true)
                            .put("applicationVersionId", versionId(saved))
                            .put("sessionId", sessionId);
            response.set("receipt", receipt);
            response.putNull("run");
            // A session watermark may also precede a different client's Run. Only the
            // acknowledged inbound event identifies this request. Admission can happen later.
            if (async) {
                x.getResponseHeaders().set("Preference-Applied", "respond-async");
            } else if (receipt.hasNonNull("inputEventSeq")) {
                var matched =
                        acknowledgedRun(
                                projection.sessionRuns(actor, sessionId),
                                receipt,
                                key,
                                sessionId,
                                versionId(saved));
                if (matched != null) response.set("run", matched);
                JdbcTiming.mark(TurnPhase.MATCH);
            }
            JdbcTiming.reportTurnTiming(x);
            return new HttpApi.Result(202, response);
        }
        if (p.length >= 3 && p[1].equals("agent-runs")) {
            runtime();
            String runId = RequestFields.uuid(p[2]);
            if (p.length == 4 && p[3].equals("stream") && method.equals("GET")) {
                if (!execution.pushesTurns()) throw fail(503, "STREAM_UNAVAILABLE");
                var last = x.getRequestHeaders().getFirst("Last-Event-ID");
                return HttpApi.ok(projection.workbenchStream(actor, query.get("sessionId"), runId,
                        query.get("inputEventSeq"), last == null ? query.getOrDefault("after", "0") : last));
            }
            if (p.length == 4 && p[3].equals("events") && method.equals("GET")) {
                x.getResponseHeaders().set("Cache-Control", "private, no-store");
                if (query.containsKey("debugDetails") && !"1".equals(query.get("debugDetails")))
                    throw fail(400, "INVALID_DEBUG_DETAILS");
                if ("1".equals(query.get("debugDetails")))
                    return HttpApi.ok(projection.debugEvents(actor, query.get("sessionId"), runId,
                            query.get("attemptId"), query.getOrDefault("after", "0")));
                return HttpApi.ok(projection.workbenchEvents(actor, query.get("sessionId"),
                        runId, query.get("attemptId"), query.getOrDefault("after", "0"),
                        "return=minimal".equalsIgnoreCase(x.getRequestHeaders().getFirst("Prefer")),
                        "1".equals(x.getRequestHeaders().getFirst("X-Studio-Delta-Page"))));
            }
            var located =
                    projection.locate(actor, query.get("sessionId"), runId, query.get("attemptId"));
            String sessionId = located.path("sessionId").asText();
            if (p.length == 3 && method.equals("GET")) return HttpApi.ok(Map.of("run", located));
            if (p.length == 5 && p[3].equals("tool-confirmations") && method.equals("POST")) {
                if (!sessionId.equals(query.get("sessionId"))) throw fail(400, "SESSION_ID_REQUIRED");
                return new HttpApi.Result(202, execution.decide(actor.principal(), sessionId, runId,
                        RequestFields.uuid(p[4]), HttpApi.body(x)));
            }
            if (p.length == 4 && p[3].equals("cancel") && method.equals("POST")) {
                projection.run(actor, sessionId, runId);
                return HttpApi.ok(execution.cancel(actor.principal(), sessionId, runId));
            }
        }
        if (p.length == 3 && p[1].equals("agent-traces") && method.equals("GET")) {
            runtime();
            return HttpApi.ok(Map.of("run", projection.locateTrace(actor, query.get("sessionId"), p[2])));
        }
        if (p.length == 4 && p[1].equals("agent-sessions") && p[3].equals("submission") && method.equals("GET")) {
            runtime();
            x.getResponseHeaders().set("Cache-Control", "private, no-store");
            return HttpApi.ok(execution.submissionStatus(actor.principal(), p[2],
                    query.get("requestKey"), query.get("deploymentId"), "true".equals(query.get("checkStart"))));
        }
        if (p.length == 4 && p[1].equals("agent-sessions") && p[3].equals("runs") && method.equals("GET")) {
            runtime();
            return HttpApi.ok(Map.of("items", projection.sessionRuns(actor, RequestFields.uuid(p[2]))));
        }
        if (p.length == 3 && p[1].equals("agent-sessions") && method.equals("DELETE")) {
            runtime();
            return HttpApi.ok(execution.closeSandbox(actor.principal(), RequestFields.uuid(p[2])));
        }
        if (p.length >= 3 && p[1].equals("agent-attempts") && method.equals("GET")) {
            runtime();
            String attemptId = RequestFields.uuid(p[2]);
            if (p.length == 4 && p[3].equals("events"))
                return HttpApi.ok(projection.attemptEvents(actor, query.get("sessionId"),
                        attemptId, query.getOrDefault("after", "0")));
            var located = projection.locate(actor, query.get("sessionId"), null, attemptId);
            if (p.length == 3) return HttpApi.ok(Map.of("run", located));
        }
        return null;
    }

    static JsonNode acknowledgedRun(
            JsonNode runs, JsonNode receipt, String key, String sessionId, String versionId) {
        String seq = receipt.path("inputEventSeq").asText("");
        if (!key.equals(receipt.at("/studio/requestKey").asText())
                || !seq.matches("[1-9][0-9]{0,18}")) return null;
        JsonNode match = null;
        for (var run : runs) {
            if (!sessionId.equals(run.path("sessionId").asText())
                    || !versionId.equals(run.path("applicationVersionId").asText())
                    || !seq.equals(run.path("inputEventSeq").asText())) continue;
            if (match != null
                    || (receipt.hasNonNull("inputEventId") || run.hasNonNull("inputEventId"))
                            && !receipt.path("inputEventId").equals(run.path("inputEventId")))
                return null;
            match = run;
        }
        return match;
    }

    void runtime() {
        if (projection == null) throw fail(503, "AGENT_RUNTIME_UNAVAILABLE");
    }

    JsonNode create(Accounts.Actor actor, JsonNode body, String key) throws Exception {
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        var existing = replay(actor, key, body);
        if (existing != null) return detail(actor, existing);
        ObjectNode legacy;
        if (body.has("definition")) {
            fields(body, "name", "goal", "definition");
            if (!(body.get("definition") instanceof ObjectNode definition)
                    || body.has("goal") && !body.get("goal").isTextual())
                throw fail(400, "INVALID_APPLICATION_DEFINITION");
            legacy = definition.deepCopy();
        } else {
            legacy = definitions.initial(body);
        }
        LegacyDefinitions.initializeSandbox(legacy);
        // A null condition is an explicit removal operation on an existing draft only.
        if (legacy.path("completionPolicy").isNull()) throw fail(400, "INVALID_COMPLETION_POLICY");
        String name = required(body, "name", 80);
        String goal = body.path("goal").asText("");
        var canonical =
                definitions.canonical(
                        actor, name, goal, legacy, RequestFields.versionId(actor, key, body));
        return detail(actor, store.save(actor.principal(), null, null, key, canonical));
    }

    JsonNode save(Accounts.Actor actor, String id, long revision, JsonNode body) throws Exception {
        fields(body, "definition", "applicationName");
        String key = ConfigurationStore.hash(id + ":" + revision + ":" + body.toString());
        JdbcTiming.savePhase(SavePhase.API_REPLAY);
        var existing = replay(actor, key, body);
        if (existing != null) {
            JdbcTiming.savePhase(SavePhase.RESPONSE);
            return detail(actor, existing);
        }
        JdbcTiming.savePhase(SavePhase.CURRENT);
        var current = store.get(actor.principal(), id, null);
        if (current.path("revision").asLong() != revision) throw fail(409, "REVISION_CONFLICT");
        JdbcTiming.savePhase(SavePhase.CANONICAL);
        String name =
                body.has("applicationName")
                        ? required(body, "applicationName", 80)
                        : current.path("definition").path("name").asText();
        JsonNode draft = body.path("definition").deepCopy();
        // Older clients may omit frozen settings. Only an explicit selection changes them.
        if (draft instanceof ObjectNode editable) {
            for (String field : List.of("execution", "runtime", "completionPolicy", "sandbox"))
                if (!editable.has(field) && current.path("definition").has(field))
                    editable.set(field, current.path("definition").get(field));
        }
        var canonical =
                definitions.canonical(
                        actor,
                        name,
                        current.at("/definition/presentation/goal").asText(""),
                        draft,
                        RequestFields.versionId(actor, key, body));
        var saved = store.save(actor.principal(), id, revision, key, canonical);
        JdbcTiming.savePhase(SavePhase.RESPONSE);
        return detail(actor, saved);
    }

    public Object list(Accounts.Actor actor, Map<String, String> query) throws Exception {
        return list(WorkspaceScope.member(actor), query, false);
    }

    public Object list(
            WorkspaceScope directory, Map<String, String> query, boolean includePublication)
            throws Exception {
        if (query.containsKey("page") || query.containsKey("pageSize"))
            return AgentApplicationDirectory.list(resources.db, directory, query);
        int limit;
        try {
            limit = Integer.parseInt(query.getOrDefault("limit", "30"));
        } catch (NumberFormatException e) {
            throw fail(400, "INVALID_LIMIT");
        }
        if (limit < 1 || limit > 100) throw fail(400, "INVALID_LIMIT");
        String search = query.getOrDefault("search", "").toLowerCase(Locale.ROOT);
        if (search.length() > 120) throw fail(400, "INVALID_SEARCH");
        String source = query.getOrDefault("source", "");
        if (!Set.of("", "native", "imported", "external").contains(source))
            throw fail(400, "INVALID_SOURCE");
        var args = new ArrayList<Object>();
        long now = System.currentTimeMillis();
        String authority = directory.authority(args, now);
        StringBuilder where =
                new StringBuilder(
                        " ON a.tenant_id=sc.tenant_id AND a.workspace_id=sc.space_id AND"
                                + " a.created_by=sc.user_id");
        if (!source.isEmpty() && !source.equals("native")) where.append(" AND 1=0");
        if (!search.isEmpty()) {
            where.append(" AND LOWER(JSON_VALUE(r.definition_json,'$.name')) LIKE ? ESCAPE '!'");
            args.add("%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        String cursor = query.getOrDefault("cursor", "");
        String cursorScope = null;
        if (!cursor.isEmpty()) {
            JsonNode value;
            try {
                if (cursor.length() > 2000) throw new IllegalArgumentException();
                value = ConfigurationStore.JSON.readTree(Base64.getUrlDecoder().decode(cursor));
            } catch (Exception e) {
                throw fail(400, "INVALID_PAGE_CURSOR");
            }
            if (!value.path("scope").isTextual() || !value.path("time").isTextual())
                throw fail(400, "INVALID_PAGE_CURSOR");
            cursorScope = value.path("scope").asText();
            String id = RequestFields.uuid(value.path("id").asText());
            where.append(" AND (r.created_at<? OR (r.created_at=? AND r.agent_id<?))");
            args.add(value.path("time").asText());
            args.add(value.path("time").asText());
            args.add(id);
        }
        String select =
                "SELECT sc.last_seen,sc.tenant_id AS principal_tenant,sc.space_id AS"
                    + " principal_space,sc.user_id AS"
                    + " principal_user,r.tenant_id,r.workspace_id,r.agent_id,r.revision,r.definition_json,r.content_sha256,r.created_at,r.created_by";
        if (includePublication) select += AgentApplicationDirectory.PUBLICATION_COLUMNS;
        String sql =
                select
                        + " FROM ("
                        + authority
                        + ") sc LEFT JOIN (" + AgentApplicationDirectory.CURRENT_DRAFT + ")"
                        + where
                        + (includePublication ? AgentApplicationDirectory.PUBLICATION_JOINS : "")
                        + " ORDER BY r.created_at DESC,r.agent_id DESC LIMIT ?";
        args.add(limit + 1);
        var records =
                resources.db.read(
                        c -> {
                            var rows = rows(c, sql, args.toArray());
                            if (directory.sessionHash() != null) directory.verify(c, rows, now);
                            return rows;
                        });
        String scope;
        if (records.isEmpty()) {
            var actor = directory.actor();
            scope =
                    ConfigurationStore.hash(
                            actor.tenantId()
                                    + "/"
                                    + actor.spaceId()
                                    + "/"
                                    + actor.userId()
                                    + "/"
                                    + search
                                    + "/"
                                    + source);
        } else {
            var owner = records.get(0);
            scope =
                    ConfigurationStore.hash(
                            text(owner, "principal_tenant")
                                    + "/"
                                    + text(owner, "principal_space")
                                    + "/"
                                    + text(owner, "principal_user")
                                    + "/"
                                    + search
                                    + "/"
                                    + source);
        }
        if (cursorScope != null && !scope.equals(cursorScope))
            throw fail(400, "INVALID_PAGE_CURSOR");
        var items = ConfigurationStore.JSON.createArrayNode();
        for (int i = 0; i < Math.min(limit, records.size()); i++) {
            var row = records.get(i);
            if (row.get("agent_id") == null) continue;
            var item = summary(saved(row));
            if (includePublication) AgentPublications.applySummary(item, row);
            items.add(item);
        }
        var result = ConfigurationStore.JSON.createObjectNode();
        result.set("items", items);
        result.putNull("nextCursor");
        if (records.size() > limit) {
            var last = records.get(limit - 1);
            result.put(
                    "nextCursor",
                    Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(
                                    json(Map.of(
                                                    "scope",
                                                    scope,
                                                    "time",
                                                    text(last, "created_at"),
                                                    "id",
                                                    text(last, "agent_id")))
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        }
        return result;
    }

    JsonNode detail(Accounts.Actor actor, JsonNode saved) throws Exception {
        var result = ConfigurationStore.JSON.createObjectNode();
        result.set("application", summary(saved));
        var draft =
                result.putObject("draft")
                        .put("applicationId", saved.path("id").asText())
                        .put("revision", saved.path("revision").asLong())
                        .put("schemaVersion", "agent-contract/0.1.0")
                        .put("definitionHash", saved.path("contentSha256").asText())
                        .put("updatedAt", saved.path("createdAt").asText());
        var version = saved.at("/definition/presentation/versionId");
        if (version.isTextual()) draft.set("versionId", version);
        draft.set("definition", definitions.workbench(actor, saved.path("definition")));
        return result;
    }

    JsonNode replay(Accounts.Actor a, String key, JsonNode input) throws Exception {
        var row =
                resources.db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT response_json FROM studio_agent_request_view WHERE"
                                            + " tenant_id=? AND workspace_id=? AND user_id=? AND"
                                            + " request_key=?",
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        key));
        if (row == null) return null;
        var saved = ConfigurationStore.JSON.readTree(text(row, "response_json"));
        if (!saved.at("/definition/presentation/versionId")
                .asText()
                .equals(RequestFields.versionId(a, key, input)))
            throw fail(409, "IDEMPOTENCY_CONFLICT");
        return saved;
    }

    static ObjectNode summary(JsonNode saved) {
        var d = saved.path("definition");
        var p = d.path("presentation");
        var summary =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", saved.path("id").asText())
                        .put("name", d.path("name").asText())
                        .put("goal", p.path("goal").asText(""))
                        .put("source", "native")
                        .put(
                                "kind",
                                p.path("kind")
                                        .asText(d.path("members").size() == 1 ? "single" : "multi"))
                        .put(
                                "templateKey",
                                p.path("templateKey")
                                        .asText(
                                                d.path("members").size() == 1
                                                        ? "single"
                                                        : "supervisor"))
                        .put("memberCount", d.path("members").size())
                        .put("currentDraftRevision", saved.path("revision").asLong())
                        .putNull("latestVersion")
                        .putNull("publishedVersion")
                        .put("createdAt", saved.path("createdAt").asText())
                        .put("updatedAt", saved.path("createdAt").asText())
                        .put("status", "pending_publish");
        if (p.has("icon")) summary.set("icon", p.get("icon"));
        return summary;
    }

    static JsonNode saved(Map<String, Object> row) throws Exception {
        var result =
                ConfigurationStore.JSON
                        .createObjectNode()
                        .put("id", text(row, "agent_id"))
                        .put("revision", number(row, "revision"))
                        .put("createdAt", text(row, "created_at"))
                        .put("contentSha256", text(row, "content_sha256"));
        result.set("definition", ConfigurationStore.JSON.readTree(text(row, "definition_json")));
        return result;
    }

    JsonNode version(Accounts.Actor a, String version) throws Exception {
        RequestFields.uuid(version);
        return store.byVersion(a.principal(), version).saved();
    }

    static String versionId(JsonNode saved) {
        String value = saved.at("/definition/presentation/versionId").asText();
        if (value.isBlank()) throw fail(409, "CONFIGURATION_REQUIRES_WORKBENCH_SAVE");
        return value;
    }
}
