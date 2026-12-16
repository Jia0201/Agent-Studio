package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;
import static io.agentstudio.platform.transport.HttpApi.ok;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Private registration drafts. No DNS, upstream credentials, publishing or execution here. */
public final class ExternalAgentConnectionsApi {
    private static final String PATH = "/api/studio/external-agent-connections";
    private static final String KIND = "external-agent-connection";
    private static final ContractValidator CONFIG =
            new ContractValidator("external-agent-connection.v1.schema.json", "configuration");
    private final Resources resources;
    private final ResourceMutations mutations;

    public ExternalAgentConnectionsApi(Resources resources) {
        this.resources = resources;
        this.mutations = new ResourceMutations(resources);
    }

    public Result handle(HttpExchange exchange, Actor actor) throws Exception {
        String path = exchange.getRequestURI().getPath();
        if (!path.equals(PATH) && !path.startsWith(PATH + "/")) return null;
        exchange.getResponseHeaders().set("Cache-Control", "private, no-store");
        if (exchange.getRequestURI().getRawQuery() != null) throw fail(400, "QUERY_NOT_ALLOWED");
        String suffix = path.substring(PATH.length());
        String method = exchange.getRequestMethod();
        var headers = exchange.getRequestHeaders();
        if (suffix.equals("/validate")) {
            if (!method.equals("POST")) throw fail(405, "METHOD_NOT_ALLOWED");
            return ok(Map.of("valid", true, "configuration", validate(HttpApi.body(exchange)),
                    "networkTested", false));
        }
        if (suffix.isEmpty()) {
            if (method.equals("GET")) return ok(list(actor, null));
            if (method.equals("POST"))
                return new Result(201, save(actor, null, null,
                        single(headers, "Idempotency-Key"), HttpApi.body(exchange)));
        } else {
            String[] parts = suffix.substring(1).split("/", -1);
            String id = RequestFields.uuid(parts[0]);
            if (parts.length == 1) {
                if (method.equals("GET")) return ok(get(actor, id, null));
                if (method.equals("PATCH"))
                    return ok(save(actor, id, RequestFields.revision(single(headers, "If-Match")),
                            single(headers, "Idempotency-Key"), HttpApi.body(exchange)));
            }
            if (parts.length >= 2 && parts[1].equals("versions") && method.equals("GET")) {
                if (parts.length == 2) return ok(list(actor, id));
                if (parts.length == 3) return ok(get(actor, id, RequestFields.revision(parts[2])));
            }
        }
        throw fail(405, "METHOD_NOT_ALLOWED");
    }

    private static String single(Headers headers, String name) {
        var values = headers.get(name);
        return values != null && values.size() == 1 ? values.get(0) : null;
    }

    ObjectNode validate(JsonNode input) {
        if (input == null || !input.isObject()) throw fail(400, "INVALID_EXTERNAL_AGENT_CONNECTION");
        var config = (ObjectNode) input.deepCopy();
        for (var field : List.of("name", "url", "goal", "credentialAlias")) {
            if (config.path(field).isTextual()) config.put(field, config.get(field).asText().strip());
        }
        String url = config.path("url").asText("");
        resources.endpoint(url);
        var endpoint = URI.create(url);
        if (endpoint.getPort() == 0 || endpoint.getPort() > 65535
                || endpoint.getRawAuthority().endsWith(":"))
            throw fail(400, "INVALID_RESOURCE_ENDPOINT");
        if (!CONFIG.valid(config) || config.path("goal").asText().isBlank()
                || config.path("name").asText().isBlank())
            throw fail(400, "INVALID_EXTERNAL_AGENT_CONNECTION");
        // The digest must not depend on request field order or equivalent number spellings.
        var canonical = ConfigurationStore.JSON.createObjectNode();
        for (var field : List.of("name", "url", "goal", "observationMode", "credentialAlias"))
            canonical.set(field, config.get(field));
        return canonical.put("timeoutSeconds", config.get("timeoutSeconds").intValue());
    }

    private static ObjectNode draft(JsonNode resource) {
        var out = ConfigurationStore.JSON.createObjectNode();
        for (var field : List.of("id", "versionId", "createdAt", "updatedAt", "configuration"))
            out.set(field, resource.get(field));
        return out.put("revision", resource.get("revision").asLong())
                .put("contentSha256", resource.get("contentHash").asText())
                .put("configurationStatus", "draft")
                .put("configurationValidation", "valid")
                .put("connectionStatus", "not_tested")
                .put("authenticationStatus", "not_tested")
                .put("capabilitiesStatus", "not_tested")
                .put("executionEnabled", false);
    }

    JsonNode save(Actor actor, String id, Long expected, String key, JsonNode input) throws Exception {
        if (id != null && (expected == null || expected < 1))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        var config = validate(input);
        ObjectNode body = ConfigurationStore.JSON.createObjectNode().set("configuration", config);
        var request = body.deepCopy().put("expectedRevision", expected == null ? 0L : expected);
        return mutations.once(actor, KIND + ":" + Objects.toString(id, "new"),
                RequestFields.requestKey(key), request,
                c -> draft(resources.save(c, actor, KIND, id, body, expected)));
    }

    JsonNode get(Actor actor, String id, Long revision) throws Exception {
        return resources.db.read(c -> draft(resources.get(c, actor, KIND, id, revision, false)));
    }

    /** A single scoped join for heads or revisions. Jdbc batch-loads their relational values. */
    Map<String, List<JsonNode>> list(Actor actor, String id) throws Exception {
        return resources.db.read(c -> {
            String sql = """
                    SELECT r.id, r.owner_id, r.created_at, v.revision, v.id AS version_id,
                           v.body_json, v.content_hash, v.created_at AS version_time
                    FROM studio_res_item_view r JOIN studio_res_version_view v ON v.resource_id=r.id
                    WHERE r.kind=? AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?
                      AND r.deleted=FALSE
                    """;
            var args = new ArrayList<>(List.of(KIND, actor.tenantId(), actor.spaceId(), actor.userId()));
            if (id == null) {
                sql += " AND v.revision=r.revision ORDER BY r.created_at DESC,r.id";
            } else {
                sql += " AND r.id=? ORDER BY v.revision DESC";
                args.add(id);
            }
            var items = new ArrayList<JsonNode>();
            for (var row : rows(c, sql, args.toArray())) {
                var resource = (ObjectNode) Resources.listItem(KIND, row);
                items.add(draft(resource.put("contentHash", text(row, "content_hash"))));
            }
            if (id != null && items.isEmpty()) throw fail(404, "RESOURCE_NOT_FOUND");
            return Map.of("items", items);
        });
    }
}
