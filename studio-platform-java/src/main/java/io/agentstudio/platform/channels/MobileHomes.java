package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.resources.ResourceMutations;
import io.agentstudio.platform.resources.Resources;

import java.sql.Connection;
import java.util.*;

/** Platform-owned, private versioned presentation documents; never owns Agent Run state. */
public final class MobileHomes {
    final Resources resources;
    final ResourceMutations mutations;
    final ContractValidator validator = new ContractValidator("legacy-mobile-home.schema.json");
    static final String KIND = "mobile-home",
            POINTER = "mobile-publication",
            BINDING = "mobile-session";

    public MobileHomes(Resources resources) {
        this.resources = resources;
        this.mutations = new ResourceMutations(resources);
    }

    JsonNode validate(Connection c, Accounts.Actor a, JsonNode doc) throws Exception {
        var normalized = (ObjectNode) doc.deepCopy();
        if (!normalized.has("applicationId")) normalized.putNull("applicationId");
        if (!normalized.has("cardVersionIds")) normalized.putArray("cardVersionIds");
        if (!validator.valid(normalized)) throw fail(400, "INVALID_MOBILE_HOME");
        if (normalized.has("iconAssetId"))
            resources.get(c, a, "agent-icon", normalized.get("iconAssetId").textValue(), null, false);
        if (!normalized.path("cardVersionIds").isEmpty())
            throw fail(400, "HOME_CARD_BINDING_NOT_SUPPORTED");
        if (normalized.hasNonNull("applicationId")
                && one(
                                c,
                                "SELECT agent_id FROM studio_agent_app_view WHERE agent_id=? AND"
                                        + " tenant_id=? AND workspace_id=? AND created_by=?",
                                normalized.path("applicationId").asText(),
                                a.tenantId(),
                                a.spaceId(),
                                a.userId())
                        == null) throw fail(404, "AGENT_NOT_FOUND");
        return normalized;
    }

    JsonNode save(Accounts.Actor a, String id, Long revision, String key, JsonNode doc)
            throws Exception {
        if (!doc.isObject()) throw fail(400, "INVALID_MOBILE_HOME");
        return mutations.once(
                a,
                "home-save:" + Objects.toString(id, "new"),
                key,
                node(Map.of("expectedRevision", revision == null ? 0 : revision, "document", doc)),
                c -> {
                    var body = validate(c, a, doc);
                    var wrapper = ConfigurationStore.JSON.createObjectNode();
                    wrapper.set("document", body);
                    var saved = resources.save(c, a, KIND, id, wrapper, revision);
                    return record(saved, pointer(c, a, saved.path("id").asText()));
                });
    }

    JsonNode pointer(Connection c, Accounts.Actor a, String home) throws Exception {
        var row =
                one(
                        c,
                        "SELECT r.id FROM studio_res_item_view r JOIN studio_res_version_view v ON"
                            + " v.resource_id=r.id AND v.revision=r.revision WHERE r.tenant_id=?"
                            + " AND r.space_id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE"
                            + " AND JSON_VALUE(v.body_json,'$.homeId')=?",
                        a.tenantId(),
                        a.spaceId(),
                        a.userId(),
                        POINTER,
                        home);
        return row == null ? null : resources.get(c, a, POINTER, text(row, "id"), null, false);
    }

    ObjectNode record(JsonNode resource, JsonNode pointer) {
        var out = ConfigurationStore.JSON.createObjectNode();
        for (String f :
                List.of(
                        "id",
                        "revision",
                        "versionId",
                        "createdAt",
                        "document",
                        "builtinTemplateKey")) if (resource.has(f)) out.set(f, resource.get(f));
        out.put("resourceId", resource.path("id").asText());
        if (pointer == null) out.putNull("publishedVersionId");
        else out.set("publishedVersionId", pointer.path("versionIdPinned"));
        return out;
    }

