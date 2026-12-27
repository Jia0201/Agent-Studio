package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.ToolReferences;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** Versioned MCP configuration and evidence metadata. The isolated gateway owns tool execution. */
public final class McpWorkspace {
    static final String KIND = "mcp-workspace",
            OPERATION = "mcp-workspace-operation",
            EXAMPLE = "mcp-workspace-example",
            CANDIDATE = "mcp-workspace-candidate",
            PUBLICATION = "mcp-workspace-publication";
    static final int MAX_TOOLS = 32, MAX_MAPPINGS = 100, MAX_ARGUMENTS = 32768, MAX_EXAMPLE = 65536;
    static final Set<String> PREFLIGHT_REJECTIONS = McpWorkspaceOperations.PREFLIGHT_REJECTIONS;

    interface Gateway {
        JsonNode discover(Accounts.Actor actor, JsonNode resource) throws Exception;

        JsonNode prepare(Accounts.Actor actor, JsonNode resource, String catalogHash)
                throws Exception;

        JsonNode call(
                Accounts.Actor actor,
                JsonNode resource,
                String catalogHash,
                String operationId,
                String tool,
                JsonNode arguments)
                throws Exception;

        JsonNode audit(
                Accounts.Actor actor,
                JsonNode resource,
                String operationId,
                String cursor,
                int limit)
                throws Exception;
    }

    final Resources resources;
    final ResourceMutations transactions;
    final Gateway gateway;
    final McpDirectoryCache directoryCache;
    private final McpWorkspaceValidator validator;
    private final McpWorkspaceOperations operations;

    McpWorkspace(Resources resources, Gateway gateway) {
        this(resources, gateway, null);
    }

    McpWorkspace(Resources resources, Gateway gateway, McpDirectoryCache directoryCache) {
        this.directoryCache = directoryCache;
        this.resources = resources;
        this.transactions = new ResourceMutations(resources);
        this.gateway = gateway;
        this.validator = new McpWorkspaceValidator(resources);
        this.operations = new McpWorkspaceOperations(this, resources, transactions);
    }

    public McpWorkspace(Resources resources, PlatformMcpWorkspaceGateway gateway) {
        this(resources, gateway, null);
    }

    public McpWorkspace(
            Resources resources, PlatformMcpWorkspaceGateway gateway, McpDirectoryCache directoryCache) {
        this(
                resources,
                gateway == null
                        ? null
                        : new Gateway() {
                            public JsonNode discover(Accounts.Actor a, JsonNode r) throws Exception {
                                return gateway.discover(a, r);
                            }

                            public JsonNode prepare(Accounts.Actor a, JsonNode r, String h) throws Exception {
                                return gateway.prepare(a, r, h);
                            }

                            public JsonNode call(
                                    Accounts.Actor a, JsonNode r, String h, String o, String t, JsonNode args)
                                    throws Exception {
                                return gateway.call(a, r, h, o, t, args);
                            }

                            public JsonNode audit(
                                    Accounts.Actor a, JsonNode r, String o, String c, int n) throws Exception {
                                return gateway.audit(a, r, o, c, n);
                            }
                        },
                directoryCache);
    }

    static ObjectNode object() { return ConfigurationStore.JSON.createObjectNode(); }

    static long revision(JsonNode input) { return RequestFields.expectedRevision(input); }

    static String digest(JsonNode input) { return Passwords.digest(input.toString()); }

