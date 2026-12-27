package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.Resources;
import io.agentstudio.platform.transport.HttpApi;
import io.agentstudio.platform.validation.RequestFields;

import java.sql.Connection;
import java.util.*;

/**
 * Private, versioned presentation/template documents. Sample data never creates execution evidence.
 */
public final class DesignDocumentsApi {
    public static final Map<String, String> KINDS =
            Map.of("application_template", "application-template");
    final Resources resources;
    final ConfigurationStore store;
    final ContractValidator template = new ContractValidator("legacy-application-template.schema.json");

    public DesignDocumentsApi(Resources resources, ConfigurationStore store) {
        this.resources = resources;
        this.store = store;
    }

    public HttpApi.Result handle(HttpExchange x, Accounts.Actor a) throws Exception {
        String path = x.getRequestURI().getPath().substring(4),
                method = x.getRequestMethod(),
                key = x.getRequestHeaders().getFirst("Idempotency-Key");
        if (path.equals("/studio/design-documents")) {
            if (method.equals("GET")) {
                String kind =
                        HttpApi.query(x.getRequestURI().getRawQuery())
                                .getOrDefault("kind", "mobile_home");
                return KINDS.containsKey(kind) ? HttpApi.ok(list(a, kind)) : null;
            }
            if (method.equals("POST")) {
                var doc = HttpApi.body(x);
                if (!KINDS.containsKey(doc.path("kind").asText())) {
                    x.setStreams(
                            new java.io.ByteArrayInputStream(
                                    ConfigurationStore.JSON.writeValueAsBytes(doc)),
                            null);
                    return null;
                }
                return new HttpApi.Result(201, save(a, null, null, key, doc));
            }
        }
        String[] p = path.split("/");
        if (p.length < 4 || !p[1].equals("studio") || !p[2].equals("design-documents")) return null;
        String id = RequestFields.uuid(p[3]), kind = kind(a, id);
        if (kind == null) return null;
        if (p.length == 4 && method.equals("GET")) return HttpApi.ok(get(a, id));
        if (p.length == 4 && method.equals("PATCH"))
            return HttpApi.ok(
                    save(
                            a,
                            id,
                            RequestFields.revision(x.getRequestHeaders().getFirst("If-Match")),
                            key,
                            HttpApi.body(x)));
        if (p.length == 5 && p[4].equals("versions") && method.equals("GET"))
            return HttpApi.ok(versions(a, id));
        if (p.length == 5 && p[4].equals("publish") && method.equals("POST"))
            return HttpApi.ok(publish(a, id, key, HttpApi.body(x)));
        if (p.length == 5 && p[4].equals("use-template") && method.equals("POST"))
            return new HttpApi.Result(201, useTemplate(a, id, key, HttpApi.body(x)));
        return null;
    }