    Object delete(Accounts.Actor a, String id) throws Exception {
        return resources.db.tx(
                c -> {
                    resources.writeContext(c, a);
                    var existing = resources.get(c, a, KIND, id, null, true);
                    if (existing.hasNonNull("builtinTemplateKey")
                            && !existing.path("builtinTemplateKey").asText().isBlank()) {
                        throw fail(400, "BUILTIN_MOBILE_HOME_READONLY");
                    }
                    var prior = pointer(c, a, id);
                    if (prior != null) {
                        update(
                                c,
                                "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?",
                                prior.path("id").asText());
                    }
                    update(c, "UPDATE studio_res_item_view SET deleted=TRUE WHERE id=?", id);
                    audit(c, a, KIND + ".deleted", id);
                    return Map.of("ok", true, "id", id);
                });
    }

    JsonNode get(Accounts.Actor a, String home) throws Exception {
        return resources.db.read(
                c -> record(resources.get(c, a, KIND, home, null, false), pointer(c, a, home)));
    }

    public Object list(Accounts.Actor a) throws Exception {
        return Map.of("items", directory(WorkspaceScope.member(a), null));
    }

    Map<String, Object> customPage(WorkspaceScope scope, ExperienceDirectoryQuery query)
            throws Exception {
        String match = "h.template_key IS NULL" + switch (query.status()) {
            case "all" -> "";
            case "published" -> " AND pub.version_id IS NOT NULL";
            case "draft" -> " AND pub.version_id IS NULL";
            default -> throw fail(400, "INVALID_MOBILE_HOME_QUERY");
        };
        var filters = new ArrayList<Object>();
        if (!query.search().isBlank()) {
            // Match the combined name, title and localized style labels shown in the workbench.
            match += """
                     AND LOWER(CONCAT(h.home_name,' ',h.home_title,' ',
                         CASE h.style_code WHEN 'doubao' THEN '豆包' WHEN 'qwen' THEN '千问'
                              ELSE h.style_code END)) LIKE ? ESCAPE '!'
                    """;
            filters.add(ExperienceDirectoryQuery.pattern(query.search().strip().toLowerCase(Locale.ROOT)));
        }
        String condition = "r.id IS NOT NULL AND " + match;
        return resources.db.tx(c -> {
            long now = System.currentTimeMillis();
            var args = new ArrayList<Object>();
            String from = """
                     FROM (%s) sc
                     LEFT JOIN (studio_res_item_view r
                         JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision
                         JOIN studio_mobile_home h ON h.version_id=v.id)
                         ON r.tenant_id=sc.tenant_id AND r.space_id=sc.space_id AND r.owner_id=sc.user_id
                         AND r.kind='mobile-home' AND r.deleted=FALSE
                     LEFT JOIN (studio_res_item_view p
                         JOIN studio_res_version_view pv ON pv.resource_id=p.id AND pv.revision=p.revision
                         JOIN studio_home_publication pub ON pub.version_id=pv.id)
                         ON p.tenant_id=r.tenant_id AND p.space_id=r.space_id AND p.owner_id=r.owner_id
                         AND p.kind='mobile-publication' AND p.deleted=FALSE AND pub.home_id=r.id
                    """.formatted(scope.authority(args, now));
            // Keep one scoped aggregate for an empty or overflow page. A revoked session has none.
            var countArgs = new ArrayList<>(filters);
            countArgs.addAll(args);
            var counts = rows(c, "SELECT sc.last_seen,COUNT(h.template_key) AS templates,"
                    + "COUNT(CASE WHEN " + condition + " THEN 1 END) AS total"
                    + from + " GROUP BY sc.last_seen", countArgs.toArray());
            scope.verify(c, counts, now);
            long total = number(counts.get(0), "total");
            var items = new ArrayList<JsonNode>();
            if (query.offset() < total) {
                args.addAll(filters);
                String sql = "SELECT r.id,v.revision,r.created_at AS home_created_at,v.id AS version_id,"
                        + "v.body_json,pv.body_json AS publication" + from
                        + " WHERE " + condition + " ORDER BY r.created_at,r.id";
                for (var row : PlatformOrm.page(c, sql, args, query.offset(), query.pageSize()))
                    items.add(directoryRecord(row));
            }
            return Map.of("items", items, "total", total, "page", query.page(),
                    "pageSize", query.pageSize(), "templateCount", number(counts.get(0), "templates"));
        });
    }