    static void key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    static String id(String scope) {
        return UUID.nameUUIDFromBytes(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    static void bounded(JsonNode value, int max, String code) {
        if (value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > max)
            throw fail(413, code);
    }

    void runtime() {
        if (gateway == null) throw fail(503, "MCP_GATEWAY_NOT_CONFIGURED");
    }

    ObjectNode capabilities() {
        boolean available = gateway != null;
        return object().put("create", true)
                .put("edit", true)
                .put("discover", available)
                .put("test", available)
                .put("publish", available)
                .put("saveExample", available)
                .put("generateOutput", available)
                .put("applyOutput", true);
    }

    JsonNode limits() {
        return node(
                Map.of(
                        "maxTools", MAX_TOOLS,
                        "maxMappings", MAX_MAPPINGS,
                        "maxArgumentsBytes", MAX_ARGUMENTS,
                        "maxExampleBytes", MAX_EXAMPLE));
    }

    static ObjectNode body(JsonNode value) {
        var b = (ObjectNode) value.deepCopy();
        Resources.strip(b);
        return b;
    }

    JsonNode owned(Connection c, Accounts.Actor actor, String workspace, Long rev, boolean lock)
            throws Exception {
        WorkspaceScope.access(c, actor);
        return ownedVerified(c, actor, workspace, rev, lock);
    }

    JsonNode ownedVerified(Connection c, Accounts.Actor actor, String workspace, Long rev, boolean lock)
            throws Exception {
        var result = resources.get(c, actor, KIND, RequestFields.uuid(workspace), rev, lock);
        var clean = body(result);
        if (!digest(clean).equals(result.path("contentHash").asText()))
            throw fail(409, "MCP_WORKSPACE_HASH_MISMATCH");
        return result;
    }

    JsonNode owned(Accounts.Actor a, String workspace) throws Exception {
        return resources.db.read(c -> owned(c, a, workspace, null, false));
    }

    void authentication(Connection c, Accounts.Actor actor, JsonNode authentication) throws Exception {
        validator.authentication(c, actor, authentication);
    }

    static void pointer(JsonNode value) { McpWorkspaceValidator.pointer(value); }

    static void schema(JsonNode value) { McpWorkspaceValidator.schema(value); }

    static void noReferences(JsonNode value, int depth) { McpWorkspaceValidator.noReferences(value, depth); }

    ObjectNode configuration(Connection c, Accounts.Actor actor, JsonNode input) throws Exception {
        return validator.configuration(c, actor, input);
    }

    ObjectNode summary(JsonNode resource) {
        String hash = resource.path("configurationDigest").asText();
        var publication = resource.path("publication");
        boolean published = publication.isObject();
        var out =
                object().put("id", resource.path("id").asText())
                        .put("name", resource.at("/configuration/name").asText())
                        .put("sourceType", resource.at("/configuration/sourceType").asText())
                        .put(
                                "status",
                                !published
                                        ? "draft"
                                        : publication.path("configurationDigest").asText().equals(hash)
                                                ? "published"
                                                : "modified")
                        .put("toolsEnabled", enabled(resource.path("configuration")).size())
                        .put("updatedAt", resource.path("updatedAt").asText());
        if (published) out.set("publishedVersion", publication.path("version"));
        else out.putNull("publishedVersion");
        var connection =
                resource.path("connection").isObject()
                        ? (ObjectNode) resource.path("connection").deepCopy()
                        : object().put("status", "not_checked").put("configurationDigest", hash);
        connection.put("outdated", !connection.path("configurationDigest").asText().equals(hash));
        out.set("connection", connection);
        return out;
    }

    JsonNode detail(JsonNode resource) {
        var out = object();
        out.set("workspace", summary(resource).set("createdAt", resource.get("createdAt")));
        out.set(
                "draft",
                object().put("revision", resource.path("revision").asText())
                        .put("configurationDigest", resource.path("configurationDigest").asText())
                        .set("configuration", resource.path("configuration")));
        out.set(
                "catalog",
                resource.path("catalog").isMissingNode()
                        ? ConfigurationStore.JSON.nullNode()
                        : resource.path("catalog"));
        out.set(
                "publication",
                resource.path("publication").isMissingNode()
                        ? ConfigurationStore.JSON.nullNode()
                        : resource.path("publication"));
        out.set("capabilities", capabilities());
        out.set("limits", limits());
        if (resource.has("platformOutputSchemas"))
            out.set("platformOutputSchemas", resource.path("platformOutputSchemas"));
        return out;
    }

    JsonNode detail(Accounts.Actor a, String id) throws Exception {
        return detail(owned(a, id));
    }

    JsonNode list(Accounts.Actor actor, String search, int page, int size) throws Exception {
        return list(actor, search, "", "", page, size);
    }

    JsonNode list(
            Accounts.Actor actor, String search, String sourceType, String status, int page, int size)
            throws Exception {
        return list(WorkspaceScope.member(actor), search, sourceType, status, page, size);
    }

    JsonNode list(
            WorkspaceScope scope, String search, String sourceType, String status, int page, int size)
            throws Exception {
        if (!sourceType.isEmpty() && !Set.of("remote_mcp", "http").contains(sourceType)
                || !status.isEmpty() && !Set.of("draft", "published", "modified").contains(status))
            throw fail(400, "INVALID_MCP_FILTER");
        if (search == null) search = "";
        if (search.length() > 120 || page < 1 || page > 100000 || size < 1 || size > DirectoryPageSize.MAX)
            throw fail(400, "INVALID_MCP_PAGE");
        String filter = "r.kind=?";
        var args = new ArrayList<Object>(List.of(KIND));
        if (!search.isEmpty()) {
            filter += " AND mc.config_name LIKE ? ESCAPE '!'";
            args.add("%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        if (!sourceType.isEmpty()) {
            filter += " AND mc.source_type=?";
            args.add(sourceType);
        }
        if (!status.isEmpty()) {
            filter += " AND mc.publish_state=?";
            args.add(status);
        }
        String predicate = filter;
        var directory = directoryCache == null
                ? WorkspaceDirectory.Directory.MCP : WorkspaceDirectory.Directory.MCP_INDEX;
        var result = resources.db.read(c -> WorkspaceDirectory.read(
                c, scope, directory, predicate, args, "v.created_at DESC", page, size));
        return directoryPage(result, page, size);
    }

    JsonNode directoryPage(WorkspaceDirectory.Page result, int page, int size) throws Exception {
        var out = object().put("total", result.total()).put("page", page).put("pageSize", size);
        var items = out.putArray("items");
        var rows = result.items();
        var cached = directoryCache == null ? null : directoryCache.read(resources.db, rows, this::verifiedSummary);
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var item = cached == null ? verifiedSummary(row, text(row, "body_json")) : cached.get(i);
            // Creation belongs to the resource head, independently of the cached revision.
            items.add(item.put("createdAt", Instant.ofEpochMilli(number(row, "resource_created_at")).toString()));
        }
        out.set("capabilities", capabilities());
        out.set("limits", limits());
        return out;
    }

    private ObjectNode verifiedSummary(Map<String, Object> row, String encoded) throws Exception {
        if (encoded == null || !Passwords.digest(encoded).equals(text(row, "content_hash")))
            throw fail(409, "MCP_WORKSPACE_HASH_MISMATCH");
        var metadata = (ObjectNode) ConfigurationStore.JSON.readTree(encoded);
        metadata.put("id", text(row, "id"))
                .put("updatedAt", Instant.ofEpochMilli(number(row, "created_at")).toString());
        return summary(metadata);
    }

    JsonNode save(Accounts.Actor a, String workspace, Long expected, JsonNode input, String key)
            throws Exception {
        if (workspace != null) RequestFields.uuid(workspace);
        return transactions.once(
                a,
                "mcp-workspace-save:" + Objects.toString(workspace, "new"),
                key,
                node(Map.of("configuration", input, "expectedRevision", expected == null ? "0" : expected.toString())),
                c -> {
                    var config = configuration(c, a, input);
                    ObjectNode b;
                    if (workspace == null) {
                        b = object().put("publicationCounter", 0);
                        b.putNull("publication");
                        b.putNull("catalog");
                    } else b = body(owned(c, a, workspace, null, true));
                    b.put("name", config.path("name").asText())
                            .put("configurationDigest", digest(config));
                    b.set("configuration", config);
                    return detail(resources.save(c, a, KIND, workspace, b, expected));
                });
    }

    JsonNode cached(Accounts.Actor a, String scope, String key, JsonNode input) throws Exception {
        key(key);
        String scoped = Passwords.digest(a.tenantId() + ":" + a.spaceId() + ":" + scope);
        return resources.db.read(
                c -> {
                    WorkspaceScope.access(c, a);
                    var old =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    a.userId(),
                                    scoped,
                                    key);
                    if (old == null) return null;
                    if (!digest(input).equals(text(old, "digest")))
                        throw fail(409, "IDEMPOTENCY_CONFLICT");
                    return ConfigurationStore.JSON.readTree(text(old, "response_json"));
                });
    }

    JsonNode expected(Accounts.Actor a, String workspace, long revision) throws Exception {
        var r = owned(a, workspace);
        if (r.path("revision").asLong() != revision) throw fail(409, "RESOURCE_VERSION_CONFLICT");
        return r;
    }

    JsonNode discover(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision");
        long revision = revision(input);
        String scope = "mcp-workspace-discover:" + workspace;
        var old = cached(a, scope, key, input);
        if (old != null) return old;
        runtime();
        var fixed = expected(a, workspace, revision);
        JsonNode found;
        String error = null;
        try {
            found = gateway.discover(a, fixed);
        } catch (ConfigurationStore.Failure failure) {
            found = null;
            error = failure.getMessage();
        }
        JsonNode catalog = found;
        String errorCode = error;
        return transactions.once(
                a,
                scope,
                key,
                input,
                c -> {
                    var current = owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != revision)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var b = body(current);
                    var evidence =
                            object().put("configurationDigest", current.path("configurationDigest").asText())
                                    .put("observedAt", Instant.now().toString());
                    if (catalog != null) {
                        String hash = catalog.path("catalogHash").asText();
                        if (!hash.matches("[a-f0-9]{64}") || !catalog.path("tools").isArray())
                            throw fail(502, "INVALID_MCP_CATALOG");
                        evidence.put(
                                        "status",
                                        current.at("/configuration/sourceType").asText().equals("http")
                                                ? "configuration_validated"
                                                : "connected")
                                .put("catalogHash", hash);
                        b.set(
                                "catalog",
                                object().put("hash", hash)
                                        .put("configurationDigest", current.path("configurationDigest").asText())
                                        .set("tools", catalog.path("tools")));
                    } else evidence.put("status", "failed").put("errorCode", errorCode);
                    b.set("connection", evidence);
                    return detail(resources.save(c, a, KIND, workspace, b, revision));
                });
    }

