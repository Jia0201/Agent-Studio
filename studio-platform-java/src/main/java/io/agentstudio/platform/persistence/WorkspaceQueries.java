package io.agentstudio.platform.persistence;

/** Shared read-only SQL predicates for active workspace membership queries. */
public final class WorkspaceQueries {
    private WorkspaceQueries() {}

    static final String MEMBER_COLUMNS =
            "u.id AS user_id,u.phone,u.display_name,u.platform_admin,s.id AS space_id,s.name"
                + " AS space_name,t.id AS tenant_id,t.name AS tenant_name,tm.role AS"
                + " tenant_role,sm.role AS space_role,s.is_default";

    private static final String MEMBER_TABLES =
            " FROM studio_iam_user_view u JOIN"
                + " studio_org_space_member_view sm ON sm.user_id=u.id AND sm.enabled=TRUE JOIN"
                + " studio_org_space_view s ON s.id=sm.space_id AND s.enabled=TRUE JOIN"
                + " studio_org_tenant_view t ON t.id=s.tenant_id AND t.enabled=TRUE JOIN"
                + " studio_org_tenant_member_view tm ON tm.tenant_id=t.id AND tm.user_id=u.id AND"
                + " tm.enabled=TRUE";

    public static final String CONTEXT =
            "SELECT " + MEMBER_COLUMNS + MEMBER_TABLES + " WHERE u.disabled=FALSE";

    /** Keyset scan of signed-in memberships. Does not read tokens or extend sessions. */
    public static java.util.List<java.util.Map<String, Object>> activeMembers(
            Jdbc db, long now, long idleSince, String lastUser, String lastSpace) throws Exception {
        return db.read(c -> Jdbc.rows(c,
                "SELECT u.id AS user_id, s.id AS space_id, t.id AS tenant_id,"
                        + " tm.role AS tenant_role, sm.role AS space_role" + MEMBER_TABLES
                        + " WHERE u.disabled=FALSE AND (u.id > ? OR (u.id=? AND s.id>?))"
                        + " AND EXISTS (SELECT 1 FROM studio_auth_session_view a"
                        + " WHERE a.user_id=u.id AND a.space_id=s.id AND a.revoked=FALSE"
                        + " AND a.expires_at>? AND a.last_seen>?) ORDER BY u.id,s.id LIMIT 24",
                lastUser, lastUser, lastSpace, now, idleSince));
    }
}
