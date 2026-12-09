package io.agentstudio.platform;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.agentstudio.platform.Jdbc.*;

/** Reads membership, page and total from the same database snapshot. */
final class WorkspaceDirectory {
    record Scope(Accounts.Actor actor, String sessionHash) {
        static Scope member(Accounts.Actor actor) { return new Scope(actor, null); }
        static Scope session(String token) {
            if (token == null || !token.matches("[a-f0-9]{64}")) throw fail(401, "UNAUTHENTICATED");
            return new Scope(null, Passwords.digest(token));
        }
        String authority(List<Object> args, long now) {
            if (actor == null) {
                args.addAll(List.of(sessionHash, now, now - Accounts.SESSION_IDLE_MS));
                return Accounts.SESSION_CONTEXT;
            }
            args.addAll(List.of(actor.userId(), actor.spaceId(), actor.tenantId()));
            return Accounts.CONTEXT.replace("SELECT u.id", "SELECT 0 AS last_seen,u.id")
                    + " AND u.id=? AND s.id=? AND t.id=?";
        }

        void verify(Connection c, List<Map<String, Object>> result, long now) throws Exception {
            if (result.isEmpty()) {
                if (actor == null) throw fail(401, "UNAUTHENTICATED");
                throw fail(403, "WORKSPACE_FORBIDDEN");
            }
            if (sessionHash != null) Accounts.touchSession(c, sessionHash, now, number(result.get(0), "last_seen"));
        }

    }

    record Page(long total, List<Map<String, Object>> items) {}

    static Page read(Connection c, Scope scope, String filter, List<Object> filters,
                     String order, int page, int size) throws Exception {
        var args = new ArrayList<Object>();
        long now = System.currentTimeMillis();
        String authority = scope.authority(args, now);
        // A valid empty directory has one null resource; an invalid principal has no row.
        String from = " FROM (" + authority + ") sc LEFT JOIN (studio_v2_resource r"
                + " JOIN studio_v2_resource_version v ON v.resource_id=r.id AND v.revision=r.revision)"
                + " ON r.tenant_id=sc.tenant_id AND r.space_id=sc.space_id AND r.owner_id=sc.user_id"
                + " AND r.deleted=FALSE AND " + filter;
        args.addAll(filters);
        var paged = new ArrayList<>(args);
        paged.add(size);
        paged.add((page - 1) * size);
        var result = rows(c, "SELECT sc.last_seen,r.id,r.kind,r.revision,v.body_json,v.content_hash,"
                + "v.created_at,COUNT(r.id) OVER () AS total" + from
                + " ORDER BY " + order + ",r.id LIMIT ? OFFSET ?", paged.toArray());
        boolean overflow = result.isEmpty() && page > 1;
        if (overflow) {
            result = rows(c, "SELECT sc.last_seen,COUNT(r.id) AS total" + from
                    + " GROUP BY sc.last_seen", args.toArray());
        }
        scope.verify(c, result, now);
        var first = result.get(0);
        long total = number(first, "total");
        return new Page(total, overflow || total == 0 ? List.of() : result);
    }
}
