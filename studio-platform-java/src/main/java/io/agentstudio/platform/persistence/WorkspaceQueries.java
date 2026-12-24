package io.agentstudio.platform.persistence;

/** Shared read-only SQL predicates for active workspace membership queries. */
public final class WorkspaceQueries {
    private WorkspaceQueries() {}

    public static final String CONTEXT =
            "SELECT u.id AS user_id,u.phone,u.display_name,u.platform_admin,s.id AS space_id,s.name"
                + " AS space_name,t.id AS tenant_id,t.name AS tenant_name,tm.role AS"
                + " tenant_role,sm.role AS space_role,s.is_default FROM studio_iam_user_view u JOIN"
                + " studio_org_space_member_view sm ON sm.user_id=u.id AND sm.enabled=TRUE JOIN"
                + " studio_org_space_view s ON s.id=sm.space_id AND s.enabled=TRUE JOIN"
                + " studio_org_tenant_view t ON t.id=s.tenant_id AND t.enabled=TRUE JOIN"
                + " studio_org_tenant_member_view tm ON tm.tenant_id=t.id AND tm.user_id=u.id AND"
                + " tm.enabled=TRUE WHERE u.disabled=FALSE";
}
