package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.execution.DebugSessionHistory;
import io.agentstudio.platform.execution.LegacyExecutionProjection;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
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
    private final DebugSessionHistory history;

    public AgentApplicationsApi(
            ConfigurationStore store, Resources resources, ExecutionLinks execution) {
        this(store, resources, execution, Runnable::run);
    }

    public AgentApplicationsApi(ConfigurationStore store, Resources resources,
            ExecutionLinks execution, java.util.concurrent.Executor readers) {
        this.store = store;
        this.history = execution == null ? null : new DebugSessionHistory(resources.db, execution, readers);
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
                long revision = RequestFields.revision(x.getRequestHeaders().getFirst("If-Match"));
                return HttpApi.ok(save(actor, id, revision, HttpApi.body(x)));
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
                store.get(actor.principal(), id, null);
                if (p.length == 4 && method.equals("GET"))
                    return HttpApi.ok(history.page(actor, id, query));
                if (p.length == 5 && method.equals("DELETE"))
                    return HttpApi.ok(history.delete(actor, id, query.get("deploymentId"), RequestFields.uuid(p[4])));
            }
            if (p.length == 4 && p[3].equals("runs") && method.equals("GET")) {
                runtime();
                store.get(actor.principal(), id, null);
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
            runtime();
            var body = HttpApi.body(x, 4 << 20);
            fields(body, "applicationVersionId", "sessionId", "input", "attachments", "fileAccess", "scriptMode");
            var files = execution.files(body);
            String key = x.getRequestHeaders().getFirst("Idempotency-Key");
            if (key == null || !key.matches("[A-Za-z0-9_-]{1,64}"))
                throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
            var saved = version(actor, required(body, "applicationVersionId", 64));
            execution.checkAttachments(saved, files);
            var python = execution.pythonTurn(actor.principal(), saved, body.get("scriptMode"));
            String agentId = saved.path("id").asText(), sessionId;
            if (body.hasNonNull("sessionId")) {
                sessionId = RequestFields.uuid(body.path("sessionId").asText());
                var session = execution.session(actor.principal(), sessionId);
                if (!session.path("agentId").asText().equals(agentId))
                    throw fail(409, "SESSION_AGENT_MISMATCH");
                if (!execution.debugSession(actor.principal(), sessionId)) throw fail(404, "SESSION_NOT_FOUND");
                if (session.path("configurationRevision").asLong()
                        != saved.path("revision").asLong())
                    throw fail(409, "SESSION_CONFIGURATION_CHANGED");
            } else
                sessionId =
                        execution
                                .createDebugSession(
                                        actor.principal(),
                                        agentId,
                                        saved.path("revision").asLong(),
                                        key, python)
                                .path("id")
                                .asText();
            var receipt =
                    execution.send(
                            actor.principal(), sessionId, key, required(body, "input", 32768), files, python);
            var response =
                    ConfigurationStore.JSON
                            .createObjectNode()
                            .put("accepted", true)
                            .put("sessionId", sessionId);
            response.set("receipt", receipt);
            response.putNull("run");
            // A session watermark may also precede a different client's Run. Only the
            // acknowledged inbound event identifies this request. Admission can happen later.
            if (receipt.hasNonNull("inputEventSeq")) {
                var matched =
                        acknowledgedRun(
                                projection.sessionRuns(actor, sessionId),
                                receipt,
                                key,
                                sessionId,
                                versionId(saved));
                if (matched != null) response.set("run", matched);
            }
            return new HttpApi.Result(202, response);
        }
        if (p.length >= 3 && p[1].equals("agent-runs")) {
            runtime();
            String runId = RequestFields.uuid(p[2]);
            var located =
                    projection.locate(actor, query.get("sessionId"), runId, query.get("attemptId"));
            String sessionId = located.path("sessionId").asText();
            if (p.length == 3 && method.equals("GET")) return HttpApi.ok(Map.of("run", located));
            if (p.length == 4 && p[3].equals("events") && method.equals("GET"))
                return HttpApi.ok(
                        projection.workbenchEvents(
                                actor, sessionId, runId, query.getOrDefault("after", "0")));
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
            var located = projection.locate(actor, query.get("sessionId"), null, attemptId);
            if (p.length == 3) return HttpApi.ok(Map.of("run", located));
            if (p.length == 4 && p[3].equals("events"))
                return HttpApi.ok(
                        projection.events(
                                actor,
                                located.path("sessionId").asText(),
                                located.path("id").asText(),
                                query.getOrDefault("after", "0")));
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
        var legacy = definitions.initial(body);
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
        var existing = replay(actor, key, body);
        if (existing != null) return detail(actor, existing);
        var current = store.get(actor.principal(), id, null);
        if (current.path("revision").asLong() != revision) throw fail(409, "REVISION_CONFLICT");
        String name =
                body.has("applicationName")
                        ? required(body, "applicationName", 80)
                        : current.path("definition").path("name").asText();
        JsonNode draft = body.path("definition").deepCopy();
        // Older clients may omit either field. Only an explicit selection changes the pin.
        if (draft instanceof ObjectNode editable) {
            for (String field : List.of("execution", "runtime"))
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
        return detail(actor, store.save(actor.principal(), id, revision, key, canonical));
    }

    public Object list(Accounts.Actor actor, Map<String, String> query) throws Exception {
        return list(WorkspaceScope.member(actor), query, false);
    }

    public Object list(
            WorkspaceScope directory, Map<String, String> query, boolean includePublication)
            throws Exception {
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
        String joins = "";
        if (includePublication) {
            select +=
                    ", (SELECT MAX(pub.version_number) FROM studio_agent_release_view pub WHERE"
                        + " pub.tenant_id=a.tenant_id AND pub.space_id=a.workspace_id AND"
                        + " pub.user_id=a.created_by AND pub.agent_id=a.agent_id) AS"
                        + " latest_version,d.id AS deployment_id,d.revision AS"
                        + " pointer_revision,d.release_id,d.previous_release_id,p.version_number AS"
                        + " published_version,p.configuration_revision";
            joins =
                    " LEFT JOIN studio_agent_deployment_view d ON d.tenant_id=a.tenant_id AND"
                        + " d.space_id=a.workspace_id AND d.user_id=a.created_by AND"
                        + " d.agent_id=a.agent_id LEFT JOIN studio_agent_release_view p ON"
                        + " p.id=d.release_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id"
                        + " AND p.user_id=d.user_id AND p.agent_id=d.agent_id";
        }
        String sql =
                select
                        + " FROM ("
                        + authority
                        + ") sc LEFT JOIN (studio_agent_app_view a JOIN studio_agent_config_view r ON"
                        + " a.agent_id=r.agent_id AND a.tenant_id=r.tenant_id AND"
                        + " a.workspace_id=r.workspace_id AND a.current_revision=r.revision)"
                        + where
                        + joins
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
        // Match the exact presentation.versionId, even on snapshots predating field_path.
        String matchesVersion =
                "EXISTS (SELECT 1 FROM studio_value_node p JOIN studio_value_node v"
                        + " ON v.root_id=p.root_id AND v.parent_id=p.id"
                        + " WHERE p.root_id=r.definition_json AND p.parent_id=p.root_id"
                        + " AND p.field_name='presentation' AND p.value_type='object'"
                        + " AND v.field_name='versionId' AND v.value_type='string'"
                        + " AND v.value_text=?)";
        var candidates =
                resources.db.read(
                        c ->
                                rows(
                                        c,
                                        "SELECT"
                                            + " r.tenant_id,r.workspace_id,r.agent_id,r.revision,r.definition_json,r.content_sha256,r.created_at,r.created_by"
                                            + " FROM studio_agent_config_view r JOIN"
                                            + " studio_agent_app_view a ON a.agent_id=r.agent_id AND"
                                            + " a.tenant_id=r.tenant_id AND"
                                            + " a.workspace_id=r.workspace_id WHERE a.tenant_id=?"
                                            + " AND a.workspace_id=? AND a.created_by=? AND "
                                                + matchesVersion,
                                        a.tenantId(),
                                        a.spaceId(),
                                        a.userId(),
                                        version));
        for (var row : candidates) {
            var saved = saved(row);
            if (versionId(saved).equals(version)) return saved;
        }
        throw fail(404, "AGENT_VERSION_NOT_FOUND");
    }

    static String versionId(JsonNode saved) {
        String value = saved.at("/definition/presentation/versionId").asText();
        if (value.isBlank()) throw fail(409, "CONFIGURATION_REQUIRES_WORKBENCH_SAVE");
        return value;
    }
}
