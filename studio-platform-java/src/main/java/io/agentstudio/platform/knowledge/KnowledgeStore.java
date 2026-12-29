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
import io.agentstudio.contracts.KnowledgeProtocol;
import io.agentstudio.platform.persistence.ResourceHeads;
import io.agentstudio.platform.resources.ResourceMutations;
import io.agentstudio.platform.resources.Resources;

import java.sql.Connection;
import java.util.*;

/**
 * Immutable library configuration and versioned documents use the existing resource transaction. A
 * document is discoverable only through the current version's relation to an authorized base.
 */
final class KnowledgeStore {
    static final String BASE = "knowledge-base", LOCAL = "knowledge-workspace", DOC = "knowledge-document";
    static final String DETAILS = "knowledge-details";
    static final String PROFILE = "knowledge-profile", INDEX = "knowledge-index";
    final Resources resources;
    final ResourceMutations mutations;
    final String processingInstance = java.util.UUID.randomUUID().toString();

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
            SELECT b.id,b.tenant_id,b.space_id,b.owner_id,b.kind,b.revision,v.body_json,v.created_at,
                   pv.body_json AS profile_json, mv.body_json AS details_json
              FROM studio_res_item_view b JOIN studio_res_version_view v
                ON v.resource_id=b.id AND v.revision=b.revision
              LEFT JOIN studio_res_item_view pi ON pi.id=CONCAT('kbp-',b.id)
                AND pi.kind='knowledge-profile' AND pi.tenant_id=b.tenant_id
                AND pi.space_id=b.space_id AND pi.deleted=FALSE
              LEFT JOIN studio_res_version_view pv ON pv.resource_id=pi.id AND pv.revision=pi.revision
              LEFT JOIN studio_res_item_view mi ON mi.id=CONCAT('kbm-',b.id)
                AND mi.kind='knowledge-details' AND mi.tenant_id=b.tenant_id
                AND mi.space_id=b.space_id AND mi.deleted=FALSE
              LEFT JOIN studio_res_version_view mv ON mv.resource_id=mi.id AND mv.revision=mi.revision
             WHERE b.kind IN ('knowledge-base','knowledge-workspace') AND b.deleted=FALSE
            """;
    private static final String BASE_ROWS = BASE_HEADS + " AND b.tenant_id=? AND (b.kind='knowledge-base' OR b.space_id=?)";
    private static final String FILE_HEADS =
            """
SELECT d.id,d.tenant_id,d.space_id,d.revision,v.body_json,v.created_at,v.id AS version_id,dep.target_id,iv.body_json AS index_json
  FROM studio_res_item_view d JOIN studio_res_version_view v
    ON v.resource_id=d.id AND v.revision=d.revision
  JOIN studio_res_dependency dep ON dep.version_id=v.id AND dep.relation_code='baseId'
  LEFT JOIN studio_res_item_view ix ON ix.id=CONCAT('kbi-',d.id)
    AND ix.kind='knowledge-index' AND ix.tenant_id=d.tenant_id AND ix.space_id=d.space_id AND ix.deleted=FALSE
  LEFT JOIN studio_res_version_view iv ON iv.resource_id=ix.id AND iv.revision=ix.revision
 WHERE d.kind='knowledge-document' AND d.deleted=FALSE
""";
    private static final String FILE_ROWS =
            FILE_HEADS + " AND d.tenant_id=? AND d.space_id=? AND dep.target_id=?";

    record Base(
            String id,
            String tenant,
            String space,
            String owner,
            String revision,
            long createdAt,
            JsonNode config) {
        JsonNode profile() { return config.path("_profile"); }

        Base forTest(JsonNode input, Actor actor) {
            ObjectNode local = config.deepCopy();
            local.set("_profile", KnowledgePolicy.withRetrieval(profile(), input, actor.userId()));
            return new Base(id, tenant, space, owner, revision, createdAt, local);
        }

        // A descriptive edit must not move the version pinned by an Agent.
        String editRevision() { return Long.toString(config.path("_details").path("revision").asLong() + 1); }

        String kind() { return config.path("visibility").asText().equals("workspace") ? LOCAL : BASE; }

        boolean manages(Actor actor) {
            return tenant.equals(actor.tenantId()) && space.equals(actor.spaceId())
                    && (owner.equals(actor.userId()) || "admin".equals(actor.role()));
        }

        ObjectNode view(Actor actor, long count, long updated) {
            var result =
                    JSON.createObjectNode()
                            .put("id", id)
                            .put("revision", revision)
                            .put("knowledgeId", config.path("knowledgeId").asText(id))
                            .put("editRevision", editRevision())
                            .put("name", config.path("name").asText())
                            .put("description", config.path("description").asText())
                            .put("visibility", config.path("visibility").asText("tenant"))
                            .put("canManage", manages(actor))
                            .put("documentCount", count)
                            .put("updatedAt", Math.max(createdAt, updated));
            return result;
        }
    }

    record Doc(String id, String revision, String version, long timestamp, JsonNode data) {
        JsonNode index() { return data.path("_index"); }

        boolean image() { return data.path("mimeType").asText().startsWith("image/"); }

        ObjectNode view() {
            var node =
                    JSON.createObjectNode()
                            .put("id", id)
                            .put("revision", revision)
                            .put("updatedAt", timestamp);
            for (String field : List.of("folder", "name", "size", "chunkCount"))
                node.set(field, data.get(field));
            if (data.has("mimeType")) node.set("mimeType", data.get("mimeType"));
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
            files.forEach(d -> list.add(KnowledgeProcessing.document(base, d, actor)));
            return result;
        }
    }

    private static Base readBase(Map<String, Object> row) throws Exception {
        if (row == null) return null;
        var config = (ObjectNode) JSON.readTree(text(row, "body_json"));
        if (row.get("profile_json") != null) config.set("_profile", JSON.readTree(text(row, "profile_json")));
        if (row.get("details_json") != null) {
            var details = JSON.readTree(text(row, "details_json"));
            config.set("_details", details);
            config.set("name", details.path("name"));
            config.set("description", details.path("description"));
        }
        String owner = text(row, "owner_id");
        return new Base(
                text(row, "id"),
                text(row, "tenant_id"),
                text(row, "space_id"),
                owner,
                Long.toString(number(row, "revision")),
                Math.max(number(row, "created_at"), config.path("_details").path("updated").asLong()),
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
        for (var row : rows(c, BASE_ROWS + " ORDER BY b.created_at DESC,b.id", actor.tenantId(), actor.spaceId())) {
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
                                actor.tenantId(), actor.spaceId(),
                                id));
        if (base == null) throw fail(404, "KNOWLEDGE_BASE_NOT_FOUND");
        if (ownerOnly && !base.manages(Accounts.actor(current, "")))
            throw fail(403, "KNOWLEDGE_OWNER_REQUIRED");
        return base;
    }

    private static JsonNode readDocument(Map<String,Object> row, String column) throws Exception {
        var data = (ObjectNode) JSON.readTree(text(row, column));
        if (row.get("index_json") != null) data.set("_index", JSON.readTree(text(row, "index_json")));
        return data;
    }

    // The library lock serializes publication. Profile/index revisions never move Agent pins.
    void writeState(Connection c, Actor actor, String kind, String target, JsonNode previous,
            ObjectNode body) throws Exception {
        String key = switch (kind) {
            case PROFILE -> "kbp-" + target;
            case INDEX -> "kbi-" + target;
            case DETAILS -> "kbm-" + target;
            default -> throw new IllegalArgumentException("Invalid knowledge state");
        };
        long revision = previous.path("revision").asLong(0) + 1;
        long now = System.currentTimeMillis();
        String owner = previous.path("creator").asText(actor.userId());
        if (revision == 1) ResourceHeads.insert(c, actor, kind, key, now, null);
        else if (!ResourceHeads.advance(c, actor, kind, owner, key, revision))
            throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
        body.put("creator", owner).put("revision", Long.toString(revision)).put("updated", now);
        resources.writeVersion(c, actor.userId(), kind, id(), key, revision, json(body), now);
        audit(c, actor, kind + ".saved", target);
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
            var body = readDocument(row, "body_json");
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
                ? ",b.tenant_id,b.space_id,b.owner_id,b.body_json,b.created_at,b.profile_json,b.details_json,d.index_json,"
                        + "d.id AS doc_id,d.revision AS doc_revision,d.version_id,"
                        + "d.created_at AS doc_created_at,d.body_json AS doc_body_json" : "";
        String documentJoin = includeDocuments
                ? "LEFT JOIN (" + FILE_HEADS + ") d"
                        + " ON d.tenant_id=b.tenant_id AND d.space_id=b.space_id AND d.target_id=b.id"
                        + " ORDER BY b.id,d.created_at DESC,d.id" : "";
        String sql = """
                SELECT b.id,b.revision%s
                  FROM (%s AND u.id=? AND s.id=? AND t.id=?) member_scope
                  LEFT JOIN (%s) b ON b.tenant_id=member_scope.tenant_id
                   AND (b.kind='knowledge-base' OR b.space_id=member_scope.space_id) AND b.id IN (%s)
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
            var body = readDocument(row, "doc_body_json");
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
                 WHERE b.tenant_id=? AND (b.kind='knowledge-base' OR (b.kind='knowledge-workspace' AND b.space_id=?)) AND b.id=? AND b.deleted=FALSE
                   AND d.kind='knowledge-document' AND d.id=? AND d.deleted=FALSE
                   AND EXISTS (
                """ + Accounts.CONTEXT + " AND u.id=? AND s.id=? AND t.id=?)",
                p.tenantId(), p.workspaceId(), pin.path("id").asText(), docId, p.userId(), p.workspaceId(), p.tenantId()));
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
                    if (config.has("knowledgeId")) {
                        // Serialize reservations across workspaces. Do not disclose the conflicting library.
                        WorkspaceScope.access(c, actor);
                        if (one(c, "SELECT id FROM studio_org_tenant_view WHERE id=? FOR UPDATE",
                                actor.tenantId()) == null) throw fail(403, "WORKSPACE_FORBIDDEN");
                        String requested = config.get("knowledgeId").textValue();
                        for (var row : rows(c, """
                                SELECT b.id, v.body_json FROM studio_res_item_view b JOIN studio_res_version_view v
                                  ON v.resource_id=b.id AND v.revision=b.revision
                                WHERE b.tenant_id=? AND b.kind IN ('knowledge-base','knowledge-workspace')
                                  AND b.deleted=FALSE FOR UPDATE
                                """, actor.tenantId())) {
                            var other = JSON.readTree(text(row, "body_json"));
                            if (requested.equalsIgnoreCase(other.path("knowledgeId").asText(text(row, "id"))))
                                throw fail(409, "KNOWLEDGE_ID_CONFLICT");
                        }
                    }
                    var bases = list(c, actor, false);
                    for (var base : bases)
                        if (base.path("name")
                                .asText()
                                .equalsIgnoreCase(config.path("name").asText()))
                            throw fail(409, "KNOWLEDGE_NAME_CONFLICT");
                    String kind = "workspace".equals(config.path("visibility").asText()) ? LOCAL : BASE;
                    var saved = resources.save(c, actor, kind, null, config, null);
                    return base(c, actor, saved.path("id").asText(), true).view(actor, 0, 0);
                });
    }

    JsonNode edit(Actor actor, String id, String key, JsonNode input, ObjectNode metadata) throws Exception {
        return mutations.once(actor, "knowledge/edit/" + id, key, input, c -> {
            var current = base(c, actor, id, true);
            if (!current.editRevision().equals(input.path("revision").asText()))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            for (var other : list(c, actor, false)) {
                if (!id.equals(other.path("id").asText())
                        && metadata.path("name").asText().equalsIgnoreCase(other.path("name").asText()))
                    throw fail(409, "KNOWLEDGE_NAME_CONFLICT");
            }
            writeState(c, actor, DETAILS, id, current.config().path("_details"), metadata);
            var saved = snapshot(c, actor, id, false);
            return saved.base().view(actor, saved.files().size(), 0);
        });
    }

    static void capacity(Snapshot state, Doc file, JsonNode projection) {
        long terms = 0, postings = 0, length = 0;
        for (var item : state.files()) {
            var current = file.id().equals(item.id()) ? projection : KnowledgeProcessing.active(state.base(), item);
            var data = item.data();
            terms += Math.max(data.path("terms").asLong(), current.path("terms").asLong());
            postings += Math.max(data.path("postings").asLong(), current.path("postings").asLong());
            length += Math.max(data.path("normalizedLength").asLong(), current.path("normalizedLength").asLong());
        }
        if (terms > KnowledgeProtocol.MAX_TERMS || postings > KnowledgeProtocol.MAX_POSTINGS
                || length > KnowledgeProtocol.MAX_NORMALIZED_LENGTH) throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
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
            if (data.hasNonNull("digest") && data.path("digest").equals(info.path("digest"))
                    && folder.equals(info.path("folder").asText())
                    && !name.equalsIgnoreCase(info.path("name").asText()))
                throw fail(409, "KNOWLEDGE_DUPLICATE_CONTENT");
            if (folder.equals(info.path("folder").asText())
                    && name.equalsIgnoreCase(info.path("name").asText()))
                throw fail(409, "KNOWLEDGE_FILE_CONFLICT");
            chunks += info.path("chunkCount").asInt();
            size += info.path("indexBytes").asLong();
            if (!info.has("terms") || !info.has("postings") || !info.has("normalizedLength"))
                throw fail(409, "KNOWLEDGE_INDEX_INVALID");
            var active = KnowledgeProcessing.active(state.base(), file);
            terms += Math.max(info.path("terms").asLong(), active.path("terms").asLong());
            postings += Math.max(info.path("postings").asLong(), active.path("postings").asLong());
            length += Math.max(info.path("normalizedLength").asLong(), active.path("normalizedLength").asLong());
        }
        if (state.files().size() >= 256
                || chunks > KnowledgeProtocol.MAX_ENTRIES
                || size > 64L * 1024 * 1024
                || terms > KnowledgeProtocol.MAX_TERMS
                || postings > KnowledgeProtocol.MAX_POSTINGS
                || length > KnowledgeProtocol.MAX_NORMALIZED_LENGTH)
            throw fail(413, "KNOWLEDGE_INDEX_LIMIT");
    }

    JsonNode add(Actor actor, String key, JsonNode input, ObjectNode data, KnowledgeProcessing.Job[] job) throws Exception {
        String baseId = data.path("baseId").asText();
        return mutations.once(
                actor,
                "knowledge/upload/" + baseId,
                key,
                input,
                c -> {
                    var state = snapshot(c, actor, baseId, true);
                    if (data.has("profileRevision") && !data.get("profileRevision").asText()
                            .equals(state.base().profile().path("revision").asText("0")))
                        throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
                    admissible(state, actor, data);
                    var doc = resources.save(c, actor, DOC, null, data, null);
                    var file = snapshot(c, actor, baseId, false).doc(doc.path("id").asText());
                    if (state.base().profile().path("enabled").asBoolean()
                            && (!file.image() || KnowledgePolicy.effective(state.base().profile(), file.data()).path("multimodal").asBoolean()))
                        job[0] = KnowledgeProcessing.queue(this, c, actor, state.base(), file);
                    return file.view();
                });
    }

    JsonNode replace(Actor actor, Base expected, Doc source, String scope, String key, JsonNode input,
            ObjectNode data, boolean edit, KnowledgeProcessing.Job[] job) throws Exception {
        return mutations.once(actor, "knowledge/" + scope, key, input, c -> {
            var current = snapshot(c, actor, expected.id(), true);
            var actual = current.doc(source.id());
            if (!source.version().equals(actual.version())
                    || !expected.profile().path("revision").equals(current.base().profile().path("revision"))
                    || !source.index().path("revision").equals(actual.index().path("revision")))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            if (KnowledgeProcessing.running(actual.index())) throw fail(409, "KNOWLEDGE_INDEX_BUSY");
            var others = current.files().stream().filter(d -> !d.id().equals(source.id())).toList();
            admissible(new Snapshot(current.base(), others), actor, data);
            var row = one(c, "SELECT owner_id FROM studio_res_item_view WHERE tenant_id=? AND space_id=?"
                    + " AND id=? AND kind=? AND deleted=FALSE", actor.tenantId(), actor.spaceId(), source.id(), DOC);
            long revision = Long.parseLong(source.revision()) + 1;
            if (row == null || !ResourceHeads.advance(c, actor, DOC, text(row, "owner_id"), source.id(), revision))
                throw fail(409, "KNOWLEDGE_VERSION_CONFLICT");
            resources.writeVersion(c, actor.userId(), DOC, id(), source.id(), revision, json(data), System.currentTimeMillis());
            audit(c, actor, edit ? "knowledge.chunk.edited" : "knowledge.resplit", source.id());
            var saved = snapshot(c, actor, expected.id(), false).doc(source.id());
            if (current.base().profile().path("enabled").asBoolean()
                    && (!saved.image() || KnowledgePolicy.effective(current.base().profile(), data).path("multimodal").asBoolean()))
                job[0] = KnowledgeProcessing.queue(this, c, actor, current.base(), saved);
            return edit ? saved.view() : JSON.createObjectNode().put("accepted", true);
        });
    }

    JsonNode prior(Actor actor, String operation, String key, JsonNode input) throws Exception {
        String scope =
                io.agentstudio.platform.identity.Passwords.digest(
                        actor.tenantId() + ":" + actor.spaceId() + ":knowledge/" + operation);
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

    JsonNode delete(Actor actor, String key, String id, String docId, List<Doc> removed) throws Exception {
        return mutations.once(
                actor,
                "knowledge/delete/" + id + "/" + docId,
                key,
                JSON.createObjectNode(),
                c -> {
                    var state = snapshot(c, actor, id, true);
                    if (docId == null) {
                        removed.addAll(state.files());
                        if (state.base().config().has("_details")) retire(c, actor, DETAILS, "kbm-" + id);
                        if (!state.base().profile().isMissingNode()) retire(c, actor, PROFILE, "kbp-" + id);
                        retire(c, actor, state.base().kind(), id);
                    } else removed.add(state.doc(docId));
                    for (var file : removed) {
                        if (KnowledgeProcessing.running(file.index())) throw fail(409, "KNOWLEDGE_INDEX_BUSY");
                        if (!file.index().isMissingNode()) retire(c, actor, INDEX, "kbi-" + file.id());
                        retire(c, actor, DOC, file.id());
                    }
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
