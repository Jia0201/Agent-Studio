package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.validation.DirectoryPageSize;

import java.sql.Connection;
import java.util.*;

/** Only this directory can project a card owner's published revision for another space member. */
public final class A2uiCardDirectory {
    public static final String KIND = "a2ui-card-guide";
    public static final Set<String> CATEGORIES = Set.of("order", "approval", "analytics", "form", "general");
    private static final Set<String> FILTERS =
            Set.of("page", "pageSize", "search", "category", "status", "publishedOnly");
    private static final String POINTER =
            "CAST(JSON_VALUE(dv.body_json,'$.publication.version') AS DECIMAL(20,0))";
    private static final String VISIBLE_PUBLICATION =
            "COALESCE(CAST(JSON_VALUE(v.body_json,'$.publication.version') AS DECIMAL(20,0)),0)";
    private static final String SELECT = """
            SELECT r.id,r.owner_id,r.created_at,v.revision,v.id AS version_id,
                   v.body_json,v.created_at AS version_time
            """;

    private A2uiCardDirectory() {}

    public static ObjectNode record(JsonNode resource, boolean canEdit) {
        var out = JSON.createObjectNode();
        for (var field : List.of("id", "revision", "versionId", "document", "createdAt", "updatedAt"))
            out.set(field, resource.path(field).deepCopy());
        out.put("canEdit", canEdit);
        var publication = resource.path("publication");
        long revision = publication.path("version").asLong(0);
        if (revision < 1) {
            out.put("status", "draft").putNull("publishedRevision")
                    .putNull("publishedVersionId").putNull("publishedAt");
        } else {
            boolean published = revision == resource.path("revision").asLong();
            out.put("status", published ? "published" : "modified")
                    .put("publishedRevision", revision)
                    .put("publishedVersionId", (published ? resource : publication).path("versionId").asText())
                    .put("publishedAt", (published ? resource : publication).path("updatedAt").asText());
        }
        return out;
    }

    private static int positive(String value, int max) {
        if (!value.matches("[1-9][0-9]{0,9}") || Long.parseLong(value) > max)
            throw fail(400, "INVALID_CARD_QUERY");
        return Integer.parseInt(value);
    }

    // Select v *before* filtering, counting, sorting or hydrating. For a reader v is always the
    // last published snapshot, even when the owner changed the name or category in a later draft.
    private static String visible(Accounts.Actor actor, boolean publishedOnly, List<Object> args) {
        String selected = POINTER;
        if (!publishedOnly) {
            selected = "CASE WHEN r.owner_id=? THEN r.revision ELSE " + POINTER + " END";
            args.add(actor.userId());
        }
        Collections.addAll(args, KIND, actor.tenantId(), actor.spaceId(), actor.userId());
        String scope = """
                FROM studio_res_item_view r
                JOIN studio_res_version_view dv ON dv.resource_id=r.id AND dv.revision=r.revision
                JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=
                """ + selected + """
                 WHERE r.kind=? AND r.tenant_id=? AND r.space_id=? AND r.deleted=FALSE
                   AND EXISTS (
                """ + Accounts.CONTEXT + " AND u.id=? AND t.id=r.tenant_id AND s.id=r.space_id)";
        if (publishedOnly) return scope + " AND " + VISIBLE_PUBLICATION + "=v.revision";
        args.add(actor.userId());
        return scope + " AND (r.owner_id=? OR " + VISIBLE_PUBLICATION + "=v.revision)";
    }

    /** Use the same published snapshot and membership filter as the workbench picker. */
    static String publishedNames(Accounts.Actor actor, List<Object> args) {
        return """
                SELECT r.id,JSON_VALUE(v.body_json,'$.name') AS label,
                       JSON_VALUE(v.body_json,'$.category') AS category,COUNT(*) OVER() AS total
                """ + visible(actor, true, args)
                + " AND LOWER(JSON_VALUE(v.body_json,'$.name')) LIKE ? ESCAPE '!'"
                + " ORDER BY v.created_at DESC,v.studio_row_id DESC";
    }

