package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.util.*;

/**
 * Owner-private upstream credentials, distinct from model deployments and consumer capabilities.
 */
public final class McpWorkspaceCredentialApi {
    static final String KIND = "mcp-credential";
    final Resources resources;
    final PlatformMcpManagement gateway;

    McpWorkspaceCredentialApi(Resources resources) {
        this(resources, null);
    }

    public McpWorkspaceCredentialApi(Resources resources, PlatformMcpManagement gateway) {
        this.resources = resources;
        this.gateway = gateway;
    }

    static ObjectNode safe(JsonNode resource) {
        var out = ConfigurationStore.JSON.createObjectNode();
        for (String field : List.of("id", "name", "mask", "revoked", "createdAt", "updatedAt"))
            if (resource.has(field)) out.set(field, resource.get(field));
        out.put("mask", CredentialProtection.MASK);
        out.put("revision", resource.path("revision").asText());
        return out;
    }

    JsonNode list(Accounts.Actor actor) throws Exception {
        return resources.db.read(
                c -> {
                    var out = ConfigurationStore.JSON.createObjectNode().put("limit", 100);
                    var items = out.putArray("items");
                    var found =
                            rows(
                                    c,
                                    "SELECT r.id,r.revision,r.created_at,v.created_at AS"
                                        + " updated_at,v.body_json FROM studio_res_item_view r JOIN"
                                        + " studio_res_version_view v ON v.resource_id=r.id AND"
                                        + " v.revision=r.revision WHERE r.kind=? AND r.tenant_id=?"
                                        + " AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE"
                                        + " ORDER BY r.created_at DESC,r.id LIMIT 101",
                                    KIND,
                                    actor.tenantId(),
                                    actor.spaceId(),
                                    actor.userId());
                    for (var row : found) {
                        if (items.size() == 100) break;
                        var body =
                                (ObjectNode)
                                        ConfigurationStore.JSON.readTree(text(row, "body_json"));
                        body.put("id", text(row, "id"))
                                .put("revision", number(row, "revision"))
                                .put(
                                        "createdAt",
                                        java.time.Instant.ofEpochMilli(number(row, "created_at"))
                                                .toString())
                                .put(
                                        "updatedAt",
                                        java.time.Instant.ofEpochMilli(number(row, "updated_at"))
                                                .toString());
                        items.add(safe(body));
                    }
                    out.put("truncated", found.size() > 100);
                    return out;
                });
    }

    JsonNode save(Accounts.Actor actor, String id, Long expected, String key, JsonNode input)
            throws Exception {
        fields(input, "name", "secret");
        if (id == null && (!input.has("name") || !input.has("secret"))
                || id != null && input.isEmpty()) throw fail(400, "INVALID_MCP_CREDENTIAL");
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        if (id != null && (expected == null || expected < 1))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        String
                scope =
                        Passwords.digest(
                                actor.tenantId()
                                        + ":"
                                        + actor.spaceId()
                                        + ":mcp-credential:"
                                        + Objects.toString(id, "new")),
                digest = Passwords.digest(json(input) + ":" + expected);
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, actor);
                    var prior =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    actor.userId(),
                                    scope,
                                    key);
                    if (prior != null) {
                        if (!text(prior, "digest").equals(digest))
                            throw fail(409, "IDEMPOTENCY_CONFLICT");
                        return safe(ConfigurationStore.JSON.readTree(text(prior, "response_json")));
                    }
                    var body =
                            id == null
                                    ? ConfigurationStore.JSON.createObjectNode()
                                    : (ObjectNode) resources.get(c, actor, KIND, id, null, true);
                    if (body.path("revoked").asBoolean()) throw fail(409, "MCP_CREDENTIAL_REVOKED");
                    Resources.strip(body);
                    if (input.has("name")) body.put("name", required(input, "name", 80));
                    String secret = input.has("secret") ? secret(input, "secret", 8192) : null;
                    if (secret != null) CredentialProtection.validate(KIND, secret, key);
                    body.put("revoked", false);
                    var saved = safe(resources.saveVersion(c, actor, KIND, id, body, expected, secret));
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                + " (?,?,?,?,?)",
                            actor.userId(),
                            scope,
                            key,
                            digest,
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(saved)));
                    return saved;
                });
    }

    JsonNode revoke(Accounts.Actor actor, String id) throws Exception {
        var result =
                resources.db.tx(
                        c -> {
                            resources.writeContext(c, actor);
                            var current = resources.get(c, actor, KIND, id, null, true);
                            if (current.path("revoked").asBoolean()) return safe(current);
                            var body = (ObjectNode) current.deepCopy();
                            Resources.strip(body);
                            body.put("revoked", true);
                            return safe(
                                    resources.save(
                                            c,
                                            actor,
                                            KIND,
                                            id,
                                            body,
                                            current.path("revision").asLong()));
                        });
        if (gateway != null)
            try {
                gateway.internal(
                        "/internal/v1/credentials/revoke", node(Map.of("credentialId", id)));
            } catch (Exception failure) {
                throw fail(503, "MCP_GATEWAY_REVOCATION_PENDING");
            }
        return result;
    }

    String resolve(Accounts.Actor actor, JsonNode reference) throws Exception {
        fields(reference, "id", "revision");
        String id = RequestFields.uuid(required(reference, "id", 64));
        if (!reference.path("revision").isTextual()
                || !reference.path("revision").asText().matches("[1-9][0-9]{0,18}"))
            throw fail(400, "INVALID_CREDENTIAL_REFERENCE");
        long revision;
        try {
            revision = Long.parseLong(reference.path("revision").asText());
        } catch (Exception e) {
            throw fail(400, "INVALID_CREDENTIAL_REFERENCE");
        }
        return resources.db.read(
                c -> {
                    var current = resources.get(c, actor, KIND, id, null, false);
                    if (current.path("revoked").asBoolean())
                        throw fail(403, "MCP_CREDENTIAL_REVOKED");
                    var fixed = resources.get(c, actor, KIND, id, revision, false);
                    if (fixed.path("revoked").asBoolean())
                        throw fail(403, "MCP_CREDENTIAL_REVOKED");
                    return resources.protection.open(actor, KIND, fixed, "");
                });
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor actor) throws Exception {
        String path = x.getRequestURI().getPath();
        if (!path.equals("/api/studio/mcp-credentials")
                && !path.matches("/api/studio/mcp-credentials/[^/]+")) return null;
        if (x.getRequestURI().getRawQuery() != null) throw fail(400, "INVALID_QUERY");
        x.getResponseHeaders().set("Cache-Control", "no-store");
        String method = x.getRequestMethod(),
                key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (path.equals("/api/studio/mcp-credentials")) {
            if (method.equals("GET")) return HttpApi.ok(list(actor));
            if (method.equals("POST"))
                return new HttpApi.Result(201, save(actor, null, null, key, HttpApi.body(x)));
        } else {
            String id = RequestFields.uuid(path.substring(path.lastIndexOf('/') + 1));
            if (method.equals("PATCH"))
                return HttpApi.ok(
                        save(
                                actor,
                                id,
                                RequestFields.revision(x.getRequestHeaders().getFirst("If-Match")),
                                key,
                                HttpApi.body(x)));
            if (method.equals("DELETE")) return HttpApi.ok(revoke(actor, id));
        }
        throw fail(405, "METHOD_NOT_ALLOWED");
    }
}
