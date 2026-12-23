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
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.transport.HttpApi.Result;
import io.agentstudio.platform.validation.DirectoryPageSize;
import io.agentstudio.platform.validation.RequestFields;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
        String suffix = path.substring(PATH.length());
        String method = exchange.getRequestMethod();
        String query = exchange.getRequestURI().getRawQuery();
        if (query != null) {
            if (suffix.isEmpty() && method.equals("GET")) return ok(page(actor, query));
            throw fail(400, "QUERY_NOT_ALLOWED");
        }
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

    private static final String SELECT = """
            SELECT r.id, r.owner_id, r.created_at, v.revision, v.id AS version_id,
                   v.body_json, v.content_hash, v.created_at AS version_time
            """;
    private static final String FROM = """
            FROM studio_res_item_view r JOIN studio_res_version_view v ON v.resource_id=r.id
            """;
    private static final String SCOPE = """
            WHERE r.kind=? AND r.tenant_id=? AND r.space_id=? AND r.owner_id=? AND r.deleted=FALSE
            """;

    private static List<String> scope(Actor actor) {
        return new ArrayList<>(List.of(KIND, actor.tenantId(), actor.spaceId(), actor.userId()));
    }

    private static List<JsonNode> drafts(List<Map<String, Object>> rows) throws Exception {
        var items = new ArrayList<JsonNode>();
        for (var row : rows) {
            var resource = (ObjectNode) Resources.listItem(KIND, row);
            items.add(draft(resource.put("contentHash", text(row, "content_hash"))));
        }
        return items;
    }

    record Page(List<JsonNode> items, long total, int page, int pageSize) {}

    private static int positive(String value, int max) {
        if (!value.matches("[1-9][0-9]{0,5}") || Integer.parseInt(value) > max)
            throw fail(400, "INVALID_CONNECTION_PAGE");
        return Integer.parseInt(value);
    }

    Page page(Actor actor, String rawQuery) throws Exception {
        Map<String, String> q;
        try {
            q = HttpApi.query(rawQuery);
        } catch (ConfigurationStore.Failure | IllegalArgumentException invalid) {
            throw fail(400, "INVALID_CONNECTION_QUERY");
        }
        String sort = q.getOrDefault("sort", "updated");
        String search = q.getOrDefault("search", "");
        if ((!q.containsKey("page") && !q.containsKey("pageSize"))
                || !Set.of("page", "pageSize", "search", "sort").containsAll(q.keySet())
                || !Set.of("updated", "name").contains(sort)
                || search.codePointCount(0, search.length()) > 120)
            throw fail(400, "INVALID_CONNECTION_QUERY");
        int page = positive(q.getOrDefault("page", "1"), 100000);
        int size = positive(q.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT), DirectoryPageSize.MAX);
        String term = search.strip().toLowerCase(Locale.ROOT);
        return resources.db.read(c -> {
            var args = scope(actor);
            String from = FROM;
            if (sort.equals("name") || !term.isEmpty())
                from += """
                        JOIN studio_value_node cfg ON cfg.parent_id=v.body_json AND cfg.field_name='configuration'
                        JOIN studio_value_node nm ON nm.parent_id=cfg.id AND nm.field_name='name'
                        """;
            if (!term.isEmpty())
                from += "JOIN studio_value_node g ON g.parent_id=cfg.id AND g.field_name='goal' ";
            from += SCOPE + " AND v.revision=r.revision";
            if (!term.isEmpty()) {
                from += " AND (LOCATE(?,LOWER(nm.value_text))>0 OR LOCATE(?,LOWER(g.value_text))>0)";
                args.add(term);
                args.add(term);
            }
            String order = sort.equals("name") ? "LOWER(nm.value_text),r.id" : "v.created_at DESC,r.id";
            var records = PlatformOrm.page(c, SELECT + ",COUNT(*) OVER () AS total " + from
                    + " ORDER BY " + order, args, (long) (page - 1) * size, size);
            long total = records.isEmpty() ? 0 : number(records.get(0), "total");
            if (records.isEmpty() && page > 1)
                total = number(rows(c, "SELECT COUNT(*) AS total " + from, args.toArray()).get(0), "total");
            return new Page(drafts(records), total, page, size);
        });
    }

    /** A single scoped join for heads or revisions. Jdbc batch-loads their relational values. */
    Map<String, List<JsonNode>> list(Actor actor, String id) throws Exception {
        return resources.db.read(c -> {
            String sql = SELECT + FROM + SCOPE;
            var args = scope(actor);
            if (id == null) {
                sql += " AND v.revision=r.revision ORDER BY r.created_at DESC,r.id";
            } else {
                sql += " AND r.id=? ORDER BY v.revision DESC";
                args.add(id);
            }
            var items = drafts(rows(c, sql, args.toArray()));
            if (id != null && items.isEmpty()) throw fail(404, "RESOURCE_NOT_FOUND");
            return Map.of("items", items);
        });
    }
}
