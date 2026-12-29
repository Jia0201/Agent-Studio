package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.persistence.ToolReferences;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Private editable definitions and immutable, source-free agent bindings. */
public final class ToolWorkspace {
    private static final String KIND = "tool-workspace";
    private static final String RESOURCE = "agent-resource";
    private final Resources resources;
    private final ResourceMutations mutations;
    private final String connectionsFile;

    public ToolWorkspace(Resources resources) {
        this(resources, System.getenv("STUDIO_TOOL_CONNECTIONS_FILE"));
    }

    ToolWorkspace(Resources resources, String connectionsFile) {
        this.resources = resources;
        this.connectionsFile = connectionsFile;
        mutations = new ResourceMutations(resources);
    }

    private static int positive(String raw, int limit) {
        try {
            int value = Integer.parseInt(raw);
            if (value >= 1 && value <= limit) return value;
        } catch (NumberFormatException ignored) {
            // Invalid input and out-of-range values use one public code.
        }
        throw fail(400, "INVALID_TOOL_FILTER");
    }

    JsonNode list(Accounts.Actor actor, Map<String, String> query) throws Exception {
        String search = query.getOrDefault("search", "").strip().toLowerCase(Locale.ROOT);
        String kind = query.getOrDefault("kind", "");
        String state = query.getOrDefault("status", "");
        if (!Set.of("page", "pageSize", "kind", "status", "search").containsAll(query.keySet())
                || !Set.of("", "draft", "published", "modified").contains(state)
                || !kind.isEmpty() && !ToolValidation.KINDS.contains(kind) || search.length() > 200)
            throw fail(400, "INVALID_TOOL_FILTER");
        int page = positive(query.getOrDefault("page", "1"), 1_000_000);
        int size = positive(query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT), DirectoryPageSize.MAX);
        var params = new ArrayList<Object>(List.of(actor.tenantId(), actor.spaceId(), actor.userId()));
        String sql = """
                SELECT r.id, r.kind, r.revision, r.created_at, r.owner_id, v.id AS version_id, v.body_json,
                       v.created_at AS version_time, COUNT(*) OVER() AS total
                  FROM studio_res_item_view r
                  JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision
                 WHERE r.kind='tool-workspace' AND r.deleted=FALSE AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                """;
        if (!kind.isEmpty()) {
            sql += " AND EXISTS (SELECT 1 FROM studio_value_node n WHERE n.parent_id=v.body_json"
                    + " AND n.field_name='kind' AND n.value_text=?)";
            params.add(kind);
        }
        if (!state.isEmpty()) {
            sql += " AND EXISTS (SELECT 1 FROM studio_value_node n WHERE n.parent_id=v.body_json"
                    + " AND n.field_name='status' AND n.value_text=?)";
            params.add(state);
        }
        if (!search.isEmpty()) {
            sql += " AND EXISTS (SELECT 1 FROM studio_value_node n WHERE n.parent_id=v.body_json"
                    + " AND n.field_name IN ('functionName','name','description') AND LOWER(n.value_text) LIKE ? ESCAPE '!')";
            params.add("%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        String ordered = sql + " ORDER BY v.created_at DESC,r.id DESC";
        return resources.db.read(c -> {
            WorkspaceScope.access(c, actor);
            var rows = PlatformOrm.page(c, ordered, params, (long) (page - 1) * size, size);
            var counted = rows.isEmpty() && page > 1 ? PlatformOrm.page(c, ordered, params, 0, 1) : rows;
            var result = JSON.createObjectNode().put("page", page).put("pageSize", size)
                    .put("total", counted.isEmpty() ? 0L : number(counted.get(0), "total"));
            var items = result.putArray("items");
            for (var row : rows) items.add(view(Resources.listItem(KIND, row), false));
            return result;
        });
    }

    private static ObjectNode view(JsonNode workspace, boolean full) {
        var result = JSON.createObjectNode();
        for (String key : List.of("id", "name", "functionName", "kind", "description", "status",
                "createdAt", "updatedAt", "publishedVersionId", "publishedRevision")) result.set(key, workspace.get(key));
        result.put("revision", workspace.get("revision").asText());
        if (full) result.set("configuration", configuration(workspace));
        return result;
    }

    private static ObjectNode configuration(JsonNode workspace) {
        var config = JSON.createObjectNode();
        for (String key : ToolValidation.CONFIG) if (workspace.has(key)) config.set(key, workspace.get(key));
        return config;
    }

    JsonNode detail(Accounts.Actor actor, String id) throws Exception {
        return read(actor, id, null);
    }

    private JsonNode read(Accounts.Actor actor, String id, Long revision) throws Exception {
        return resources.db.read(c -> {
            WorkspaceScope.access(c, actor);
            return view(resources.get(c, actor, KIND, id, revision, false), true);
        });
    }

    private static JsonNode receipt(JsonNode saved) {
        // Idempotency never makes an extra copy of the user's source.
        return JSON.createObjectNode().put("id", saved.get("id").asText())
                .put("revision", saved.get("revision").asLong());
    }

    JsonNode save(Accounts.Actor actor, String id, Long revision, JsonNode input, String key) throws Exception {
        var config = ToolValidation.configuration(input);
        var request = node(Map.of("configuration", config, "expectedRevision", revision == null ? 0L : revision));
        var saved = mutations.once(actor, "tools:save:" + id, key, request, c -> {
            var body = config.deepCopy();
            if (id != null) {
                var old = current(c, actor, id, revision);
                for (String field : List.of("publishedVersionId", "publishedRevision", "publishedResourceId"))
                    if (old.hasNonNull(field)) body.set(field, old.get(field));
            }
            body.put("status", body.hasNonNull("publishedVersionId") ? "modified" : "draft");
            return receipt(resources.save(c, actor, KIND, id, body, revision));
        });
        return read(actor, saved.get("id").asText(), saved.get("revision").asLong());
    }

    private JsonNode current(Connection c, Accounts.Actor actor, String id, long revision) throws Exception {
        var old = resources.get(c, actor, KIND, id, null, true);
        if (old.path("revision").asLong() != revision) throw fail(409, "RESOURCE_VERSION_CONFLICT");
        return old;
    }

    JsonNode delete(Accounts.Actor actor, String id, long revision, String key) throws Exception {
        var input = JSON.createObjectNode().put("expectedRevision", revision);
        return mutations.once(actor, "tools:delete:" + id, key, input, c -> {
            var old = current(c, actor, id, revision);
            if (old.hasNonNull("publishedResourceId")) {
                String resource = old.get("publishedResourceId").asText();
                var release = resources.get(c, actor, RESOURCE, resource, null, true);
                if (!"tool".equals(release.path("type").asText())
                        || !id.equals(release.at("/manifest/workspaceId").asText())
                        || !release.path("versionId").equals(old.path("publishedVersionId")))
                    throw fail(409, "TOOL_BINDING_CHANGED");
                if (ToolReferences.inUse(c, actor.principal(), resource, "customToolBindings"))
                    throw fail(409, "TOOL_IN_USE");
                ToolReferences.retire(c, actor.principal(), RESOURCE, resource, release.get("revision").asLong());
                audit(c, actor, RESOURCE + ".deleted", resource);
            }
            ToolReferences.retire(c, actor.principal(), KIND, id, revision);
            audit(c, actor, KIND + ".deleted", id);
            return JSON.createObjectNode().put("ok", true);
        });
    }

    JsonNode publish(Accounts.Actor actor, String id, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision");
        long revision = RequestFields.expectedRevision(input);
        var saved = mutations.once(actor, "tools:publish:" + id, key, input, c -> {
            var old = current(c, actor, id, revision);
            if ("published".equals(old.path("status").asText())) return receipt(old);
            var body = ToolValidation.configuration(configuration(old));
            var binding = JSON.createObjectNode().put("name", body.get("name").asText()).put("type", "tool");
            var manifest = binding.putObject("manifest").put("workspaceId", id)
                    .put("workspaceRevision", Long.toString(revision + 1));
            for (String field : List.of("functionName", "description", "kind"))
                manifest.set(field, body.get(field));
            manifest.set("inputSchema", ToolValidation.parameters(body));
            var published = resources.save(c, actor, RESOURCE, old.path("publishedResourceId").textValue(),
                    binding, old.hasNonNull("publishedRevision") ? old.get("publishedRevision").asLong() : null);
            body.put("status", "published").put("publishedResourceId", published.get("id").asText())
                    .put("publishedVersionId", published.get("versionId").asText())
                    .put("publishedRevision", published.get("revision").asText());
            return receipt(resources.save(c, actor, KIND, id, body, revision));
        });
        return read(actor, id, saved.get("revision").asLong());
    }

    JsonNode version(Accounts.Actor actor, String id, String versionId) throws Exception {
        return resources.db.read(c -> {
            WorkspaceScope.access(c, actor);
            var fixed = published(c, actor, versionId);
            if (!id.equals(fixed.get("id").asText())) throw fail(404, "RESOURCE_NOT_FOUND");
            return view(fixed, true);
        });
    }

    private JsonNode published(Connection c, Accounts.Actor actor, String versionId) throws Exception {
        var row = one(c, """
                SELECT r.id,v.revision FROM studio_res_item_view r
                  JOIN studio_res_version_view v ON v.resource_id=r.id
                 WHERE r.kind='agent-resource' AND r.deleted=FALSE AND r.tenant_id=? AND r.space_id=?
                   AND r.owner_id=? AND v.id=?
                """, actor.tenantId(), actor.spaceId(), actor.userId(), versionId);
        if (row == null) throw fail(404, "RESOURCE_NOT_FOUND");
        var reference = resources.get(c, actor, RESOURCE, text(row, "id"), number(row, "revision"), false);
        if (!"tool".equals(reference.path("type").textValue())) throw fail(404, "RESOURCE_NOT_FOUND");
        var manifest = reference.path("manifest");
        var fixed = resources.get(c, actor, KIND, manifest.path("workspaceId").asText(),
                RequestFields.revision(manifest.path("workspaceRevision").asText()), false);
        if (!"published".equals(fixed.path("status").textValue())
                || !versionId.equals(fixed.path("publishedVersionId").textValue())
                || !reference.path("id").equals(fixed.path("publishedResourceId"))
                || !reference.path("revision").asText().equals(fixed.path("publishedRevision").textValue()))
            throw fail(409, "TOOL_BINDING_CHANGED");
        for (String key : List.of("functionName", "description", "kind"))
            if (!fixed.path(key).equals(manifest.path(key))) throw fail(409, "TOOL_BINDING_CHANGED");
        if (!ToolValidation.parameters(fixed).equals(manifest.path("inputSchema")))
            throw fail(409, "TOOL_BINDING_CHANGED");
        return fixed;
    }

    /** The gateway handler verifies the active session, member, call and authorization before this step. */
    public JsonNode runPublished(WorkspacePrincipal owner, String versionId, JsonNode arguments, String operationId)
            throws Exception {
        return runPublished(owner, versionId, arguments, operationId, null, null, null);
    }

    JsonNode runPublished(WorkspacePrincipal owner, String versionId, JsonNode arguments, String operationId,
            SessionFiles files, String session, String run) throws Exception {
        var actor = new ExecutionResources(resources).actor(owner);
        var fixed = resources.db.read(c -> published(c, actor, versionId));
        var config = configuration(fixed);
        if (!config.has("fileField")) return invoke(owner, config, arguments, versionId, operationId, List.of());
        if (files == null) throw fail(409, "SESSION_FILES_DISABLED");
        ToolValidation.validateArguments(ToolValidation.parameters(config), arguments);
        ObjectNode fields = arguments.deepCopy();
        var names = fields.remove(config.get("fileField").textValue());
        var uploads = ToolUpload.selected(names, files.inputs(owner, session, run));
        return invoke(owner, config, fields, versionId, operationId, uploads);
    }

    public JsonNode runPublished(WorkspacePrincipal owner, String versionId, JsonNode arguments) throws Exception {
        return runPublished(owner, versionId, arguments, UUID.randomUUID().toString());
    }

    private JsonNode invoke(WorkspacePrincipal owner, JsonNode config, JsonNode args, String version, String operation,
            List<ToolUpload> uploads) throws Exception {
        ToolValidation.arguments(config, args);
        JsonNode result;
        if ("http".equals(config.get("kind").asText())) {
            result = ToolConnections.execute(owner, config, args, connectionsFile, uploads);
        } else {
            var runner = resources.codeTools;
            if (runner == null) throw fail(503, "TOOL_SANDBOX_UNAVAILABLE");
            result = runner.execute(owner, config, args, version, operation);
        }
        return ToolValidation.result(result);
    }

    /** Reserve before any outbound work. A lost response must not repeat a write. */
    JsonNode test(Accounts.Actor actor, String id, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision", "arguments", "files");
        long revision = RequestFields.expectedRevision(input);
        var uploads = ToolUpload.forTest(input.path("files"));
        String operation = UUID.randomUUID().toString();
        String action = "tools:test:" + id;
        String scope = Passwords.digest(actor.tenantId() + ":" + actor.spaceId() + ":" + action);
        String aad = scope + "/" + actor.userId() + "/" + key;
        ResourceMutations.validateKey(key);
        var receipt = new SkillExecution.Receipt(actor.userId(), scope, key, Passwords.digest(json(input)));
        var reservation = resources.db.tx(c -> {
            resources.writeContext(c, actor);
            var prior = receipt.prior(c, true);
            if (prior != null && !prior.notStarted()) return prior.body();
            var current = current(c, actor, id, revision);
            String field = current.path("fileField").textValue();
            if (field == null ? !uploads.isEmpty() : uploads.isEmpty() || input.path("arguments").has(field))
                throw fail(400, "INVALID_TOOL_FILES");
            ToolValidation.arguments(current, input.path("arguments"));
            audit(c, actor, "tool.test.requested", id);
            var pending = JSON.createObjectNode().put("pending", operation);
            receipt.reserve(c, prior, pending);
            return pending;
        });
        if (!operation.equals(reservation.path("pending").textValue())) {
            if (reservation.has("error")) throw fail(reservation.get("status").asInt(), reservation.get("error").asText());
            if (!reservation.has("receipt")) throw fail(409, "TOOL_RESULT_UNKNOWN");
            return JSON.readTree(resources.decrypt(reservation.get("receipt").asText(), aad));
        }

        long start = System.nanoTime();
        ObjectNode response = JSON.createObjectNode();
        ObjectNode stored = JSON.createObjectNode();
        try {
            var fixed = resources.db.read(c -> resources.get(c, actor, KIND, id, revision, false));
            var output = invoke(actor.principal(), configuration(fixed), input.get("arguments"),
                    fixed.get("versionId").asText(), operation, uploads);
            response.put("durationMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            response.set("result", output);
            stored.put("receipt", resources.encrypt(json(response), aad));
        } catch (CodeToolRunner.Busy busy) {
            resources.db.tx(c -> {
                receipt.replace(c, stored.put("status", "not_started"));
                audit(c, actor, "tool.test.busy", id);
                return null;
            });
            throw busy;
        } catch (ConfigurationStore.Failure rejected) {
            stored.put("status", rejected.status).put("error", rejected.getMessage());
        } catch (Exception uncertain) {
            stored.put("status", 409).put("error", "TOOL_RESULT_UNKNOWN");
        }
        resources.db.tx(c -> {
            resources.writeContext(c, actor);
            if (update(c, """
                    UPDATE studio_biz_request_view SET response_json=?
                     WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                    """, document(c, json(stored)), actor.userId(), scope, key, Passwords.digest(json(input))) != 1)
                throw fail(409, "TOOL_RESULT_UNKNOWN");
            audit(c, actor, stored.has("error") ? "tool.test.failed" : "tool.test.completed", id);
            return null;
        });
        if (stored.has("error")) throw fail(stored.get("status").asInt(), stored.get("error").asText());
        return response;
    }
}
