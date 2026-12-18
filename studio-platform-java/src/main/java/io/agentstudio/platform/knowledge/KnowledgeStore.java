package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.knowledge.engine.KnowledgeEngine;
import io.agentstudio.platform.resources.ResourceMutations;
import io.agentstudio.platform.resources.Resources;

import java.sql.Connection;
import java.util.*;

/**
 * Immutable library configuration and versioned documents use the existing resource transaction. A
 * document is discoverable only through the current version's relation to an authorized base.
 */
final class KnowledgeStore {
    static final String BASE = "knowledge-base", DOC = "knowledge-document";
    final Resources resources;
    final ResourceMutations mutations;

    KnowledgeStore(Resources resources) {
        this.resources = resources;
        mutations = new ResourceMutations(resources);
    }

    Actor actor(WorkspacePrincipal principal) throws Exception {
        return resources.db.read(
                c -> {
                    var row =
                            one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                                    principal.userId(),
                                    principal.workspaceId(),
                                    principal.tenantId());
                    if (row == null) throw fail(403, "WORKSPACE_FORBIDDEN");
                    return Accounts.actor(row, "");
                });
    }

    private static final String BASE_HEADS =
            """
            SELECT b.id,b.tenant_id,b.space_id,b.owner_id,b.revision,v.body_json,v.created_at
              FROM studio_res_item_view b JOIN studio_res_version_view v
                ON v.resource_id=b.id AND v.revision=b.revision
             WHERE b.kind='knowledge-base' AND b.deleted=FALSE
            """;
    private static final String BASE_ROWS = BASE_HEADS + " AND b.tenant_id=?";
    private static final String FILE_HEADS =
            """
SELECT d.id,d.tenant_id,d.space_id,d.revision,v.body_json,v.created_at,v.id AS version_id,dep.target_id
  FROM studio_res_item_view d JOIN studio_res_version_view v
    ON v.resource_id=d.id AND v.revision=d.revision
  JOIN studio_res_dependency dep ON dep.version_id=v.id AND dep.relation_code='baseId'
 WHERE d.kind='knowledge-document' AND d.deleted=FALSE
""";
    private static final String FILE_ROWS =
            FILE_HEADS + " AND d.tenant_id=? AND d.space_id=? AND dep.target_id=?";

    record Base(
            String id,
            String space,
            String owner,
            String revision,
            long createdAt,
            JsonNode config) {
        boolean manages(Actor actor) {
            return space.equals(actor.spaceId())
                    && (owner.equals(actor.userId()) || "admin".equals(actor.role()));
        }

        ObjectNode view(Actor actor, long count, long updated) {
            var result =
                    JSON.createObjectNode()
                            .put("id", id)
                            .put("revision", revision)
                            .put("name", config.path("name").asText())
                            .put("description", config.path("description").asText())
                            .put("visibility", "tenant")
                            .put("canManage", manages(actor))
                            .put("documentCount", count)
                            .put("updatedAt", Math.max(createdAt, updated));
            return result;
        }
    }

    record Doc(String id, String revision, String version, long timestamp, JsonNode data) {
        ObjectNode view() {
            var node =
                    JSON.createObjectNode()
                            .put("id", id)
                            .put("revision", revision)
                            .put("updatedAt", timestamp);
            for (String field : List.of("folder", "name", "size", "chunkCount"))
                node.set(field, data.get(field));
            return node;
        }
    }

    record Snapshot(Base base, List<Doc> files) {
        Doc doc(String id) {
            return files.stream()
                    .filter(d -> d.id().equals(id))
                    .findFirst()
                    .orElseThrow(() -> fail(404, "KNOWLEDGE_DOCUMENT_NOT_FOUND"));
        }

        ObjectNode view(Actor actor) {
            var result = JSON.createObjectNode();
            result.set(
                    "base",
                    base.view(
                            actor,
                            files.size(),
                            files.stream().mapToLong(Doc::timestamp).max().orElse(0)));
            var list = result.putArray("documents");
            files.forEach(d -> list.add(d.view()));
            return result;
        }
    }

    private static Base readBase(Map<String, Object> row) throws Exception {
        if (row == null) return null;
        var config = JSON.readTree(text(row, "body_json"));
        String owner = text(row, "owner_id");
        return new Base(
                text(row, "id"),
                text(row, "space_id"),
                owner,
                Long.toString(number(row, "revision")),
                number(row, "created_at"),
                config);
    }

    private ArrayNode list(Connection c, Actor actor, boolean summary) throws Exception {
        WorkspaceScope.access(c, actor);
        var result = JSON.createArrayNode();
        var counts = new HashMap<String, Map<String, Object>>();
        if (summary) {
            for (var stat :
                    rows(
                            c,
                            """
SELECT dep.target_id,d.space_id,COUNT(*) AS total,MAX(v.created_at) AS latest
  FROM studio_res_item_view d JOIN studio_res_version_view v
    ON v.resource_id=d.id AND v.revision=d.revision
  JOIN studio_res_dependency dep ON dep.version_id=v.id AND dep.relation_code='baseId'
 WHERE d.kind='knowledge-document' AND d.deleted=FALSE AND d.tenant_id=?
 GROUP BY dep.target_id,d.space_id
""",
                            actor.tenantId()))
                counts.put(text(stat, "target_id") + ":" + text(stat, "space_id"), stat);
        }
        for (var row : rows(c, BASE_ROWS + " ORDER BY b.created_at DESC,b.id", actor.tenantId())) {
            var base = readBase(row);
            if (!summary) {
                result.addObject()
                        .put("id", base.id())
                        .put("name", base.config().path("name").asText())
                        .put("revision", base.revision());
                continue;
            }
            var count = counts.get(base.id() + ":" + base.space());
            long size = count == null ? 0 : number(count, "total");
            result.add(base.view(actor, size, size > 0 ? number(count, "latest") : 0));
        }
        return result;
    }

    ArrayNode list(Actor actor, boolean summary) throws Exception {
        return resources.db.read(c -> list(c, actor, summary));
    }

    Base base(Connection c, Actor actor, String id, boolean ownerOnly) throws Exception {
        var current =
                one(
                        c,
                        Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?",
                        actor.userId(),
                        actor.spaceId(),
                        actor.tenantId());
        if (current == null) throw fail(403, "WORKSPACE_FORBIDDEN");
        var base =
                readBase(
                        one(
                                c,
                                BASE_ROWS + " AND b.id=?" + (ownerOnly ? " FOR UPDATE" : ""),
                                actor.tenantId(),
                                id));
        if (base == null) throw fail(404, "KNOWLEDGE_BASE_NOT_FOUND");
        if (ownerOnly && !base.manages(Accounts.actor(current, "")))
            throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        return base;
    }

    Snapshot snapshot(Connection c, Actor actor, String id, boolean write) throws Exception {
        var base = base(c, actor, id, write);
        var files = new ArrayList<Doc>();
        for (var row :
                rows(
                        c,
                        FILE_ROWS + " ORDER BY v.created_at DESC,d.id",
                        actor.tenantId(),
                        base.space(),
                        id)) {
            var body = JSON.readTree(text(row, "body_json"));
            if (!id.equals(body.path("baseId").asText()))
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            files.add(
                    new Doc(
                            text(row, "id"),
                            Long.toString(number(row, "revision")),
                            text(row, "version_id"),
                            number(row, "created_at"),
                            body));
        }
        return new Snapshot(base, List.copyOf(files));
    }

    Snapshot snapshot(Actor actor, String id) throws Exception {
        return resources.db.read(c -> snapshot(c, actor, id, false));
    }

    /**
     * Check live membership and read every bound library head plus its current documents in one
     * statement. LEFT JOIN preserves the distinction between a revoked member, a missing library
     * and an empty library. Jdbc.rows hydrates the selected immutable values in bounded batches.
     */
    private List<Map<String, Object>> pinnedRows(
            WorkspacePrincipal principal, JsonNode pins, boolean includeDocuments) throws Exception {
        var parameters = new ArrayList<String>();
        parameters.add(principal.userId());
        parameters.add(principal.workspaceId());
        parameters.add(principal.tenantId());
        for (var pin : pins) parameters.add(pin.path("id").asText());
        String searchColumns = includeDocuments
                ? ",b.space_id,b.owner_id,b.body_json,b.created_at,"
                        + "d.id AS doc_id,d.revision AS doc_revision,d.version_id,"
                        + "d.created_at AS doc_created_at,d.body_json AS doc_body_json" : "";
        String documentJoin = includeDocuments
                ? "LEFT JOIN (" + FILE_HEADS + ") d"
                        + " ON d.tenant_id=b.tenant_id AND d.space_id=b.space_id AND d.target_id=b.id"
                        + " ORDER BY b.id,d.created_at DESC,d.id" : "";
        String sql = """
                SELECT b.id,b.revision%s
                  FROM (%s AND u.id=? AND s.id=? AND t.id=?) member_scope
                  LEFT JOIN (%s) b ON b.tenant_id=member_scope.tenant_id AND b.id IN (%s)
                  %s
                """.formatted(searchColumns, Accounts.CONTEXT, BASE_HEADS,
                        String.join(",", Collections.nCopies(pins.size(), "?")), documentJoin);
        var rows = resources.db.read(c -> rows(c, sql, parameters.toArray()));
        if (rows.isEmpty()) throw fail(403, "WORKSPACE_FORBIDDEN");
        return rows;
    }

    /** Admission and model callbacks need live version heads only. Never cache their authorization. */
    void require(WorkspacePrincipal principal, JsonNode pins) throws Exception {
        var revisions = new HashMap<String, String>();
        for (var row : pinnedRows(principal, pins, false))
            if (row.get("id") != null)
                revisions.put(text(row, "id"), Long.toString(number(row, "revision")));
        var seen = new HashSet<String>();
        for (var pin : pins) {
            String id = pin.path("id").asText();
            String revision = revisions.get(id);
            if (revision == null) throw fail(404, "KNOWLEDGE_BASE_NOT_FOUND");
            if (!seen.add(id) || !revision.equals(pin.path("revision").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        }
    }

    List<Snapshot> pinned(WorkspacePrincipal principal, JsonNode pins) throws Exception {
        var bases = new HashMap<String, Base>();
        var documents = new HashMap<String, List<Doc>>();
        for (var row : pinnedRows(principal, pins, true)) {
            if (row.get("id") == null) continue;
            String id = text(row, "id");
            if (!bases.containsKey(id)) bases.put(id, readBase(row));
            if (row.get("doc_id") == null) continue;
            var body = JSON.readTree(text(row, "doc_body_json"));
            if (!id.equals(body.path("baseId").asText())) throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            documents.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Doc(
                    text(row, "doc_id"), Long.toString(number(row, "doc_revision")),
                    text(row, "version_id"), number(row, "doc_created_at"), body));
        }
        var result = new ArrayList<Snapshot>();
        // Preserve binding order for equal-ranked search hits, including empty libraries.
        for (var pin : pins) {
            var base = bases.get(pin.path("id").asText());
            if (base == null) throw fail(404, "KNOWLEDGE_BASE_NOT_FOUND");
            if (!base.revision().equals(pin.path("revision").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            result.add(new Snapshot(base, List.copyOf(documents.getOrDefault(base.id(), List.of()))));
        }
        return result;
    }

    boolean visible(WorkspacePrincipal p, JsonNode pin, String docId, String revision)
            throws Exception {
        var match = resources.db.read(c -> one(c, """
                SELECT b.revision AS library_revision, d.revision AS file_revision
                  FROM studio_res_item_view b
                  JOIN studio_res_item_view d ON d.tenant_id=b.tenant_id AND d.space_id=b.space_id
                  JOIN studio_res_version_view v ON v.resource_id=d.id AND v.revision=d.revision
                  JOIN studio_res_dependency dep ON dep.version_id=v.id AND dep.relation_code='baseId'
                   AND dep.target_id=b.id
                 WHERE b.tenant_id=? AND b.kind='knowledge-base' AND b.id=? AND b.deleted=FALSE
                   AND d.kind='knowledge-document' AND d.id=? AND d.deleted=FALSE
                   AND EXISTS (
                """ + Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?)",
                p.tenantId(), pin.path("id").asText(), docId, p.userId(), p.workspaceId(), p.tenantId()));
        return match != null
                && Long.toString(number(match, "library_revision")).equals(pin.path("revision").asText())
                && Long.toString(number(match, "file_revision")).equals(revision);
    }

    JsonNode create(Actor actor, String key, JsonNode input, ObjectNode config) throws Exception {
        return mutations.once(
                actor,
                "knowledge/create",
                key,
                input,
                c -> {
                    var bases = list(c, actor, false);
                    for (var base : bases)
                        if (base.path("name")
                                .asText()
                                .equalsIgnoreCase(config.path("name").asText()))
                            throw fail(409, "KNOWLEDGE_NAME_CONFLICT");
                    var saved = resources.save(c, actor, BASE, null, config, null);
                    return base(c, actor, saved.path("id").asText(), true).view(actor, 0, 0);
                });
    }

    static void admissible(Snapshot state, Actor actor, JsonNode data) {
        if (!state.base().manages(actor)) throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        String folder = data.path("folder").asText(""), name = data.path("name").asText();
        long chunks = data.path("chunkCount").asLong(), size = data.path("indexBytes").asLong();
        long terms = data.path("terms").asLong(),
                postings = data.path("postings").asLong(),
                length = data.path("normalizedLength").asLong();
        for (var file : state.files()) {
            var info = file.data();
            if (folder.equals(info.path("folder").asText())
                    && name.equalsIgnoreCase(info.path("name").asText()))
                throw fail(409, "KNOWLEDGE_FILE_CONFLICT");
            chunks += info.path("chunkCount").asInt();
            size += info.path("indexBytes").asLong();
            if (!info.has("terms") || !info.has("postings") || !info.has("normalizedLength"))
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            terms += info.path("terms").asLong();
            postings += info.path("postings").asLong();
            length += info.path("normalizedLength").asLong();
        }
        if (state.files().size() >= 256
                || chunks > KnowledgeEngine.MAX_ENTRIES
                || size > 64L * 1024 * 1024
                || terms > KnowledgeEngine.MAX_TERMS
                || postings > KnowledgeEngine.MAX_POSTINGS
                || length > KnowledgeEngine.MAX_NORMALIZED_LENGTH)
            throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
    }

    JsonNode add(Actor actor, String key, JsonNode input, ObjectNode data) throws Exception {
        String baseId = data.path("baseId").asText();
        return mutations.once(
                actor,
                "knowledge/upload/" + baseId,
                key,
                input,
                c -> {
                    var state = snapshot(c, actor, baseId, true);
                    admissible(state, actor, data);
                    var doc = resources.save(c, actor, DOC, null, data, null);
                    return snapshot(c, actor, baseId, false).doc(doc.path("id").asText()).view();
                });
    }

    JsonNode priorUpload(Actor actor, String id, String key, JsonNode input) throws Exception {
        String scope =
                io.agentstudio.platform.identity.Passwords.digest(
                        actor.tenantId() + ":" + actor.spaceId() + ":knowledge/upload/" + id);
        return resources.db.read(
                c -> {
                    WorkspaceScope.access(c, actor);
                    var row =
                            one(
                                    c,
                                    "SELECT digest,response_json FROM studio_biz_request_view WHERE"
                                        + " actor_id=? AND scope_id=? AND request_key=?",
                                    actor.userId(),
                                    scope,
                                    key);
                    if (row == null) return null;
                    if (!text(row, "digest")
                            .equals(io.agentstudio.platform.identity.Passwords.digest(json(input))))
                        throw fail(409, "IDEMPOTENCY_CONFLICT");
                    return JSON.readTree(text(row, "response_json"));
                });
    }

    JsonNode delete(Actor actor, String key, String id, String docId) throws Exception {
        return mutations.once(
                actor,
                "knowledge/delete/" + id + "/" + docId,
                key,
                JSON.createObjectNode(),
                c -> {
                    var state = snapshot(c, actor, id, true);
                    if (docId == null) {
                        for (var file : state.files()) retire(c, actor, DOC, file.id());
                        retire(c, actor, BASE, id);
                    } else retire(c, actor, DOC, state.doc(docId).id());
                    return JSON.createObjectNode().put("deleted", true);
                });
    }

    private void retire(Connection c, Actor actor, String kind, String id) throws Exception {
        if (update(
                        c,
                        "UPDATE studio_res_item_view SET deleted=TRUE WHERE tenant_id=? AND"
                            + " space_id=? AND kind=? AND id=? AND deleted=FALSE",
                        actor.tenantId(),
                        actor.spaceId(),
                        kind,
                        id)
                != 1) throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        audit(c, actor, kind + ".deleted", id);
    }
}
