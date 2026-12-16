package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import java.sql.Connection;
import java.util.*;

/** Offline repair guard for immutable value roots in an isolated, frozen platform schema. */
public final class ValueReferences {
    private ValueReferences() {}

    /** Reject shared or repurposed roots, including references from model snapshots. */
    public static void requirePrivate(Connection c, Set<Long> roots) throws Exception {
        if (roots.isEmpty()) return;
        boolean mysql = "MySQL".equals(c.getMetaData().getDatabaseProductName());
        var columns =
                rows(
                        c,
                        """
                        SELECT c.table_name,c.column_name FROM information_schema.columns c
                          JOIN information_schema.tables t ON t.table_schema=c.table_schema AND t.table_name=c.table_name
                         WHERE c.table_schema=? AND t.table_type='BASE TABLE' AND LOWER(c.table_name) LIKE 'studio_%'
                        """,
                        mysql ? c.getCatalog() : c.getSchema());
        var refs = new ArrayList<String>();
        for (var column : columns) {
            String table = text(column, "table_name").toLowerCase(Locale.ROOT);
            String field = text(column, "column_name").toLowerCase(Locale.ROOT);
            if (!field.endsWith("_root_id") && !field.equals("value_node_id")) continue;
            if (!table.matches("studio_[a-z0-9_]+") || !field.matches("[a-z0-9_]+"))
                throw fail(409, "CREDENTIAL_REFERENCE_INVALID");
            refs.add("SELECT " + field + " AS ref_id FROM " + table + " WHERE " + field + " IN ");
        }
        if (refs.isEmpty()) throw fail(409, "CREDENTIAL_REFERENCES_MISSING");
        var ids = List.copyOf(roots);
        for (int start = 0; start < ids.size(); start += 256) {
            var part = ids.subList(start, Math.min(start + 256, ids.size()));
            String slots = "(" + String.join(",", Collections.nCopies(part.size(), "?")) + ")";
            var args = new ArrayList<>();
            var query = new StringJoiner(" UNION ALL ");
            for (String ref : refs) {
                query.add(ref + slots);
                args.addAll(part);
            }
            var seen = new HashSet<Long>();
            for (var row : rows(c, query.toString(), args.toArray())) {
                if (!seen.add(number(row, "ref_id"))) throw fail(409, "CREDENTIAL_ROOT_SHARED");
            }
            if (seen.size() != part.size()) throw fail(409, "CREDENTIAL_ROOT_INVALID");
        }
    }
}