    public static Map<String, Object> list(
            Resources resources, Accounts.Actor actor, Map<String, String> query) throws Exception {
        if (!FILTERS.containsAll(query.keySet())
                || query.containsKey("publishedOnly") && !"true".equals(query.get("publishedOnly")))
            throw fail(400, "INVALID_CARD_QUERY");
        boolean publishedOnly = query.containsKey("publishedOnly");
        boolean paged = !query.isEmpty() && !(publishedOnly && query.size() == 1);
        int page = positive(query.getOrDefault("page", "1"), Integer.MAX_VALUE);
        int size = positive(query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT), DirectoryPageSize.MAX);
        var args = new ArrayList<Object>();
        StringBuilder from = new StringBuilder(visible(actor, publishedOnly, args));
        String search = query.getOrDefault("search", "").strip();
        if (search.length() > 64) throw fail(400, "INVALID_CARD_QUERY");
        if (!search.isEmpty()) {
            from.append(" AND LOWER(JSON_VALUE(v.body_json,'$.name')) LIKE ? ESCAPE '!'");
            args.add("%" + search.toLowerCase(Locale.ROOT)
                    .replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
        }
        if (query.containsKey("category")) {
            if (!CATEGORIES.contains(query.get("category"))) throw fail(400, "INVALID_CARD_QUERY");
            from.append(" AND JSON_VALUE(v.body_json,'$.category')=?");
            args.add(query.get("category"));
        }
        if (query.containsKey("status")) {
            from.append(" AND ").append(VISIBLE_PUBLICATION).append(switch (query.get("status")) {
                case "draft" -> "=0";
                case "published" -> "=v.revision";
                case "modified" -> " BETWEEN 1 AND v.revision-1";
                default -> throw fail(400, "INVALID_CARD_QUERY");
            });
        }
        return resources.db.tx(c -> {
            long total = paged ? number(one(c, "SELECT COUNT(*) AS total " + from,
                    args.toArray()), "total") : 0;
            String sql = SELECT + from + " ORDER BY v.created_at DESC,v.studio_row_id DESC";
            if (paged) {
                sql += " LIMIT ? OFFSET ?";
                args.add(size);
                args.add((long) (page - 1) * size);
            }
            var items = new ArrayList<ObjectNode>();
            for (var row : rows(c, sql, args.toArray())) {
                items.add(record(Resources.listItem(KIND, row), actor.userId().equals(text(row, "owner_id"))));
            }
            if (!paged) return Map.of("items", items);
            return Map.of("items", items, "total", total, "page", page, "pageSize", size);
        });
    }

    private static JsonNode visibleCard(Connection c, Accounts.Actor actor, String id) throws Exception {
        var args = new ArrayList<Object>();
        String sql = SELECT + visible(actor, false, args) + " AND r.id=?";
        args.add(id);
        var row = one(c, sql, args.toArray());
        return row == null ? null : Resources.listItem(KIND, row);
    }

    public static ObjectNode get(Resources resources, Accounts.Actor actor, String id) throws Exception {
        return resources.db.read(c -> {
            var current = visibleCard(c, actor, id);
            if (current == null) throw fail(404, "RESOURCE_NOT_FOUND");
            return record(current, actor.userId().equals(current.path("createdByUserId").asText()));
        });
    }

    /** Never compile a newer draft. Owners alone retain their original pre-publication reference. */
    static JsonNode forAgent(Resources resources, Accounts.Actor actor, String id) throws Exception {
        return resources.db.tx(c -> {
            var current = visibleCard(c, actor, id);
            if (current == null || !current.has("publication")) return current;
            long version = current.at("/publication/version").asLong();
            if (version == 0) version = current.at("/publication/legacyRevision").asLong();
            if (version < 1) return null;
            if (version == current.path("revision").asLong()) return current;
            return resources.get(c, actor, KIND, id, version, false);
        });
    }
}
