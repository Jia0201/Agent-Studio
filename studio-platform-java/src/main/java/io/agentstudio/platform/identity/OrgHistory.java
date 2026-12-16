package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/**
 * One operation may affect a tenant, a space, and both memberships. Never borrow a second
 * connection.
 */
public final class OrgHistory {
    private final Connection connection;
    private final String actor;
    private final String tenant;
    private final String operation = id();

    OrgHistory(Connection connection, String actor, String tenant) {
        this.connection = connection;
        this.actor = actor;
        this.tenant = tenant;
    }

    /** Imported memberships have no reliable original actor, timestamp or previous value. */
    public static void baseline(Connection c) throws SQLException {
        String units =
                "INSERT INTO studio_org_change_log (tenant_id,space_id,action_code,new_name) ";
        String members =
                "INSERT INTO studio_org_member_log"
                        + " (tenant_id,space_id,user_id,action_code,new_role,is_new_enabled) ";
        copy(c, units, "SELECT id,NULL,'baseline',name FROM studio_org_tenant_view", 4);
        copy(c, units, "SELECT tenant_id,id,'baseline',name FROM studio_org_space_view", 4);
        copy(
                c,
                members,
                "SELECT tenant_id,NULL,user_id,'baseline',role,enabled FROM"
                    + " studio_org_tenant_member_view",
                6);
        copy(
                c,
                members,
                "SELECT s.tenant_id,m.space_id,m.user_id,'baseline',m.role,m.enabled FROM"
                    + " studio_org_space_member_view m JOIN studio_org_space_view s ON s.id=m.space_id",
                6);
    }

    private static void copy(Connection c, String insert, String query, int n) throws SQLException {
        try (var st = c.createStatement();
                var rows = st.executeQuery(query)) {
            var args = new Object[n];
            while (rows.next()) {
                for (int i = 0; i < n; i++) args[i] = rows.getObject(i + 1);
                update(
                        c,
                        insert
                                + "VALUES ("
                                + String.join(",", java.util.Collections.nCopies(n, "?"))
                                + ")",
                        args);
            }
        }
    }

    static void bootstrap(Connection c, String tenant, String space, String user)
            throws SQLException {
        var names =
                one(
                        c,
                        "SELECT t.name AS tenant_name,s.name AS space_name FROM studio_org_tenant_view t"
                            + " JOIN studio_org_space_view s ON s.tenant_id=t.id WHERE t.id=? AND s.id=?",
                        tenant,
                        space);
        if (names == null) throw fail(409, "BOOTSTRAP_SCOPE_MISSING");
        new OrgHistory(c, null, tenant)
                .tenantCreated(space, user, text(names, "tenant_name"), text(names, "space_name"));
    }

    void tenantCreated(String space, String user, String name, String spaceName)
            throws SQLException {
        String action = actor == null ? "bootstrap" : "tenant_created";
        unit(null, action, null, name);
        unit(space, action, null, spaceName);
        joined(null, user, action, "admin");
        joined(space, user, action, "admin");
    }

    void unit(String space, String action, String previous, String next) throws SQLException {
        if (next.equals(previous)) return;
        update(
                connection,
                "INSERT INTO studio_org_change_log"
                    + " (operation_id,tenant_id,space_id,actor_id,action_code,old_name,new_name)"
                    + " VALUES (?,?,?,?,?,?,?)",
                operation,
                tenant,
                space,
                actor,
                action,
                previous,
                next);
    }

    void joined(String space, String user, String action, String role) throws SQLException {
        member(space, user, action, null, role, true);
    }

    void changed(String space, String user, Map<String, Object> old, String role, boolean enabled)
            throws SQLException {
        String action;
        if (old == null) action = "member_added";
        else if (yes(old, "enabled") != enabled) action = enabled ? "enabled" : "disabled";
        else if (!role.equals(text(old, "role"))) action = "role_changed";
        else return;
        member(space, user, action, old, role, enabled);
    }

    private void member(
            String space,
            String user,
            String action,
            Map<String, Object> old,
            String role,
            boolean enabled)
            throws SQLException {
        update(
                connection,
                "INSERT INTO studio_org_member_log"
                    + " (operation_id,tenant_id,space_id,actor_id,user_id,action_code,old_role,new_role,is_old_enabled,is_new_enabled)"
                    + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                operation,
                tenant,
                space,
                actor,
                user,
                action,
                old == null ? null : text(old, "role"),
                role,
                old == null ? null : yes(old, "enabled"),
                enabled);
    }
}
