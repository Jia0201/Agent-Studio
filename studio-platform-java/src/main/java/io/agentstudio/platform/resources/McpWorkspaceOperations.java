package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.validation.RequestFields;

import java.time.Instant;
import java.util.*;

/** Manages MCP workspace tool test calls, operation receipts, examples and schema candidates. */
final class McpWorkspaceOperations {
    static final Set<String> PREFLIGHT_REJECTIONS =
            Set.of(
                    "HTTP_TOOL_APPROVAL_REQUIRED",
                    "MCP_GATEWAY_APPROVAL_REQUIRED",
                    "MCP_RATE_LIMITED",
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

    private final McpWorkspace owner;
    private final Resources resources;
    private final ResourceMutations transactions;

    McpWorkspaceOperations(McpWorkspace owner, Resources resources, ResourceMutations transactions) {
        this.owner = owner;
        this.resources = resources;
        this.transactions = transactions;
    }

    static ObjectNode receipt(JsonNode operation, JsonNode current) {
        var out = McpWorkspace.object();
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
        McpWorkspace.key(key);
        return McpWorkspace.id(
                a.tenantId() + ":" + a.spaceId() + ":" + a.userId() + ":" + workspace + ":" + key);
    }

    JsonNode operationByKey(Accounts.Actor a, String workspace, String key) throws Exception {
        return operation(a, workspace, operationId(a, workspace, key));
    }

    JsonNode operationResource(Accounts.Actor a, String workspace, String operation) throws Exception {
        RequestFields.uuid(operation);
        return resources.db.read(
                c -> {
                    owner.owned(c, a, workspace, null, false);
                    var value = resources.get(c, a, McpWorkspace.OPERATION, operation, null, false);
                    if (!value.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_OPERATION_NOT_FOUND");
                    return value;
                });
    }

    JsonNode test(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision", "tool", "arguments");
        long revision = McpWorkspace.revision(input);
        McpWorkspace.key(key);
        String tool = required(input, "tool", 80);
        if (!input.path("arguments").isObject()) throw fail(400, "INVALID_MCP_ARGUMENTS");
        McpWorkspace.bounded(input.path("arguments"), McpWorkspace.MAX_ARGUMENTS, "MCP_ARGUMENTS_TOO_LARGE");
        String operation = operationId(a, workspace, key), requestHash = McpWorkspace.digest(input);
        owner.runtime();
        var precheck =
                resources.db.read(
                        c -> {
                            var ws = owner.owned(c, a, workspace, null, false);
                            var row =
                                    one(
                                            c,
                                            "SELECT id FROM studio_res_item_view WHERE id=? AND kind=?",
                                            operation,
                                            McpWorkspace.OPERATION);
                            if (row != null) {
                                var prior = resources.get(c, a, McpWorkspace.OPERATION, operation, null, false);
                                if (!prior.path("workspaceId").asText().equals(workspace))
                                    throw fail(404, "MCP_OPERATION_NOT_FOUND");
                                if (!prior.path("requestHash").asText().equals(requestHash))
                                    throw fail(409, "IDEMPOTENCY_CONFLICT");
                                return receipt(prior, ws);
                            }
                            return ws;
                        });
        if (precheck.has("operationId")) return precheck;
        var fixed = precheck;
        if (fixed.path("revision").asLong() != revision)
            throw fail(409, "RESOURCE_VERSION_CONFLICT");
        String hash = owner.ready(fixed);
        if (!McpWorkspace.enabled(fixed.path("configuration")).contains(tool))
            throw fail(403, "TOOL_NOT_AUTHORIZED");
        record ClaimOutcome(boolean claimed, JsonNode workspace, JsonNode existingOperation) {}
        var outcome =
                resources.db.tx(
                        c -> {
                            resources.writeContext(c, a);
                            var row =
                                    one(
                                            c,
                                            "SELECT id FROM studio_res_item_view WHERE id=? AND kind=?",
                                            operation,
                                            McpWorkspace.OPERATION);
                            if (row != null) {
                                var prior = resources.get(c, a, McpWorkspace.OPERATION, operation, null, false);
                                if (!prior.path("requestHash").asText().equals(requestHash))
                                    throw fail(409, "IDEMPOTENCY_CONFLICT");
                                var ws = owner.ownedVerified(c, a, workspace, null, false);
                                return new ClaimOutcome(false, ws, prior);
                            }
                            var current = owner.ownedVerified(c, a, workspace, null, true);
                            if (current.path("revision").asLong() != revision)
                                throw fail(409, "RESOURCE_VERSION_CONFLICT");
                            var b =
                                    McpWorkspace.object()
                                            .put("workspaceId", workspace)
                                            .put("operationId", operation)
                                            .put("requestHash", requestHash)
                                            .put("tool", tool)
                                            .put("configurationRevision", Long.toString(revision))
                                            .put("configurationDigest", fixed.path("configurationDigest").asText())
                                            .put("catalogHash", hash)
                                            .put("state", "unknown")
                                            .put("startedAt", Instant.now().toString());
                            long now = System.currentTimeMillis();
                            update(
                                    c,
                                    "INSERT INTO studio_res_item_view"
                                        + " (id,tenant_id,space_id,owner_id,kind,revision,deleted,created_at)"
                                        + " VALUES (?,?,?,?,?,1,FALSE,?)",
                                    operation, a.tenantId(), a.spaceId(), a.userId(), McpWorkspace.OPERATION, now);
                            resources.writeVersion(
                                    c, a.userId(), McpWorkspace.OPERATION, Jdbc.id(), operation, 1, json(b), now);
                            return new ClaimOutcome(true, current, b);
                        });
        if (!outcome.claimed()) return receipt(outcome.existingOperation(), outcome.workspace());
        JsonNode latestOperation = outcome.existingOperation();
        try {
            var result = owner.gateway.call(a, fixed, hash, operation, tool, input.path("arguments"));
            JsonNode saved = recordResult(a, workspace, operation, result);
            if (saved != null) latestOperation = saved;
        } catch (ConfigurationStore.Failure error) {
            if (PREFLIGHT_REJECTIONS.contains(error.getMessage()))
                latestOperation = recordRejection(a, workspace, operation, error.getMessage());
            else if (!error.getMessage().equals("TOOL_RESULT_UNKNOWN") && error.status < 500)
                throw error;
        }
        return receipt(latestOperation, outcome.workspace());
    }

    JsonNode recordRejection(Accounts.Actor a, String workspace, String operation, String code) throws Exception {
        return resources.db.tx(
                c -> {
                    var stored = resources.get(c, a, McpWorkspace.OPERATION, operation, null, true);
                    if (!stored.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_OPERATION_NOT_FOUND");
                    var b = McpWorkspace.body(stored);
                    b.put("state", "failed")
                            .put("errorCode", code)
                            .put("dispatchStatus", "not_dispatched")
                            .put("completedAt", Instant.now().toString());
                    return resources.save(c, a, McpWorkspace.OPERATION, operation, b, stored.path("revision").asLong());
                });
    }

    JsonNode recordResult(Accounts.Actor a, String workspace, String operation, JsonNode result) throws Exception {
        if (!result.path("state").asText().equals("completed")) return null;
        if (result.has("operationId") && !result.path("operationId").asText().equals(operation))
            throw fail(502, "MCP_OPERATION_MISMATCH");
        return resources.db.tx(
                c -> {
                    var stored = resources.get(c, a, McpWorkspace.OPERATION, operation, null, true);
                    if (!stored.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_OPERATION_NOT_FOUND");
                    if (stored.path("state").asText().equals("completed")) return stored;
                    var b = McpWorkspace.body(stored);
                    b.put("state", "completed")
                            .put("completedAt", result.path("completedAt").asText(Instant.now().toString()));
                    for (String field : List.of("arguments", "result"))
                        if (result.has(field)) b.set(field, McpWorkspaceValidator.redact(result.path(field)));
                    McpWorkspace.bounded(b, McpWorkspace.MAX_EXAMPLE + McpWorkspace.MAX_ARGUMENTS + 8192,
                            "MCP_RESULT_TOO_LARGE");
                    return resources.save(c, a, McpWorkspace.OPERATION, operation, b, stored.path("revision").asLong());
                });
    }

    JsonNode operation(Accounts.Actor a, String workspace, String operation) throws Exception {
        RequestFields.uuid(operation);
        record Loaded(JsonNode workspaceNode, JsonNode opNode) {}
        var loaded =
                resources.db.read(
                        c -> {
                            var ws = owner.owned(c, a, workspace, null, false);
                            var value = resources.get(c, a, McpWorkspace.OPERATION, operation, null, false);
                            if (!value.path("workspaceId").asText().equals(workspace))
                                throw fail(404, "MCP_OPERATION_NOT_FOUND");
                            return new Loaded(ws, value);
                        });
        JsonNode currentOp = loaded.opNode();
        if (currentOp.path("state").asText().equals("unknown") && owner.gateway != null) {
            long configRev = currentOp.path("configurationRevision").asLong();
            var fixed =
                    resources.db.read(
                            c -> owner.owned(c, a, workspace, configRev, false));
            try {
                JsonNode updated = recordResult(a, workspace, operation, owner.gateway.audit(a, fixed, operation, "0", 1));
                if (updated != null) currentOp = updated;
            } catch (ConfigurationStore.Failure unavailable) {
                if (unavailable.status != 404
                        && unavailable.status != 409
                        && unavailable.status < 500) throw unavailable;
            }
        }
        return receipt(currentOp, loaded.workspaceNode());
    }

    JsonNode operations(Accounts.Actor a, String workspace, String cursor, int limit) throws Exception {
        if (cursor == null) cursor = "0";
        int offset;
        try {
            if (!cursor.matches("[0-9]{1,8}") || limit < 1 || limit > 50)
                throw new IllegalArgumentException();
            offset = Integer.parseInt(cursor);
        } catch (Exception invalid) {
            throw fail(400, "INVALID_MCP_PAGE");
        }
        int start = offset;
        return resources.db.read(
                c -> {
                    var current = owner.owned(c, a, workspace, null, false);
                    var list =
                            PlatformOrm.page(
                                    c,
                                    "SELECT r.id FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.tenant_id=? AND"
                                        + " r.space_id=? AND r.owner_id=? AND r.kind=? AND"
                                        + " r.deleted=FALSE AND"
                                        + " JSON_VALUE(v.body_json,'$.workspaceId')=? ORDER BY"
                                        + " r.created_at DESC,r.id",
                                    List.of(a.tenantId(), a.spaceId(), a.userId(), McpWorkspace.OPERATION, workspace),
                                    start,
                                    limit);
                    var out = McpWorkspace.object().put("nextCursor", Integer.toString(start + list.size()));
                    var items = out.putArray("items");
                    if (!list.isEmpty()) {
                        var keys = new LinkedHashSet<Resources.ResourceKey>();
                        for (var row : list) keys.add(new Resources.ResourceKey(McpWorkspace.OPERATION, text(row, "id")));
                        var batch = resources.currentOwned(c, a, keys);
                        for (var row : list) {
                            var op = batch.get(new Resources.ResourceKey(McpWorkspace.OPERATION, text(row, "id")));
                            if (op == null) throw fail(404, "RESOURCE_NOT_FOUND");
                            items.add(receipt(op, current));
                        }
                    }
                    return out;
                });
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
                                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                                .readTree(text.toString());
                if (data == null) throw new IllegalArgumentException();
            } catch (Exception e) {
                throw fail(409, "MCP_JSON_RESULT_REQUIRED");
            }
        }
        data = McpWorkspaceValidator.redact(data);
        McpWorkspace.bounded(data, McpWorkspace.MAX_EXAMPLE, "MCP_EXAMPLE_TOO_LARGE");
        return data;
    }

    JsonNode sourceOperation(Accounts.Actor a, String workspace, JsonNode input) throws Exception {
        fields(input, "expectedRevision", "operationId");
        var fixed = owner.expected(a, workspace, McpWorkspace.revision(input));
        var operation = operationResource(a, workspace, RequestFields.uuid(input.path("operationId").asText()));
        if (!operation.path("configurationDigest").equals(fixed.path("configurationDigest")))
            throw fail(409, "MCP_RESULT_OUTDATED");
        sample(operation);
        return operation;
    }

    JsonNode example(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        var cached = owner.cached(a, "mcp-workspace-example:" + workspace, key, input);
        if (cached != null) return cached;
        var operation = sourceOperation(a, workspace, input);
        var data = sample(operation);
        return transactions.once(
                a,
                "mcp-workspace-example:" + workspace,
                key,
                input,
                c -> {
                    var current = owner.owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != McpWorkspace.revision(input))
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var b =
                            McpWorkspace.object()
                                    .put("workspaceId", workspace)
                                    .put("tool", operation.path("tool").asText())
                                    .put("operationId", operation.path("operationId").asText())
                                    .put("configurationDigest", operation.path("configurationDigest").asText())
                                    .put("configurationRevision", operation.path("configurationRevision").asText());
                    b.set("data", data);
                    var saved = resources.save(c, a, McpWorkspace.EXAMPLE, null, b, null);
                    var out = McpWorkspace.body(saved);
                    out.remove("workspaceId");
                    out.put("id", saved.path("id").asText())
                            .put("createdAt", saved.path("createdAt").asText());
                    return out;
                });
    }

    JsonNode candidate(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        var cached = owner.cached(a, "mcp-workspace-candidate:" + workspace, key, input);
        if (cached != null) return cached;
        var operation = sourceOperation(a, workspace, input);
        return transactions.once(
                a,
                "mcp-workspace-candidate:" + workspace,
                key,
                input,
                c -> {
                    var current = owner.owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != McpWorkspace.revision(input))
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    String tool = operation.path("tool").asText();
                    boolean http = current.at("/configuration/sourceType").asText().equals("http");
                    var b =
                            McpWorkspace.object()
                                    .put("workspaceId", workspace)
                                    .put("tool", tool)
                                    .put("operationId", operation.path("operationId").asText())
                                    .put("configurationDigest", operation.path("configurationDigest").asText())
                                    .put("applicable", true)
                                    .put("applyMode", http ? "definition" : "supplement");
                    b.set("schema", McpWorkspaceValidator.infer(sample(operation), 0));
                    JsonNode previous = null;
                    for (var t : current.path(http ? "configuration" : "catalog").path("tools"))
                        if (t.path("name").asText().equals(tool)) previous = t.get("outputSchema");
                    b.set("existingSchema", previous == null ? ConfigurationStore.JSON.nullNode() : previous);
                    b.set(
                            "warnings",
                            node(
                                    http
                                            ? List.of("仅从本次实际成功结果推断；请确认后应用。")
                                            : List.of("上游目录只读；仅可保存为平台补充Schema。")));
                    var saved = resources.save(c, a, McpWorkspace.CANDIDATE, null, b, null);
                    var out = McpWorkspace.body(saved);
                    out.remove("workspaceId");
                    out.put("id", saved.path("id").asText());
                    return out;
                });
    }

