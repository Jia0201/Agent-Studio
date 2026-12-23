package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.validation.DirectoryPageSize;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Bounded keyset paging in MySQL; never loads every template to return one page. */
public final class PromptListing {
    public static Object list(Resources resources, Accounts.Actor a, Map<String, String> query)
            throws Exception {
        String search = query.getOrDefault("search", query.getOrDefault("q", "")),
                category = query.getOrDefault("category", ""),
                operation = query.getOrDefault("operation", ""),
                sort = query.getOrDefault("sort", "updated");
        if (search.length() > 200
                || category.length() > 80
                || !Set.of("updated", "created", "name").contains(sort)
                || !Set.of(
                                "",
                                "chat",
                                "text",
                                "image",
                                "image-edit",
                                "video",
                                "tts",
                                "system",
                                "agent",
                                "skill")
                        .contains(operation)) throw fail(400, "INVALID_PROMPT_FILTER");
        int limit;
        try {
            limit = Integer.parseInt(query.getOrDefault("limit", DirectoryPageSize.DEFAULT_TEXT));
        } catch (Exception e) {
            throw fail(400, "INVALID_PAGE_LIMIT");
        }
        if (limit < 1 || limit > DirectoryPageSize.MAX) throw fail(400, "INVALID_PAGE_LIMIT");
        String expr =
                switch (sort) {
                    case "name" -> "LOWER(JSON_VALUE(v.body_json,'$.name'))";
                    case "created" -> "r.created_at";
                    default -> "v.created_at";
                };
        String direction = sort.equals("name") ? " ASC" : " DESC",
                comparison = sort.equals("name") ? ">" : "<";
        var params = new ArrayList<Object>(List.of(a.tenantId(), a.spaceId()));
        StringBuilder where =
                new StringBuilder(
                        " WHERE r.kind='prompt' AND r.tenant_id=? AND r.space_id=? AND"
                            + " r.deleted=FALSE");
        if (!search.isEmpty()) {
            where.append(
                    " AND (LOWER(JSON_VALUE(v.body_json,'$.name')) LIKE ? ESCAPE '!' OR"
                        + " LOWER(JSON_VALUE(v.body_json,'$.description')) LIKE ? ESCAPE '!')");
            String pattern =
                    "%"
                            + search.toLowerCase(Locale.ROOT)
                                    .replace("!", "!!")
                                    .replace("%", "!%")
                                    .replace("_", "!_")
                            + "%";
            params.add(pattern);
            params.add(pattern);
        }
        if (!category.isEmpty()) {
            where.append(" AND JSON_VALUE(v.body_json,'$.category')=?");
            params.add(category);
        }
        if (!operation.isEmpty()) {
            where.append(" AND JSON_CONTAINS(v.body_json,?,'$.supportedOperations')=1");
            params.add(json(operation));
        }
        String fingerprint =
                Passwords.digest(
                        json(
                                List.of(
                                        a.tenantId(),
                                        a.spaceId(),
                                        search,
                                        category,
                                        operation,
                                        sort)));
        String cursor = query.getOrDefault("cursor", "");
        if (!cursor.isEmpty()) {
            JsonNode value;
            try {
                if (cursor.length() > 4096) throw new IllegalArgumentException();
                value = ConfigurationStore.JSON.readTree(Base64.getUrlDecoder().decode(cursor));
            } catch (Exception e) {
                throw fail(400, "INVALID_PAGE_CURSOR");
            }
            if (!value.path("scope").asText().equals(fingerprint)
                    || !value.path("id").asText().matches("[a-f0-9-]{36}")
                    || (sort.equals("name")
                            ? !value.path("value").isTextual()
                            : !value.path("value").isIntegralNumber()))
                throw fail(400, "INVALID_PAGE_CURSOR");
            where.append(" AND (")
                    .append(expr)
                    .append(comparison)
                    .append("? OR (")
                    .append(expr)
                    .append("=? AND r.id")
                    .append(comparison)
                    .append("?))");
            Object item =
                    sort.equals("name")
                            ? value.path("value").asText()
                            : value.path("value").asLong();
            params.add(item);
            params.add(item);
            params.add(value.path("id").asText());
        }
        params.add(limit + 1);
        final int size = limit;
        return resources.db.read(
                c -> {
                    var records =
                            rows(
                                    c,
                                    "SELECT r.id,r.owner_id,r.created_at,r.revision,v.id AS"
                                        + " version_id,v.body_json,v.created_at AS version_time,"
                                            + expr
                                            + " AS cursor_value FROM studio_res_item_view r JOIN"
                                            + " studio_res_version_view v ON v.resource_id=r.id"
                                            + " AND v.revision=r.revision"
                                            + where
                                            + " ORDER BY "
                                            + expr
                                            + direction
                                            + ",r.id"
                                            + direction
                                            + " LIMIT ?",
                                    params.toArray());
                    var items = new ArrayList<JsonNode>();
                    String next = null;
                    for (int i = 0; i < Math.min(size, records.size()); i++) {
                        var row = records.get(i);
                        ObjectNode body =
                                (ObjectNode)
                                        ConfigurationStore.JSON.readTree(text(row, "body_json"));
                        body.put("id", text(row, "id"))
                                .put("workspaceId", a.spaceId())
                                .put("createdByUserId", text(row, "owner_id"))
                                .put("versionId", text(row, "version_id"))
                                .put("revision", number(row, "revision"))
                                .put(
                                        "createdAt",
                                        Instant.ofEpochMilli(number(row, "created_at")).toString())
                                .put(
                                        "updatedAt",
                                        Instant.ofEpochMilli(number(row, "version_time"))
                                                .toString())
                                .put(
                                        "canEdit",
                                        a.role().equals("admin")
                                                || a.userId().equals(text(row, "owner_id")));
                        items.add(Resources.publicView("prompt", body));
                        if (i == size - 1 && records.size() > size) {
                            var value =
                                    ConfigurationStore.JSON
                                            .createObjectNode()
                                            .put("scope", fingerprint)
                                            .put("id", text(row, "id"));
                            if (sort.equals("name")) value.put("value", text(row, "cursor_value"));
                            else value.put("value", number(row, "cursor_value"));
                            next =
                                    Base64.getUrlEncoder()
                                            .withoutPadding()
                                            .encodeToString(
                                                    json(value).getBytes(StandardCharsets.UTF_8));
                        }
                    }
                    var result = new LinkedHashMap<String, Object>();
                    result.put("items", items);
                    result.put("nextCursor", next);
                    return result;
                });
    }
}