    static List<String> enabled(JsonNode configuration) {
        var result = new ArrayList<String>();
        for (var tool : configuration.path("tools"))
            if (tool.path("enabled").asBoolean()) result.add(tool.path("name").asText());
        return result;
    }

    String ready(JsonNode fixed) {
        String digest = fixed.path("configurationDigest").asText();
        if (!fixed.path("catalog").isObject()
                || !fixed.at("/catalog/configurationDigest").asText().equals(digest)
                || !Set.of("connected", "configuration_validated")
                        .contains(fixed.at("/connection/status").asText())
                || !fixed.at("/connection/configurationDigest").asText().equals(digest))
            throw fail(409, "MCP_DISCOVERY_REQUIRED");
        if (enabled(fixed.path("configuration")).isEmpty())
            throw fail(400, "MCP_ENABLED_TOOL_REQUIRED");
        var names = new HashSet<String>();
        for (var item : fixed.at("/catalog/tools")) names.add(item.path("name").asText());
        if (!names.containsAll(enabled(fixed.path("configuration"))))
            throw fail(409, "MCP_TOOL_CATALOG_DRIFT");
        return fixed.at("/catalog/hash").asText();
    }

    JsonNode publish(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision");
        long revision = revision(input);
        String scope = "mcp-workspace-publish:" + workspace;
        var old = cached(a, scope, key, input);
        if (old != null) return old;
        runtime();
        var fixed = expected(a, workspace, revision);
        String hash = ready(fixed);
        var prepared = gateway.prepare(a, fixed, hash);
        if (!prepared.path("policyApproved").asBoolean()
                || !hash.equals(prepared.path("catalogHash").asText()))
            throw fail(403, "MCP_OPERATOR_APPROVAL_REQUIRED");
        return transactions.once(
                a,
                scope,
                key,
                input,
                c -> {
                    var current = owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != revision)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var b = body(current);
                    var config = (ObjectNode) current.path("configuration").deepCopy();
                    config.remove("name");
                    var manifest =
                            object().put("sourceType", config.path("sourceType").asText())
                                    .put("transport", "streamable-http")
                                    .put("readOnly", true)
                                    .put("sourceCatalogHash", hash)
                                    .put("configurationDigest", current.path("configurationDigest").asText());
                    manifest.set("allowedTools", node(enabled(config)));
                    manifest.set("sourceConfiguration", config);
                    if (config.path("sourceType").asText().equals("remote_mcp"))
                        manifest.put("url", config.at("/connection/url").asText());
                    var resourceBody =
                            object().put("name", current.path("name").asText())
                                    .put("type", "mcp")
                                    .put("readOnly", true)
                                    .put("scriptsDeclared", false);
                    resourceBody.set("manifest", manifest);
                    var prior = current.path("publication");
                    var resource =
                            resources.save(
                                    c,
                                    a,
                                    "agent-resource",
                                    prior.isObject() ? prior.path("resourceId").asText() : null,
                                    resourceBody,
                                    prior.isObject() ? prior.path("resourceRevision").asLong() : null);
                    long version = current.path("publicationCounter").asLong() + 1;
                    var publication =
                            object().put("version", Long.toString(version))
                                    .put("resourceId", resource.path("id").asText())
                                    .put("resourceRevision", resource.path("revision").asText())
                                    .put("configurationDigest", current.path("configurationDigest").asText())
                                    .put("catalogHash", hash)
                                    .put("publishedAt", Instant.now().toString());
                    var snapshot =
                            object().put("workspaceId", workspace)
                                    .put("version", Long.toString(version))
                                    .put("readOnly", true);
                    snapshot.set("configuration", current.path("configuration").deepCopy());
                    snapshot.set("catalog", current.path("catalog").deepCopy());
                    snapshot.set("publication", publication.deepCopy());
                    resources.save(c, a, PUBLICATION, null, snapshot, null);
                    b.put("publicationCounter", version);
                    b.set("publication", publication);
                    return detail(resources.save(c, a, KIND, workspace, b, revision));
                });
    }

    static ObjectNode receipt(JsonNode operation, JsonNode current) {
        return McpWorkspaceOperations.receipt(operation, current);
    }

    static String operationId(Accounts.Actor a, String workspace, String key) {
        return McpWorkspaceOperations.operationId(a, workspace, key);
    }

    JsonNode operationByKey(Accounts.Actor a, String workspace, String key) throws Exception {
        return operations.operationByKey(a, workspace, key);
    }

    JsonNode operationResource(Accounts.Actor a, String workspace, String operation) throws Exception {
        return operations.operationResource(a, workspace, operation);
    }

    JsonNode test(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        return operations.test(a, workspace, input, key);
    }

    void recordRejection(Accounts.Actor a, String workspace, String operation, String code) throws Exception {
        operations.recordRejection(a, workspace, operation, code);
    }

    void recordResult(Accounts.Actor a, String workspace, String operation, JsonNode result) throws Exception {
        operations.recordResult(a, workspace, operation, result);
    }

    JsonNode operation(Accounts.Actor a, String workspace, String operation) throws Exception {
        return operations.operation(a, workspace, operation);
    }

    JsonNode operations(Accounts.Actor a, String workspace, String cursor, int limit) throws Exception {
        return operations.operations(a, workspace, cursor, limit);
    }

    static JsonNode redact(JsonNode value) { return McpWorkspaceValidator.redact(value); }

    JsonNode sample(JsonNode operation) throws Exception { return operations.sample(operation); }

    JsonNode sourceOperation(Accounts.Actor a, String workspace, JsonNode input) throws Exception {
        return operations.sourceOperation(a, workspace, input);
    }

    JsonNode example(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        return operations.example(a, workspace, input, key);
    }

    static JsonNode infer(JsonNode data, int depth) { return McpWorkspaceValidator.infer(data, depth); }

    JsonNode candidate(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        return operations.candidate(a, workspace, input, key);
    }

    JsonNode apply(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        return operations.apply(a, workspace, input, key);
    }

    JsonNode versions(Accounts.Actor a, String workspace) throws Exception {
        owned(a, workspace);
        return resources.db.read(
                c -> {
                    var out = object();
                    var items = out.putArray("items");
                    for (var row :
                            rows(
                                    c,
                                    "SELECT v.body_json FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=?"
                                        + " AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE"
                                        + " AND JSON_VALUE(v.body_json,'$.workspaceId')=? ORDER BY"
                                        + " r.created_at DESC,r.id",
                                    PUBLICATION,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    workspace))
                        items.add(
                                ConfigurationStore.JSON
                                        .readTree(text(row, "body_json"))
                                        .path("publication"));
                    return out;
                });
    }

    JsonNode version(Accounts.Actor a, String workspace, String version) throws Exception {
        owned(a, workspace);
        revision(node(Map.of("expectedRevision", version)));
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT r.id FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=?"
                                        + " AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE"
                                        + " AND JSON_VALUE(v.body_json,'$.workspaceId')=? AND"
                                        + " JSON_VALUE(v.body_json,'$.version')=?",
                                    PUBLICATION,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    workspace,
                                    version);
                    if (row == null) throw fail(404, "MCP_PUBLICATION_NOT_FOUND");
                    var stored = resources.get(c, a, PUBLICATION, text(row, "id"), null, false);
                    var clean = body(stored);
                    if (!digest(clean).equals(stored.path("contentHash").asText()))
                        throw fail(409, "MCP_PUBLICATION_HASH_MISMATCH");
                    clean.remove("workspaceId");
                    return clean;
                });
    }

    JsonNode delete(Accounts.Actor actor, String workspace, long expected, String key) throws Exception {
        return transactions.once(
                actor,
                "mcp-workspace-delete:" + workspace,
                key,
                object().put("expectedRevision", Long.toString(expected)),
                c -> {
                    var current = owned(c, actor, workspace, null, true);
                    if (current.path("revision").asLong() != expected)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var publication = current.path("publication");
                    if (publication.isObject()) {
                        String id = publication.path("resourceId").asText();
                        long revision = publication.path("resourceRevision").asLong();
                        var resource = resources.get(c, actor, "agent-resource", id, null, true);
                        if (!resource.path("type").asText().equals("mcp")
                                || resource.path("revision").asLong() != revision)
                            throw fail(409, "RESOURCE_VERSION_CONFLICT");
                        if (ToolReferences.inUse(c, actor.principal(), id, "mcpBindings"))
                            throw fail(409, "MCP_WORKSPACE_IN_USE");
                        ToolReferences.retire(c, actor.principal(), "agent-resource", id, revision);
                        audit(c, actor, "agent-resource.deleted", id);
                    }
                    ToolReferences.retire(c, actor.principal(), KIND, workspace, expected);
                    audit(c, actor, KIND + ".deleted", workspace);
                    return object().put("deleted", true);
                });
    }

    JsonNode export(Accounts.Actor a, String workspace) throws Exception {
        var fixed = owned(a, workspace);
        var template = (ObjectNode) fixed.path("configuration").deepCopy();
        var bindings = ConfigurationStore.JSON.createArrayNode();
        exportAuthentication(template, "/authentication", bindings);
        for (int index = 0; index < template.path("tools").size(); index++)
            exportAuthentication(
                    (ObjectNode) template.path("tools").get(index),
                    "/tools/" + index + "/authentication",
                    bindings);
        var out = object().put("formatVersion", "mcp-workspace-template/1");
        out.set("mcpConfigurationTemplate", template);
        out.set("requiredCredentialBindings", bindings);
        return out;
    }

    static void exportAuthentication(ObjectNode parent, String path, ArrayNode bindings) {
        McpWorkspaceValidator.exportAuthentication(parent, path, bindings);
    }
}