    public List<JsonNode> directory(WorkspaceScope scope, String homeId) throws Exception {
        return directory(scope, homeId, false);
    }

    public List<JsonNode> directory(WorkspaceScope scope, String homeId, boolean history)
            throws Exception {
        if (history && homeId == null)
            throw new IllegalArgumentException("History requires a home");
        return resources.db.read(
                c -> {
                    long now = System.currentTimeMillis();
                    var args = new ArrayList<Object>();
                    String authority = scope.authority(args, now);
                    String filter = homeId == null ? "" : " AND r.id=?";
                    if (homeId != null) args.add(homeId);
                    var result =
                            rows(
                                    c,
                                    "SELECT sc.last_seen,r.id,v.revision,r.created_at AS"
                                        + " home_created_at,v.id AS"
                                        + " version_id,v.body_json,pv.body_json AS publication FROM"
                                        + " ("
                                            + authority
                                            + ") sc LEFT JOIN (studio_res_item_view r JOIN"
                                            + " studio_res_version_view v ON v.resource_id=r.id"
                                            + (history ? "" : " AND v.revision=r.revision")
                                            + ") ON r.kind='mobile-home' AND"
                                            + " r.tenant_id=sc.tenant_id AND r.space_id=sc.space_id"
                                            + " AND r.owner_id=sc.user_id AND r.deleted=FALSE"
                                            + filter
                                            + " LEFT JOIN (studio_res_item_view p JOIN"
                                            + " studio_res_version_view pv ON"
                                            + " pv.resource_id=p.id AND pv.revision=p.revision) ON"
                                            + " p.kind='mobile-publication' AND"
                                            + " p.tenant_id=r.tenant_id AND p.space_id=r.space_id"
                                            + " AND p.owner_id=r.owner_id AND p.deleted=FALSE AND"
                                            + " JSON_VALUE(pv.body_json,'$.homeId')=r.id ORDER BY "
                                            + (history ? "v.revision DESC" : "r.created_at,r.id"),
                                    args.toArray());
                    scope.verify(c, result, now);
                    var items = new ArrayList<JsonNode>();
                    for (var row : result) {
                        if (row.get("id") == null) continue;
                        items.add(directoryRecord(row));
                    }
                    if (history && items.isEmpty()) throw fail(404, "RESOURCE_NOT_FOUND");
                    return items;
                });
    }

    public JsonNode directoryRecord(Map<String, Object> row) throws Exception {
        var body = (ObjectNode) ConfigurationStore.JSON.readTree(text(row, "body_json"));
        body.put("id", text(row, "id"))
                .put("revision", number(row, "revision"))
                .put("versionId", text(row, "version_id"))
                .put(
                        "createdAt",
                        java.time.Instant.ofEpochMilli(number(row, "home_created_at")).toString());
        var publication =
                row.get("publication") == null
                        ? null
                        : ConfigurationStore.JSON.readTree(text(row, "publication"));
        return record(body, publication);
    }

    Object versions(Accounts.Actor a, String home) throws Exception {
        return Map.of("items", directory(WorkspaceScope.member(a), home, true));
    }