    String kind(Accounts.Actor a, String id) throws Exception {
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    "SELECT kind FROM studio_res_item_view WHERE id=? AND tenant_id=?"
                                            + " AND space_id=? AND owner_id=? AND deleted=FALSE",
                                    id,
                                    a.tenantId(),
                                    a.spaceId(),
                                    a.userId());
                    String value = text(row, "kind");
                    return KINDS.containsValue(value) ? value : null;
                });
    }

    static String resourceKind(JsonNode doc) {
        String result = KINDS.get(doc.path("kind").asText());
        if (result == null) throw fail(400, "INVALID_DESIGN_DOCUMENT_KIND");
        return result;
    }

    interface Mutation {
        JsonNode run(Connection c) throws Exception;
    }

    JsonNode once(Accounts.Actor a, String scope, String key, JsonNode input, Mutation action)
            throws Exception {
        requestKey(key);
        String scopeKey = Passwords.digest(a.tenantId() + ":" + a.spaceId() + ":" + scope),
                digest = Passwords.digest(json(input));
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var old =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view"
                                            + " WHERE actor_id=? AND scope_id=? AND request_key=?",
                                    a.userId(),
                                    scopeKey,
                                    key);
                    if (old != null) {
                        if (!text(old, "digest").equals(digest))
                            throw fail(409, "IDEMPOTENCY_CONFLICT");
                        return ConfigurationStore.JSON.readTree(text(old, "response_json"));
                    }
                    var result = action.run(c);
                    update(
                            c,
                            "INSERT INTO studio_biz_request_view"
                                + " (actor_id,scope_id,request_key,digest,response_json) VALUES"
                                + " (?,?,?,?,?)",
                            a.userId(),
                            scopeKey,
                            key,
                            digest,
                            io.agentstudio.platform.persistence.Jdbc.document(c,json(result)));
                    return result;
                });
    }

    static void requestKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    static void trim(ObjectNode body, String... fields) {
        for (String field : fields)
            if (body.path(field).isTextual()) body.put(field, body.path(field).asText().trim());
    }

    public JsonNode validate(JsonNode input) {
        if (!input.isObject()) throw fail(400, "INVALID_DESIGN_DOCUMENT");
        var doc = (ObjectNode) input.deepCopy();
        trim(doc, "name", "goal");
        resourceKind(doc);
        for (var member : doc.at("/definition/members"))
            if (member.isObject()) trim((ObjectNode) member, "name", "role");
        if (!template.valid(doc)) throw fail(400, "INVALID_APPLICATION_TEMPLATE");
        var definition = doc.path("definition");
        boolean single = definition.path("kind").asText().equals("single");
        if (single != definition.path("templateKey").asText().equals("single")
                || single && definition.path("members").size() != 1)
            throw fail(400, "INVALID_TEAM_MODE");
        if (definition.at("/icon/kind").asText().equals("upload"))
            throw fail(400, "TEMPLATE_PRIVATE_BINDING");
        Set<String> keys = new HashSet<>();
        for (var m : definition.path("members"))
            if (!keys.add(m.path("key").asText())) throw fail(400, "DUPLICATE_MEMBER_KEY");
        int index = 0;
        for (var m : definition.path("members")) {
            if (m.hasNonNull("deploymentId") || m.at("/icon/kind").asText().equals("upload"))
                throw fail(400, "TEMPLATE_PRIVATE_BINDING");
            for (String field :
                    List.of(
                            "skillVersionIds",
                            "mcpConnectionIds",
                            "customToolVersionIds",
                            "memoryResourceIds",
                            "toolIds"))
                if (!m.path(field).isMissingNode() && !m.path(field).isEmpty())
                    throw fail(400, "TEMPLATE_PRIVATE_BINDING");
            if (m.path("parameterSettings").has("system"))
                throw fail(400, "MEMBER_SYSTEM_PROMPT_ONLY");
            if (m.has("contextPolicy")
                    && m.at("/contextPolicy/reserveRatio").asDouble()
                            >= m.at("/contextPolicy/triggerRatio").asDouble())
                throw fail(400, "INVALID_CONTEXT_POLICY");
            var targets = new HashSet<String>();
            for (var target : m.path("allowTargets"))
                if (!targets.add(target.asText())
                        || target.asText().equals(m.path("key").asText())
                        || !keys.contains(target.asText()))
                    throw fail(400, "INVALID_DELEGATION_TARGET");
            if (!targets.isEmpty()
                    && (!definition.path("templateKey").asText().equals("supervisor")
                            || index != 0)) throw fail(400, "INVALID_DELEGATION_OWNER");
            index++;
        }
        return doc;
    }

    public ObjectNode record(JsonNode resource) {
        var out = ConfigurationStore.JSON.createObjectNode();
        for (String field :
                List.of("id", "revision", "versionId", "document", "publishedVersionId"))
            if (resource.has(field)) out.set(field, resource.get(field));
        if (!out.has("publishedVersionId")) out.putNull("publishedVersionId");
        out.put("resourceId", resource.path("id").asText())
                .put(
                        "createdAt",
                        resource.path("updatedAt").asText(resource.path("createdAt").asText()));
        return out;
    }

    JsonNode current(Connection c, Accounts.Actor a, String id, boolean lock) throws Exception {
        var r =
                one(
                        c,
                        "SELECT kind FROM studio_res_item_view WHERE id=? AND tenant_id=? AND"
                                + " space_id=? AND owner_id=? AND deleted=FALSE",
                        id,
                        a.tenantId(),
                        a.spaceId(),
                        a.userId());
        String kind = text(r, "kind");
        if (!KINDS.containsValue(kind)) throw fail(404, "DESIGN_DOCUMENT_NOT_FOUND");
        return resources.get(c, a, kind, id, null, lock);
    }

    JsonNode get(Accounts.Actor a, String id) throws Exception {
        return resources.db.read(c -> record(current(c, a, id, false)));
    }

    Object list(Accounts.Actor a, String kind) throws Exception {
        String resource = KINDS.get(kind);
        if (resource == null) throw fail(400, "INVALID_DESIGN_DOCUMENT_KIND");
        var items = new ArrayList<JsonNode>();
        for (var value : resources.list(a, resource)) items.add(record(value));
        return Map.of("items", items);
    }

    Object versions(Accounts.Actor a, String id) throws Exception {
        return resources.db.read(
                c -> {
                    var current = current(c, a, id, false);
                    var items = new ArrayList<JsonNode>();
                    for (var row :
                            rows(
                                    c,
                                    "SELECT id,revision,body_json,created_at FROM"
                                        + " studio_res_version_view WHERE resource_id=? ORDER BY"
                                        + " revision DESC",
                                    id)) {
                        var doc =
                                (ObjectNode)
                                        ConfigurationStore.JSON.readTree(text(row, "body_json"));
                        doc.put("id", text(row, "id"))
                                .put("resourceId", id)
                                .put("versionId", text(row, "id"))
                                .put("revision", number(row, "revision"))
                                .put(
                                        "createdAt",
                                        java.time.Instant.ofEpochMilli(number(row, "created_at"))
                                                .toString());
                        doc.set(
                                "publishedVersionId",
                                current.path("publishedVersionId").isMissingNode()
                                        ? com.fasterxml.jackson.databind.node.NullNode.instance
                                        : current.path("publishedVersionId"));
                        items.add(doc);
                    }
                    return Map.of("items", items);
                });
    }

    public JsonNode save(Accounts.Actor a, String id, Long revision, String key, JsonNode input)
            throws Exception {
        var doc = validate(input);
        String kind = resourceKind(doc);
        if (id != null && (revision == null || revision < 1))
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        return once(
                a,
                "design-save:" + Objects.toString(id, "new"),
                key,
                node(Map.of("expectedRevision", revision == null ? 0 : revision, "document", doc)),
                c -> {
                    JsonNode previous = id == null ? null : current(c, a, id, true);
                    if (previous != null && !resourceKind(previous.path("document")).equals(kind))
                        throw fail(409, "DESIGN_DOCUMENT_KIND_IMMUTABLE");
                    var body =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("name", doc.path("name").asText())
                                    .put("description", doc.path("description").asText());
                    body.set("document", doc);
                    body.set(
                            "publishedVersionId",
                            previous == null || previous.path("publishedVersionId").isMissingNode()
                                    ? com.fasterxml.jackson.databind.node.NullNode.instance
                                    : previous.path("publishedVersionId"));
                    return record(resources.save(c, a, kind, id, body, revision));
                });
    }

    public JsonNode publish(Accounts.Actor a, String id, String key, JsonNode input)
            throws Exception {
        fields(input, "versionId", "expectedRevision");
        String version = RequestFields.uuid(required(input, "versionId", 64));
        if (!input.path("expectedRevision").isIntegralNumber()
                || input.path("expectedRevision").asLong() < 1)
            throw fail(400, "EXPECTED_REVISION_REQUIRED");
        return once(
                a,
                "design-publish:" + id,
                key,
                input,
                c -> {
                    var current = current(c, a, id, true);
                    if (current.path("revision").asLong()
                            != input.path("expectedRevision").asLong())
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    throw fail(400, "DOCUMENT_PUBLICATION_NOT_SUPPORTED");
                });
    }

    JsonNode useTemplate(Accounts.Actor a, String id, String requestKey, JsonNode input)
            throws Exception {
        requestKey(requestKey);
        fields(input, "versionId", "name");
        String version = RequestFields.uuid(required(input, "versionId", 64)),
                name = required(input, "name", 80);
        var saved =
                resources.db.read(
                        c -> {
                            var current = current(c, a, id, false);
                            if (!current.at("/document/kind")
                                    .asText()
                                    .equals("application_template"))
                                throw fail(404, "TEMPLATE_NOT_FOUND");
                            var row =
                                    one(
                                            c,
                                            "SELECT revision FROM studio_res_version_view WHERE"
                                                    + " resource_id=? AND id=?",
                                            id,
                                            version);
                            if (row == null) throw fail(404, "DESIGN_DOCUMENT_VERSION_NOT_FOUND");
                            return resources.get(
                                    c,
                                    a,
                                    "application-template",
                                    id,
                                    number(row, "revision"),
                                    false);
                        });
        var doc = validate(saved.path("document"));
        var detached = (ObjectNode) doc.path("definition").deepCopy();
        if (detached.at("/icon/kind").asText().equals("upload")) detached.remove("icon");
        for (var m : detached.path("members")) {
            var member = (ObjectNode) m;
            member.putNull("deploymentId");
            for (String field :
                    List.of("skillVersionIds", "mcpConnectionIds", "customToolVersionIds", "memoryResourceIds", "toolIds"))
                member.putArray(field);
            member.put("memoryWrite", "off").putObject("parameterSettings");
            if (member.at("/icon/kind").asText().equals("upload")) member.remove("icon");
        }
        if (detached.path("kind").asText().equals("single"))
            ((ObjectNode) detached.path("members").get(0)).put("name", name);
        String key = ConfigurationStore.hash("use-template:" + id + ":" + requestKey);
        var canonical =
                new LegacyDefinitions(resources)
                        .canonical(
                                a,
                                name,
                                doc.path("goal").asText(),
                                detached,
                                RequestFields.versionId(a, key, input));
        var created = store.save(a.principal(), null, null, key, canonical);
        return node(Map.of("applicationId", created.path("id").asText()));
    }
}