    JsonNode apply(Accounts.Actor a, String workspace, JsonNode input, String key) throws Exception {
        fields(input, "expectedRevision", "candidateId", "schema");
        long revision = McpWorkspace.revision(input);
        McpWorkspaceValidator.schema(input.path("schema"));
        String candidate = RequestFields.uuid(input.path("candidateId").asText());
        return transactions.once(
                a,
                "mcp-workspace-apply:" + workspace,
                key,
                input,
                c -> {
                    var current = owner.owned(c, a, workspace, null, true);
                    if (current.path("revision").asLong() != revision)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var proposed = resources.get(c, a, McpWorkspace.CANDIDATE, candidate, null, false);
                    if (!proposed.path("workspaceId").asText().equals(workspace))
                        throw fail(404, "MCP_CANDIDATE_NOT_FOUND");
                    if (!proposed.path("configurationDigest").equals(current.path("configurationDigest")))
                        throw fail(409, "MCP_RESULT_OUTDATED");
                    var b = McpWorkspace.body(current);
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
                                ((ObjectNode) t).set("outputSchema", input.path("schema").deepCopy());
                        b.put("configurationDigest", McpWorkspace.digest(b.path("configuration")));
                    }
                    return owner.detail(resources.save(c, a, McpWorkspace.KIND, workspace, b, revision));
                });
    }
}
