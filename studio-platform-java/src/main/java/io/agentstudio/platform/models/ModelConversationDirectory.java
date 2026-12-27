package io.agentstudio.platform.models;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.persistence.Jdbc.number;
import static io.agentstudio.platform.persistence.Jdbc.one;
import static io.agentstudio.platform.persistence.Jdbc.rows;
import static io.agentstudio.platform.persistence.Jdbc.text;

import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.validation.DirectoryPageSize;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Model playground history is personal, including the total returned by a filtered query. */
final class ModelConversationDirectory {
    private ModelConversationDirectory() {}

    private static int positive(String value, int max) {
        if (!value.matches("[1-9][0-9]{0,5}") || Integer.parseInt(value) > max)
            throw fail(400, "INVALID_CONVERSATION_PAGE");
        return Integer.parseInt(value);
    }

    static Object list(Connection c, Accounts.Actor actor, Map<String, String> query) throws SQLException {
        if (!Set.of("page", "pageSize", "search", "from", "to").containsAll(query.keySet()))
            throw fail(400, "INVALID_CONVERSATION_FILTER");
        // Preserve the original array response for clients that send no query parameters.
        boolean legacy = query.isEmpty();
        int page = positive(query.getOrDefault("page", "1"), 100_000);
        int size = legacy ? 200 : positive(query.getOrDefault("pageSize", DirectoryPageSize.DEFAULT_TEXT),
                DirectoryPageSize.MAX);
        String search = query.getOrDefault("search", "").strip();
        if (search.length() > 200) throw fail(400, "INVALID_CONVERSATION_FILTER");
        long from = ModelUsage.timestamp(query.get("from"), 0);
        long to = ModelUsage.timestamp(query.get("to"), Long.MAX_VALUE);
        if (from > to) throw fail(400, "INVALID_DATE_RANGE");
        String where = " FROM studio_model_conversation_view WHERE tenant_id=? AND space_id=? AND user_id=?"
                + " AND created_at BETWEEN ? AND ?";
        var args = new ArrayList<Object>(List.of(actor.tenantId(), actor.spaceId(), actor.userId(), from, to));
        if (!search.isEmpty()) {
            where += " AND (LOWER(title) LIKE LOWER(?) ESCAPE '!' OR LOWER(id) LIKE LOWER(?) ESCAPE '!')";
            String literal = "%" + search.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            args.add(literal);
            args.add(literal);
        }
        long total = legacy ? 0 : number(one(c, "SELECT COUNT(*) AS hits" + where, args.toArray()), "hits");
        args.add(size);
        args.add((page - 1) * size);
        var items = new ArrayList<Map<String, String>>();
        for (var row : rows(c, "SELECT id,title,created_at" + where +
                " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?", args.toArray())) {
            items.add(Map.of("id", text(row,"id"), "title", text(row,"title"),
                    "createdAt", ModelConversations.date(number(row,"created_at"))));
        }
        return legacy ? items : Map.of("items",items,"page",page,"pageSize",size,"total",total);
    }
}