    JsonNode publish(Accounts.Actor a, String home, String key, JsonNode input) throws Exception {
        fields(input, "versionId", "expectedRevision");
        String version = required(input, "versionId", 64);
        long expected = input.path("expectedRevision").asLong(-1);
        if (expected < 1) throw fail(400, "EXPECTED_REVISION_REQUIRED");
        return mutations.once(
                a,
                "home-publish:" + home,
                key,
                input,
                c -> {
                    var current = resources.get(c, a, KIND, home, null, true);
                    if (current.path("revision").asLong() != expected)
                        throw fail(409, "RESOURCE_VERSION_CONFLICT");
                    var row =
                            one(
                                    c,
                                    "SELECT revision FROM studio_res_version_view WHERE"
                                            + " resource_id=? AND id=?",
                                    home,
                                    version);
                    if (row == null) throw fail(404, "HOME_VERSION_NOT_FOUND");
                    var fixed = resources.get(c, a, KIND, home, number(row, "revision"), false);
                    validate(c, a, fixed.path("document"));
                    var prior = pointer(c, a, home);
                    var body =
                            node(
                                    Map.of(
                                            "homeId",
                                            home,
                                            "versionIdPinned",
                                            version,
                                            "revisionPinned",
                                            number(row, "revision")));
                    var p =
                            prior != null && prior.path("versionIdPinned").asText().equals(version)
                                    ? prior
                                    : resources.save(
                                            c,
                                            a,
                                            POINTER,
                                            prior == null ? null : prior.path("id").asText(),
                                            body,
                                            prior == null ? null : prior.path("revision").asLong());
                    return record(current, p);
                });
    }

    JsonNode presentation(Accounts.Actor a, String home) throws Exception {
        return resources.db.read(
                c -> {
                    resources.get(c, a, KIND, home, null, false);
                    var p = pointer(c, a, home);
                    if (p == null) throw fail(409, "HOME_NOT_PUBLISHED");
                    var fixed =
                            resources.get(
                                    c, a, KIND, home, p.path("revisionPinned").asLong(), false);
                    var result =
                            ConfigurationStore.JSON
                                    .createObjectNode()
                                    .put("homeId", home)
                                    .put("versionId", fixed.path("versionId").asText())
                                    .put("revision", fixed.path("revision").asLong())
                                    .putNull("deploymentId");
                    result.set("applicationId", fixed.path("document").path("applicationId"));
                    result.set("document", fixed.path("document"));
                    result.putArray("cards");
                    return result;
                });
    }

    public JsonNode initialize(Accounts.Actor a) throws Exception {
        return mutations.once(
                a,
                "home-initialize",
                "builtin-homes-v1",
                node(Map.of("version", 1)),
                c -> {
                    for (String style :
                            List.of("chatgpt", "doubao", "gemini", "qwen", "deepseek")) {
                        var doc =
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("kind", "mobile_home")
                                        .put(
                                                "name",
                                                Map.of(
                                                                        "chatgpt",
                                                                        "ChatGPT",
                                                                        "doubao",
                                                                        "豆包",
                                                                        "gemini",
                                                                        "Gemini",
                                                                        "qwen",
                                                                        "千问",
                                                                        "deepseek",
                                                                        "DeepSeek")
                                                                .get(style)
                                                        + " 风格首页")
                                        .putNull("applicationId")
                                        .put("style", style)
                                        .put("title", "有什么可以帮你？")
                                        .put("description", "")
                                        .put("inputPlaceholder", "输入消息")
                                        .put("showHistory", true)
                                        .put("inputsVersion", 1)
                                        .put("showAttachments", true)
                                        .put("showVoice", false);
                        doc.putArray("questions");
                        doc.putArray("cardVersionIds");
                        var wrapper =
                                ConfigurationStore.JSON
                                        .createObjectNode()
                                        .put("builtinTemplateKey", style);
                        wrapper.set("document", validate(c, a, doc));
                        var home = resources.save(c, a, KIND, null, wrapper, null);
                        resources.save(
                                c,
                                a,
                                POINTER,
                                null,
                                node(
                                        Map.of(
                                                "homeId",
                                                home.path("id").asText(),
                                                "versionIdPinned",
                                                home.path("versionId").asText(),
                                                "revisionPinned",
                                                1)),
                                null);
                    }
                    return node(Map.of("initialized", true));
                });
    }
}
