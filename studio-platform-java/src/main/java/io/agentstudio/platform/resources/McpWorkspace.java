package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;

import java.io.ByteArrayInputStream;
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
    final io.agentstudio.contracts.ContractValidator configurationContract =
            new io.agentstudio.contracts.ContractValidator(
                    "mcp-workspace-configuration.schema.json");

    McpWorkspace(Resources resources, Gateway gateway) {
        this.resources = resources;
        this.transactions = new ResourceMutations(resources);
        this.gateway = gateway;
    }

    public McpWorkspace(Resources resources, PlatformMcpWorkspaceGateway gateway) {
        this(
                resources,
                gateway == null
                        ? null
                        : new Gateway() {
                            public JsonNode discover(Accounts.Actor a, JsonNode r)
                                    throws Exception {
                                return gateway.discover(a, r);
                            }

                            public JsonNode prepare(Accounts.Actor a, JsonNode r, String h)
                                    throws Exception {
                                return gateway.prepare(a, r, h);
                            }

                            public JsonNode call(
                                    Accounts.Actor a,
                                    JsonNode r,
                                    String h,
                                    String o,
                                    String t,
                                    JsonNode args)
                                    throws Exception {
                                return gateway.call(a, r, h, o, t, args);
                            }

                            public JsonNode audit(
                                    Accounts.Actor a, JsonNode r, String o, String c, int n)
                                    throws Exception {
                                return gateway.audit(a, r, o, c, n);
                            }
                        });
    }

    static ObjectNode object() {
        return ConfigurationStore.JSON.createObjectNode();
    }

    static long revision(JsonNode input) {
        return RequestFields.expectedRevision(input);
    }

    static String digest(JsonNode input) {
        return Passwords.digest(input.toString());
    }

    static void key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    static String id(String scope) {
        return UUID.nameUUIDFromBytes(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString();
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
                        "maxTools",
                        MAX_TOOLS,
                        "maxMappings",
                        MAX_MAPPINGS,
                        "maxArgumentsBytes",
                        MAX_ARGUMENTS,
                        "maxExampleBytes",
                        MAX_EXAMPLE));
    }

    static ObjectNode body(JsonNode value) {
        var b = (ObjectNode) value.deepCopy();
        Resources.strip(b);
        return b;
    }

    JsonNode owned(Connection c, Accounts.Actor actor, String workspace, Long rev, boolean lock)
            throws Exception {
        WorkspaceScope.access(c, actor);
        var result = resources.get(c, actor, KIND, RequestFields.uuid(workspace), rev, lock);
        var clean = body(result);
        if (!digest(clean).equals(result.path("contentHash").asText()))
            throw fail(409, "MCP_WORKSPACE_HASH_MISMATCH");
        return result;
    }

    JsonNode owned(Accounts.Actor a, String workspace) throws Exception {
        return resources.db.read(c -> owned(c, a, workspace, null, false));
    }

    void authentication(Connection c, Accounts.Actor actor, JsonNode authentication)
            throws Exception {
        if (authentication.isMissingNode()) return;
        if (!authentication.isObject()) throw fail(400, "INVALID_MCP_AUTHENTICATION");
        String type = authentication.path("type").asText();
        if (type.equals("none")) {
            fields(authentication, "type");
            return;
        }
        if (!Set.of("bearer", "header").contains(type))
            throw fail(400, "INVALID_MCP_AUTHENTICATION");
        fields(authentication, "type", "headerName", "credentialRef");
        if (type.equals("header")
                && !authentication
                        .path("headerName")
                        .asText()
                        .matches("[A-Za-z][A-Za-z0-9-]{0,79}"))
            throw fail(400, "INVALID_MCP_AUTH_HEADER");
        var reference = authentication.path("credentialRef");
        fields(reference, "id", "revision");
        String credential = RequestFields.uuid(reference.path("id").asText());
        long revision = revision(node(Map.of("expectedRevision", reference.path("revision"))));
        var fixed = resources.get(c, actor, "mcp-credential", credential, revision, false);
        var current = resources.get(c, actor, "mcp-credential", credential, null, false);
        if (fixed.path("revoked").asBoolean()
                || current.path("revoked").asBoolean()
                || !fixed.path("enabled").asBoolean(true)
                || !current.path("enabled").asBoolean(true))
            throw fail(409, "MCP_CREDENTIAL_UNAVAILABLE");
    }

    static void pointer(JsonNode value) {
        if (!value.isTextual()
                || value.asText().length() > 512
                || !value.asText().matches("(?:/(?:[^~/]|~[01])*)*"))
            throw fail(400, "INVALID_MCP_JSON_POINTER");
    }

    static void schema(JsonNode value) {
        if (!value.isObject()) throw fail(400, "INVALID_MCP_SCHEMA");
        bounded(value, 65536, "MCP_SCHEMA_TOO_LARGE");
        noReferences(value, 0);
        try {
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(
                            new ByteArrayInputStream(
                                    ConfigurationStore.JSON.writeValueAsBytes(value)));
        } catch (Exception e) {
            throw fail(400, "INVALID_MCP_SCHEMA");
        }
    }

    static void noReferences(JsonNode value, int depth) {
        if (depth > 32) throw fail(400, "MCP_SCHEMA_TOO_DEEP");
        if (value.isObject()) {
            var fields = value.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                if (Set.of("$ref", "$dynamicRef", "$recursiveRef", "$id").contains(e.getKey()))
                    throw fail(400, "MCP_SCHEMA_REFERENCE_UNSUPPORTED");
                noReferences(e.getValue(), depth + 1);
            }
        } else if (value.isArray()) for (var item : value) noReferences(item, depth + 1);
    }

    ObjectNode configuration(Connection c, Accounts.Actor actor, JsonNode input) throws Exception {
        if (!input.isObject()) throw fail(400, "INVALID_MCP_CONFIGURATION");
        fields(input, "name", "sourceType", "connection", "authentication", "tools");
        bounded(input, 262144, "MCP_CONFIGURATION_TOO_LARGE");
        String name = required(input, "name", 80), source = required(input, "sourceType", 20);
        if (!Set.of("remote_mcp", "http").contains(source)
                || !input.path("tools").isArray()
                || input.path("tools").size() > MAX_TOOLS)
            throw fail(400, "INVALID_MCP_CONFIGURATION");
        authentication(c, actor, input.path("authentication"));
        if (source.equals("http") && input.has("connection"))
            throw fail(400, "INVALID_HTTP_CONNECTION");
        if (input.has("connection")) {
            var connection = input.path("connection");
            fields(connection, "url", "transport");
            if (!connection.path("transport").asText().equals("streamable-http"))
                throw fail(400, "INVALID_MCP_TRANSPORT");
            resources.endpoint(required(connection, "url", 2048));
        }
        var names = new HashSet<String>();
        for (var tool : input.path("tools")) {
            String toolName = required(tool, "name", 80);
            if (!toolName.matches("[A-Za-z_][A-Za-z0-9_.-]{0,79}")
                    || !names.add(toolName)
                    || !tool.path("enabled").isBoolean()) throw fail(400, "INVALID_MCP_TOOL");
            if (source.equals("remote_mcp")) {
                fields(tool, "name", "enabled");
                continue;
            }
            fields(
                    tool,
                    "name",
                    "title",
                    "description",
                    "enabled",
                    "inputSchema",
                    "outputSchema",
                    "request",
                    "mappings",
                    "response",
                    "authentication");
            for (String field : List.of("title", "description"))
                if (tool.has(field)
                        && (!tool.path(field).isTextual()
                                || tool.path(field).asText().length() > 4000))
                    throw fail(400, "INVALID_MCP_TOOL_TEXT");
            if (tool.has("inputSchema")) schema(tool.path("inputSchema"));
            if (tool.hasNonNull("outputSchema")) schema(tool.path("outputSchema"));
            authentication(c, actor, tool.path("authentication"));
            if (tool.has("request")) {
                var request = tool.path("request");
                fields(request, "method", "url", "timeoutMs");
                if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD")
                        .contains(request.path("method").asText()))
                    throw fail(400, "INVALID_MCP_HTTP_METHOD");
                String url = required(request, "url", 2048);
                resources.endpoint(url.replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*\\}", "placeholder"));
                if (request.has("timeoutMs")
                        && (!request.path("timeoutMs").isIntegralNumber()
                                || request.path("timeoutMs").asLong() < 100
                                || request.path("timeoutMs").asLong() > 30000))
                    throw fail(400, "INVALID_MCP_TIMEOUT");
            }
            if (tool.has("mappings")) {
                if (!tool.path("mappings").isArray() || tool.path("mappings").size() > MAX_MAPPINGS)
                    throw fail(400, "INVALID_MCP_MAPPINGS");
                for (var mapping : tool.path("mappings")) {
                    fields(mapping, "from", "in", "target");
                    pointer(mapping.path("from"));
                    String target = mapping.path("target").asText();
                    if (mapping.path("in").asText().equals("body")) pointer(mapping.path("target"));
                    else if (!mapping.path("target").isTextual()
                            || !target.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}"))
                        throw fail(400, "INVALID_MCP_MAPPING_TARGET");
                    if (!Set.of("path", "query", "header", "body")
                            .contains(mapping.path("in").asText()))
                        throw fail(400, "INVALID_MCP_MAPPING");
                }
            }
            if (tool.has("response")) {
                var response = tool.path("response");
                fields(response, "fields", "success");
                if (response.has("fields")) {
                    if (!response.path("fields").isArray()
                            || response.path("fields").size() > MAX_MAPPINGS)
                        throw fail(400, "INVALID_MCP_RESPONSE_FIELDS");
                    for (var field : response.path("fields")) {
                        fields(field, "name", "from");
                        required(field, "name", 80);
                        pointer(field.path("from"));
                    }
                }
                var success = response.path("success");
                fields(success, "statusCodes", "assertions");
                if (!success.path("statusCodes").isArray()
                        || success.path("statusCodes").isEmpty()
                        || success.path("statusCodes").size() > 20
                        || !success.path("assertions").isArray()
                        || success.path("assertions").isEmpty()
                        || success.path("assertions").size() > 20)
                    throw fail(400, "INVALID_MCP_SUCCESS");
                for (var code : success.path("statusCodes"))
                    if (!code.isIntegralNumber()
                            || !code.canConvertToInt()
                            || code.asInt() < 200
                            || code.asInt() > 299) throw fail(400, "INVALID_MCP_STATUS_CODE");
                for (var assertion : success.path("assertions")) {
                    fields(assertion, "from", "operator", "value");
                    pointer(assertion.path("from"));
                    if (!Set.of("exists", "equals").contains(assertion.path("operator").asText())
                            || assertion.path("operator").asText().equals("equals")
                                    && !assertion.has("value"))
                        throw fail(400, "INVALID_MCP_ASSERTION");
                }
            }
        }
        var out = (ObjectNode) input.deepCopy();
        out.put("name", name);
        if (!configurationContract.valid(out)) throw fail(400, "INVALID_MCP_CONFIGURATION");
        return out;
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
                                        : publication
                                                        .path("configurationDigest")
                                                        .asText()
                                                        .equals(hash)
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
        out.set("workspace", summary(resource));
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
            Accounts.Actor actor,
            String search,
            String sourceType,
            String status,
            int page,
            int size)
            throws Exception {
        return list(WorkspaceScope.member(actor), search, sourceType, status, page, size);
    }

    JsonNode list(
            WorkspaceScope scope,
            String search,
            String sourceType,
            String status,
            int page,
            int size)
            throws Exception {
        if (!sourceType.isEmpty() && !Set.of("remote_mcp", "http").contains(sourceType)
                || !status.isEmpty() && !Set.of("draft", "published", "modified").contains(status))
            throw fail(400, "INVALID_MCP_FILTER");
        if (search == null) search = "";
        if (search.length() > 120 || page < 1 || page > 100000 || size < 1 || size > 100)
            throw fail(400, "INVALID_MCP_PAGE");
        String filter = "r.kind=? AND mc.config_name LIKE ? ESCAPE '!'";
        String pattern =
                "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var args = new ArrayList<Object>(List.of(KIND, pattern));
        if (!sourceType.isEmpty()) {
            filter += " AND mc.source_type=?";
            args.add(sourceType);
        }
        if (!status.isEmpty()) {
            filter += " AND mc.publish_state=?";
            args.add(status);
        }
        String predicate = filter;
        return resources.db.read(
                c -> {
                    var result =
                            WorkspaceDirectory.read(
                                    c, scope, WorkspaceDirectory.Directory.MCP, predicate, args,
                                    "v.created_at DESC", page, size);
                    return directoryPage(result, page, size);
                });
    }

    JsonNode directoryPage(WorkspaceDirectory.Page result, int page, int size) throws Exception {
        var out = object().put("total", result.total()).put("page", page).put("pageSize", size);
        var items = out.putArray("items");
        for (var row : result.items()) {
            String encoded = text(row, "body_json");
            if (!Passwords.digest(encoded).equals(text(row, "content_hash")))
                throw fail(409, "MCP_WORKSPACE_HASH_MISMATCH");
            var metadata = (ObjectNode) ConfigurationStore.JSON.readTree(encoded);
            metadata.put("id", text(row, "id"))
                    .put("updatedAt", Instant.ofEpochMilli(number(row, "created_at")).toString());
            items.add(summary(metadata));
        }
        out.set("capabilities", capabilities());
        out.set("limits", limits());
        return out;
    }

    JsonNode save(Accounts.Actor a, String workspace, Long expected, JsonNode input, String key)
            throws Exception {
        if (workspace != null) RequestFields.uuid(workspace);
        return transactions.once(
                a,
                "mcp-workspace-save:" + Objects.toString(workspace, "new"),
                key,
                node(
                        Map.of(
                                "configuration",
                                input,
                                "expectedRevision",
                                expected == null ? "0" : expected.toString())),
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

    JsonNode discover(Accounts.Actor a, String workspace, JsonNode input, String key)
            throws Exception {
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
                            object().put(
                                            "configurationDigest",
                                            current.path("configurationDigest").asText())
                                    .put("observedAt", Instant.now().toString());
                    if (catalog != null) {
                        String hash = catalog.path("catalogHash").asText();
                        if (!hash.matches("[a-f0-9]{64}") || !catalog.path("tools").isArray())
                            throw fail(502, "INVALID_MCP_CATALOG");
                        evidence.put(
                                        "status",
                                        current.at("/configuration/sourceType")
                                                        .asText()
                                                        .equals("http")
                                                ? "configuration_validated"
                                                : "connected")
                                .put("catalogHash", hash);
                        b.set(
                                "catalog",
                                object().put("hash", hash)
                                        .put(
                                                "configurationDigest",
                                                current.path("configurationDigest").asText())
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

    JsonNode publish(Accounts.Actor a, String workspace, JsonNode input, String key)
            throws Exception {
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
                                    .put(
                                            "configurationDigest",
                                            current.path("configurationDigest").asText());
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
                                    prior.isObject()
                                            ? prior.path("resourceRevision").asLong()
                                            : null);
                    long version = current.path("publicationCounter").asLong() + 1;
                    var publication =
                            object().put("version", Long.toString(version))
                                    .put("resourceId", resource.path("id").asText())
                                    .put("resourceRevision", resource.path("revision").asText())
                                    .put(
                                            "configurationDigest",
                                            current.path("configurationDigest").asText())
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
        var out = object();
        for (String field :
                List.of(
                        "operationId",
                        "state",
                        "tool",
                        "configurationDigest",
                        "configurationRevision",
                        "catalogHash",
                        "startedAt",
                        "completedAt",
                        "arguments",
                        "result",
                        "errorCode",
                        "dispatchStatus"))
            if (operation.has(field)) out.set(field, operation.path(field));
        out.put(
                "outdated",
                !operation.path("configurationDigest").equals(current.path("configurationDigest")));
        return out;
    }

    static String operationId(Accounts.Actor a, String workspace, String key) {
        key(key);
        return id(
                a.tenantId() + ":" + a.spaceId() + ":" + a.userId() + ":" + workspace + ":" + key);
    }

    JsonNode operationByKey(Accounts.Actor a, String workspace, String key) throws Exception {
        return operation(a, workspace, operationId(a, workspace, key));
    }

    JsonNode operationResource(Accounts.Actor a, String workspace, String operation)
            throws Exception {
        owned(a, workspace);
        RequestFields.uuid(operation);
        return resources.db.read(
                c -> {
                    var value = resources.get(c, a, OPERATION, operation, null, false);
                    if (!value.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_OPERATION_NOT_FOUND");
                    return value;
                });
    }

    JsonNode test(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision", "tool", "arguments");
        long revision = revision(input);
        key(key);
        String tool = required(input, "tool", 80);
        if (!input.path("arguments").isObject()) throw fail(400, "INVALID_MCP_ARGUMENTS");
        bounded(input.path("arguments"), MAX_ARGUMENTS, "MCP_ARGUMENTS_TOO_LARGE");
        String operation = operationId(a, workspace, key), requestHash = digest(input);
        runtime();
        var existing =
                resources.db.read(
                        c ->
                                one(
                                        c,
                                        "SELECT id FROM studio_res_item_view WHERE id=? AND kind=?",
                                        operation,
                                        OPERATION));
        if (existing != null) {
            var prior = operationResource(a, workspace, operation);
            if (!prior.path("requestHash").asText().equals(requestHash))
                throw fail(409, "IDEMPOTENCY_CONFLICT");
            return receipt(prior, owned(a, workspace));
        }
        var fixed = expected(a, workspace, revision);
        String hash = ready(fixed);
        if (!enabled(fixed.path("configuration")).contains(tool))
            throw fail(403, "TOOL_NOT_AUTHORIZED");
        var claim =
                resources.db.tx(
                        c -> {
                            resources.writeContext(c, a);
                            var row =
                                    one(
                                            c,
                                            "SELECT id FROM studio_res_item_view WHERE id=? AND"
                                                    + " kind=?",
                                            operation,
                                            OPERATION);
                            if (row != null) {
                                var prior = resources.get(c, a, OPERATION, operation, null, false);
                                if (!prior.path("requestHash").asText().equals(requestHash))
                                    throw fail(409, "IDEMPOTENCY_CONFLICT");
                                return false;
                            }
                            var current = owned(c, a, workspace, null, true);
                            if (current.path("revision").asLong() != revision)
                                throw fail(409, "RESOURCE_VERSION_CONFLICT");
                            var b =
                                    object().put("workspaceId", workspace)
                                            .put("operationId", operation)
                                            .put("requestHash", requestHash)
                                            .put("tool", tool)
                                            .put("configurationRevision", Long.toString(revision))
                                            .put(
                                                    "configurationDigest",
                                                    fixed.path("configurationDigest").asText())
                                            .put("catalogHash", hash)
                                            .put("state", "unknown")
                                            .put("startedAt", Instant.now().toString());
                            long now = System.currentTimeMillis();
                            update(
                                    c,
                                    "INSERT INTO studio_res_item_view"
                                        + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at)"
                                        + " VALUES (?,?,?,?,?,1,FALSE,?)",
                                    operation,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    OPERATION,
                                    now);
                            String encoded = json(b);
                            resources.writeVersion(
                                    c,
                                    a.userId(),
                                    OPERATION,
                                    Jdbc.id(),
                                    operation,
                                    1,
                                    encoded,
                                    now);
                            return true;
                        });
        if (!claim) return receipt(operationResource(a, workspace, operation), owned(a, workspace));
        try {
            var result = gateway.call(a, fixed, hash, operation, tool, input.path("arguments"));
            recordResult(a, workspace, operation, result);
        } catch (ConfigurationStore.Failure error) {
            if (PREFLIGHT_REJECTIONS.contains(error.getMessage()))
                recordRejection(a, workspace, operation, error.getMessage());
            else if (!error.getMessage().equals("TOOL_RESULT_UNKNOWN") && error.status < 500)
                throw error;
        }
        return receipt(operationResource(a, workspace, operation), owned(a, workspace));
    }

    static final Set<String> PREFLIGHT_REJECTIONS =
            Set.of(
                    "HTTP_TOOL_APPROVAL_REQUIRED",
                    "MCP_GATEWAY_APPROVAL_REQUIRED",
                    "ENDPOINT_NOT_ALLOWED",
                    "TOOL_NOT_AUTHORIZED",
                    "TOOL_NOT_IN_CATALOG",
                    "INVALID_TOOL_ARGUMENTS",
                    "CATALOG_DRIFT",
                    "BINDING_VERSION_EXISTS",
                    "INVALID_CREDENTIAL_REFERENCE",
                    "CREDENTIAL_REVOKED",
                    "CREDENTIAL_UNAVAILABLE",
                    "CREDENTIAL_BINDING_CONFLICT",
                    "CREDENTIAL_CAPACITY",
                    "MCP_CREDENTIAL_REVOKED",
                    "MCP_CONNECTION_REQUIRED",
                    "INVALID_MCP_AUTHENTICATION",
                    "INVALID_MCP_SOURCE");

    void recordRejection(Accounts.Actor a, String workspace, String operation, String code)
            throws Exception {
        resources.db.tx(
                c -> {
                    var stored = resources.get(c, a, OPERATION, operation, null, true);
                    if (!stored.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_OPERATION_NOT_FOUND");
                    var b = body(stored);
                    b.put("state", "failed")
                            .put("errorCode", code)
                            .put("dispatchStatus", "not_dispatched")
                            .put("completedAt", Instant.now().toString());
                    resources.save(c, a, OPERATION, operation, b, stored.path("revision").asLong());
                    return null;
                });
    }

    void recordResult(Accounts.Actor a, String workspace, String operation, JsonNode result)
            throws Exception {
        if (!result.path("state").asText().equals("completed")) return;
        if (result.has("operationId") && !result.path("operationId").asText().equals(operation))
            throw fail(502, "MCP_OPERATION_MISMATCH");
        resources.db.tx(
                c -> {
                    var stored = resources.get(c, a, OPERATION, operation, null, true);
                    if (!stored.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_OPERATION_NOT_FOUND");
                    if (stored.path("state").asText().equals("completed")) return null;
                    var b = body(stored);
                    b.put("state", "completed")
                            .put(
                                    "completedAt",
                                    result.path("completedAt").asText(Instant.now().toString()));
                    for (String field : List.of("arguments", "result"))
                        if (result.has(field)) b.set(field, redact(result.path(field)));
                    bounded(b, MAX_EXAMPLE + MAX_ARGUMENTS + 8192, "MCP_RESULT_TOO_LARGE");
                    resources.save(c, a, OPERATION, operation, b, stored.path("revision").asLong());
                    return null;
                });
    }

    JsonNode operation(Accounts.Actor a, String workspace, String operation) throws Exception {
        var stored = operationResource(a, workspace, operation);
        if (stored.path("state").asText().equals("unknown") && gateway != null) {
            var fixed =
                    resources.db.read(
                            c ->
                                    owned(
                                            c,
                                            a,
                                            workspace,
                                            stored.path("configurationRevision").asLong(),
                                            false));
            try {
                recordResult(a, workspace, operation, gateway.audit(a, fixed, operation, "0", 1));
            } catch (ConfigurationStore.Failure unavailable) {
                if (unavailable.status != 404
                        && unavailable.status != 409
                        && unavailable.status < 500) throw unavailable;
            }
        }
        return receipt(operationResource(a, workspace, operation), owned(a, workspace));
    }

    JsonNode operations(Accounts.Actor a, String workspace, String cursor, int limit)
            throws Exception {
        if (cursor == null) cursor = "0";
        int offset;
        try {
            if (!cursor.matches("[0-9]{1,8}") || limit < 1 || limit > 50)
                throw new IllegalArgumentException();
            offset = Integer.parseInt(cursor);
        } catch (Exception invalid) {
            throw fail(400, "INVALID_MCP_PAGE");
        }
        var current = owned(a, workspace);
        int start = offset;
        return resources.db.read(
                c -> {
                    var list =
                            io.agentstudio.platform.persistence.PlatformOrm.page(
                                    c,
                                    "SELECT r.id FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.tenant_id=? AND"
                                        + " r.space_id=? AND r.owner_id=? AND r.kind=? AND"
                                        + " r.deleted=FALSE AND"
                                        + " JSON_VALUE(v.body_json,'$.workspaceId')=? ORDER BY"
                                        + " r.created_at DESC,r.id",List.of(
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId(),
                                    OPERATION,
                                    workspace),start,limit);
                    var out = object().put("nextCursor", Integer.toString(start + list.size()));
                    var items = out.putArray("items");
                    for (var row : list)
                        items.add(
                                receipt(
                                        resources.get(
                                                c, a, OPERATION, text(row, "id"), null, false),
                                        current));
                    return out;
                });
    }

    static JsonNode redact(JsonNode value) {
        if (value.isObject()) {
            var out = object();
            value.fields()
                    .forEachRemaining(
                            e -> {
                                String k =
                                        e.getKey().toLowerCase(Locale.ROOT).replaceAll("[-_]", "");
                                if (!Set.of(
                                                "authorization",
                                                "cookie",
                                                "setcookie",
                                                "password",
                                                "secret",
                                                "apikey",
                                                "accesstoken",
                                                "refreshtoken",
                                                "token",
                                                "headers",
                                                "credentials",
                                                "ciphertext")
                                        .contains(k)) out.set(e.getKey(), redact(e.getValue()));
                            });
            return out;
        }
        if (value.isArray()) {
            var out = ConfigurationStore.JSON.createArrayNode();
            for (var item : value) out.add(redact(item));
            return out;
        }
        if (value.isTextual()) {
            try {
                var parsed =
                        ConfigurationStore.JSON
                                .reader()
                                .with(
                                        com.fasterxml.jackson.databind.DeserializationFeature
                                                .FAIL_ON_TRAILING_TOKENS)
                                .readTree(value.asText());
                if (parsed != null && (parsed.isObject() || parsed.isArray()))
                    return ConfigurationStore.JSON.getNodeFactory().textNode(json(redact(parsed)));
            } catch (Exception notJson) {
                /* Plain text is already credential-scrubbed by the gateway. */
            }
        }
        return value.deepCopy();
    }

    JsonNode sample(JsonNode operation) throws Exception {
        if (!operation.path("state").asText().equals("completed")
                || !operation.path("result").isObject()
                || operation.at("/result/isError").asBoolean())
            throw fail(409, "MCP_SUCCESSFUL_RESULT_REQUIRED");
        JsonNode data;
        if (operation.path("result").has("structuredContent"))
            data = operation.at("/result/structuredContent");
        else {
            StringBuilder text = new StringBuilder();
            for (var content : operation.at("/result/content"))
                if (content.path("type").asText().equals("text"))
                    text.append(content.path("text").asText());
            try {
                data =
                        ConfigurationStore.JSON
                                .reader()
                                .with(
                                        com.fasterxml.jackson.databind.DeserializationFeature
                                                .FAIL_ON_TRAILING_TOKENS)
                                .readTree(text.toString());
                if (data == null) throw new IllegalArgumentException();
            } catch (Exception e) {
                throw fail(409, "MCP_JSON_RESULT_REQUIRED");
            }
        }
        data = redact(data);
        bounded(data, MAX_EXAMPLE, "MCP_EXAMPLE_TOO_LARGE");
        return data;
    }

    JsonNode sourceOperation(Accounts.Actor a, String workspace, JsonNode input) throws Exception {
        fields(input, "expectedRevision", "operationId");
        var fixed = expected(a, workspace, revision(input));
        var operation =
                operationResource(
                        a, workspace, RequestFields.uuid(input.path("operationId").asText()));
        if (!operation.path("configurationDigest").equals(fixed.path("configurationDigest")))
            throw fail(409, "MCP_RESULT_OUTDATED");
        sample(operation);
        return operation;
    }

    JsonNode example(Accounts.Actor a, String workspace, JsonNode input, String key)
            throws Exception {
        var cached = cached(a, "mcp-workspace-example:" + workspace, key, input);
        if (cached != null) return cached;
        var operation = sourceOperation(a, workspace, input);
        var data = sample(operation);
        return transactions.once(
                a,
                "mcp-workspace-example:" + workspace,
                key,
                input,
                c -> {
                    var current = owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != revision(input))
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var b =
                            object().put("workspaceId", workspace)
                                    .put("tool", operation.path("tool").asText())
                                    .put("operationId", operation.path("operationId").asText())
                                    .put(
                                            "configurationDigest",
                                            operation.path("configurationDigest").asText())
                                    .put(
                                            "configurationRevision",
                                            operation.path("configurationRevision").asText());
                    b.set("data", data);
                    var saved = resources.save(c, a, EXAMPLE, null, b, null);
                    var out = body(saved);
                    out.remove("workspaceId");
                    out.put("id", saved.path("id").asText())
                            .put("createdAt", saved.path("createdAt").asText());
                    return out;
                });
    }

    static JsonNode infer(JsonNode data, int depth) {
        if (depth > 20) throw fail(400, "MCP_SAMPLE_TOO_DEEP");
        var schema = object();
        if (data == null || data.isNull()) return schema;
        if (data.isObject()) {
            schema.put("type", "object");
            var properties = schema.putObject("properties");
            data.fields()
                    .forEachRemaining(
                            e -> properties.set(e.getKey(), infer(e.getValue(), depth + 1)));
        } else if (data.isArray()) {
            schema.put("type", "array");
            if (!data.isEmpty()) {
                var possibilities = new LinkedHashMap<String, JsonNode>();
                for (var item : data) {
                    var candidate = infer(item, depth + 1);
                    possibilities.put(candidate.toString(), candidate);
                }
                schema.set(
                        "items",
                        possibilities.size() == 1
                                ? possibilities.values().iterator().next()
                                : object().set("anyOf", node(possibilities.values())));
            }
        } else if (data.isBoolean()) schema.put("type", "boolean");
        else if (data.isIntegralNumber()) schema.put("type", "integer");
        else if (data.isNumber()) schema.put("type", "number");
        else schema.put("type", "string");
        return schema;
    }

    JsonNode candidate(Accounts.Actor a, String workspace, JsonNode input, String key)
            throws Exception {
        var cached = cached(a, "mcp-workspace-candidate:" + workspace, key, input);
        if (cached != null) return cached;
        var operation = sourceOperation(a, workspace, input);
        return transactions.once(
                a,
                "mcp-workspace-candidate:" + workspace,
                key,
                input,
                c -> {
                    var current = owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != revision(input))
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    String tool = operation.path("tool").asText();
                    boolean http = current.at("/configuration/sourceType").asText().equals("http");
                    var b =
                            object().put("workspaceId", workspace)
                                    .put("tool", tool)
                                    .put("operationId", operation.path("operationId").asText())
                                    .put(
                                            "configurationDigest",
                                            operation.path("configurationDigest").asText())
                                    .put("applicable", true)
                                    .put("applyMode", http ? "definition" : "supplement");
                    b.set("schema", infer(sample(operation), 0));
                    JsonNode previous = null;
                    for (var t : current.path(http ? "configuration" : "catalog").path("tools"))
                        if (t.path("name").asText().equals(tool)) previous = t.get("outputSchema");
                    b.set(
                            "existingSchema",
                            previous == null ? ConfigurationStore.JSON.nullNode() : previous);
                    b.set(
                            "warnings",
                            node(
                                    http
                                            ? List.of("仅从本次实际成功结果推断；请确认后应用。")
                                            : List.of("上游目录只读；仅可保存为平台补充Schema。")));
                    var saved = resources.save(c, a, CANDIDATE, null, b, null);
                    var out = body(saved);
                    out.remove("workspaceId");
                    out.put("id", saved.path("id").asText());
                    return out;
                });
    }

    JsonNode apply(Accounts.Actor a, String workspace, JsonNode input, String key)
            throws Exception {
        fields(input, "expectedRevision", "candidateId", "schema");
        long revision = revision(input);
        schema(input.path("schema"));
        String candidate = RequestFields.uuid(input.path("candidateId").asText());
        return transactions.once(
                a,
                "mcp-workspace-apply:" + workspace,
                key,
                input,
                c -> {
                    var current = owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != revision)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var proposed = resources.get(c, a, CANDIDATE, candidate, null, false);
                    if (!proposed.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_CANDIDATE_NOT_FOUND");
                    if (!proposed.path("configurationDigest")
                            .equals(current.path("configurationDigest")))
                        throw fail(409, "MCP_RESULT_OUTDATED");
                    var b = body(current);
                    String tool = proposed.path("tool").asText();
                    if (current.at("/configuration/sourceType").asText().equals("remote_mcp")) {
                        var supplements =
                                b.has("platformOutputSchemas")
                                        ? (ObjectNode) b.path("platformOutputSchemas")
                                        : b.putObject("platformOutputSchemas");
                        supplements.set(tool, input.path("schema").deepCopy());
                    } else {
                        for (var t : b.at("/configuration/tools"))
                            if (t.path("name").asText().equals(tool))
                                ((ObjectNode) t)
                                        .set("outputSchema", input.path("schema").deepCopy());
                        b.put("configurationDigest", digest(b.path("configuration")));
                    }
                    return detail(resources.save(c, a, KIND, workspace, b, revision));
                });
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
        var auth = parent.path("authentication");
        if (auth.isObject() && !auth.path("type").asText().equals("none")) {
            var item =
                    bindings.addObject().put("path", path).put("type", auth.path("type").asText());
            if (auth.has("headerName")) item.set("headerName", auth.path("headerName"));
            parent.remove("authentication");
        }
    }
}
