package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

final class Tenants {
    final Jdbc db;

    Tenants(Jdbc db) {
        this.db = db;
    }

    private Map<String, Object> tenant(Connection c, Accounts.Actor a, String id, boolean admin)
            throws Exception {
        var row =
                one(
                        c,
                        "SELECT tm.role FROM studio_org_tenant_member_view tm JOIN"
                            + " studio_org_tenant_view t ON t.id=tm.tenant_id WHERE t.id=? AND"
                            + " t.enabled=TRUE AND tm.user_id=? AND tm.enabled=TRUE",
                        id,
                        a.userId());
        if (row == null || admin && !text(row, "role").equals("admin"))
            throw fail(403, "TENANT_FORBIDDEN");
        return row;
    }

    private void lock(Connection c, Accounts.Actor actor, String tenant) throws Exception {
        if (one(c, "SELECT id FROM studio_org_tenant_view WHERE id=? FOR UPDATE", tenant) == null)
            throw fail(404, "TENANT_NOT_FOUND");
        WorkspaceScope.lockSession(c, actor);
    }

    private record SpaceAccess(String name, boolean admin) {}

    private SpaceAccess spaceAccess(Connection c, Accounts.Actor a, String tenant, String space)
            throws Exception {
        var tm = tenant(c, a, tenant, false);
        var current =
                one(
                        c,
                        "SELECT s.name,sm.role FROM studio_org_space_view s LEFT JOIN"
                            + " studio_org_space_member_view sm ON sm.space_id=s.id AND"
                            + " sm.user_id=? AND sm.enabled=TRUE WHERE s.id=? AND s.tenant_id=? AND"
                            + " s.enabled=TRUE",
                        a.userId(),
                        space,
                        tenant);
        if (current == null) throw fail(404, "SPACE_NOT_FOUND");
        return new SpaceAccess(
                text(current, "name"),
                "admin".equals(text(tm, "role")) || "admin".equals(text(current, "role")));
    }

    private String manageSpace(Connection c, Accounts.Actor a, String tenant, String space)
            throws Exception {
        var access = spaceAccess(c, a, tenant, space);
        if (!access.admin()) throw fail(403, "SPACE_ADMIN_REQUIRED");
        return access.name();
    }

    Object spaces(Accounts.Actor a, String tenant) throws Exception {
        return db.read(
                c -> {
                    boolean admin = text(tenant(c, a, tenant, false), "role").equals("admin");
                    var items =
                            rows(
                                    c,
                                    "SELECT"
                                        + " s.id,s.tenant_id,s.name,s.is_default,s.enabled,s.created_at,sm.role"
                                        + " AS current_role,(SELECT COUNT(*) FROM"
                                        + " studio_org_space_member_view m JOIN"
                                        + " studio_org_tenant_member_view tm ON"
                                        + " tm.user_id=m.user_id AND tm.tenant_id=s.tenant_id AND"
                                        + " tm.enabled=TRUE WHERE m.space_id=s.id AND"
                                        + " m.enabled=TRUE) AS member_count FROM"
                                        + " studio_org_space_view s LEFT JOIN"
                                        + " studio_org_space_member_view sm ON sm.space_id=s.id AND"
                                        + " sm.user_id=? AND sm.enabled=TRUE WHERE s.tenant_id=?"
                                        + " AND s.enabled=TRUE"
                                            + (admin ? "" : " AND sm.user_id IS NOT NULL")
                                            + " ORDER BY s.created_at,s.id",
                                    a.userId(),
                                    tenant);
                    return Map.of(
                            "items",
                            items.stream()
                                    .map(
                                            r -> {
                                                var v = new LinkedHashMap<String, Object>();
                                                v.put("id", text(r, "id"));
                                                v.put("name", text(r, "name"));
                                                v.put("tenantId", tenant);
                                                v.put("memberCount", number(r, "member_count"));
                                                v.put("currentRole", r.get("current_role"));
                                                v.put(
                                                        "canManageMembers",
                                                        admin
                                                                || text(r, "current_role")
                                                                        .equals("admin"));
                                                v.put("isDefault", yes(r, "is_default"));
                                                return v;
                                            })
                                    .toList());
                });
    }

    Object members(Accounts.Actor a, String tenant, String space, boolean candidates)
            throws Exception {
        return db.read(
                c -> {
                    boolean admin =
                            space == null
                                    ? "admin".equals(text(tenant(c, a, tenant, false), "role"))
                                    : spaceAccess(c, a, tenant, space).admin();
                    if (!admin) {
                        boolean delegated =
                                !candidates
                                        && tenant.equals(a.tenantId())
                                        && (space == null
                                                ? RoleAccess.api(
                                                        c, a, "tenant", "tenant.members.read")
                                                : space.equals(a.spaceId())
                                                        && RoleAccess.api(
                                                                c,
                                                                a,
                                                                "space",
                                                                "space.members.read"));
                        if (!delegated)
                            throw fail(
                                    403,
                                    space == null ? "TENANT_FORBIDDEN" : "SPACE_ADMIN_REQUIRED");
                    }
                    String phone = admin ? "u.phone" : "'' AS phone";
                    String order = admin ? " ORDER BY u.phone" : " ORDER BY u.id";
                    String sql;
                    if (space == null || candidates)
                        sql =
                                "SELECT u.id AS user_id,u.display_name,"
                                        + phone
                                        + ",tm.role,tm.enabled FROM studio_org_tenant_member_view"
                                        + " tm JOIN studio_iam_user_view u ON u.id=tm.user_id WHERE"
                                        + " tm.tenant_id=?"
                                        + (candidates
                                                ? " AND tm.enabled=TRUE AND u.disabled=FALSE"
                                                : "")
                                        + order;
                    else
                        sql =
                                "SELECT u.id AS user_id,u.display_name,"
                                        + phone
                                        + ",sm.role,sm.enabled FROM studio_org_space_member_view sm"
                                        + " JOIN studio_iam_user_view u ON u.id=sm.user_id WHERE"
                                        + " sm.space_id=?"
                                        + order;
                    return Map.of(
                            "items",
                            rows(c, sql, space == null || candidates ? tenant : space).stream()
                                    .map(
                                            r ->
                                                    Map.of(
                                                            "userId",
                                                            text(r, "user_id"),
                                                            "displayName",
                                                            text(r, "display_name"),
                                                            "phone",
                                                            text(r, "phone"),
                                                            "role",
                                                            text(r, "role"),
                                                            "enabled",
                                                            yes(r, "enabled")))
                                    .toList());
                });
    }

    Object createSpace(Accounts.Actor a, String tenant, JsonNode input, String key)
            throws Exception {
        fields(input, "name");
        String name = required(input, "name", 80);
        return db.tx(
                c -> {
                    lock(c, a, tenant);
                    tenant(c, a, tenant, false);
                    return once(
                            c,
                            a,
                            tenant,
                            key,
                            input,
                            () -> {
                                String id = id();
                                update(
                                        c,
                                        "INSERT INTO studio_org_space_view"
                                            + " (id,tenant_id,name,is_default,enabled,created_at)"
                                            + " VALUES (?,?,?,FALSE,TRUE,?)",
                                        id,
                                        tenant,
                                        name,
                                        System.currentTimeMillis());
                                update(
                                        c,
                                        "INSERT INTO studio_org_space_member_view"
                                                + " (space_id,user_id,role,enabled) VALUES"
                                                + " (?,?,'admin',TRUE)",
                                        id,
                                        a.userId());
                                var history = new OrgHistory(c, a.userId(), tenant);
                                history.unit(id, "space_created", null, name);
                                history.joined(id, a.userId(), "space_created", "admin");
                                audit(c, a, "space.created", id);
                                return Map.of("id", id, "name", name, "tenantId", tenant);
                            });
                });
    }

    Object rename(Accounts.Actor a, String tenant, String space, JsonNode input) throws Exception {
        fields(input, "name");
        String name = required(input, "name", 80);
        return db.tx(
                c -> {
                    lock(c, a, tenant);
                    String previous = manageSpace(c, a, tenant, space);
                    update(
                            c,
                            "UPDATE studio_org_space_view SET name=? WHERE id=? AND tenant_id=?",
                            name,
                            space,
                            tenant);
                    new OrgHistory(c, a.userId(), tenant)
                            .unit(space, "space_renamed", previous, name);
                    audit(c, a, "space.renamed", space);
                    return Map.of("ok", true);
                });
    }

    private static final String OTHER_SPACE_ADMIN =
            "SELECT 1 FROM studio_org_space_member_view m JOIN studio_iam_user_view u ON"
                + " u.id=m.user_id AND u.disabled=FALSE JOIN studio_org_tenant_member_view t ON"
                + " t.user_id=m.user_id AND t.enabled=TRUE WHERE m.enabled=TRUE AND m.role='admin'"
                + " AND m.user_id<>?";

    private static void requireOtherAdmin(Connection c, String tenant, String space, String user)
            throws Exception {
        var other =
                space == null
                        ? one(
                                c,
                                "SELECT 1 FROM studio_org_tenant_member_view t JOIN"
                                    + " studio_iam_user_view u ON u.id=t.user_id AND"
                                    + " u.disabled=FALSE WHERE t.role='admin' AND t.enabled=TRUE"
                                    + " AND t.user_id<>? AND t.tenant_id=? LIMIT 1",
                                user,
                                tenant)
                        : one(
                                c,
                                OTHER_SPACE_ADMIN + " AND t.tenant_id=? AND m.space_id=? LIMIT 1",
                                user,
                                tenant,
                                space);
        if (other == null) throw fail(409, "LAST_ADMIN_REQUIRED");
    }

    // Rejoining a tenant restores ordinary memberships only. Older disabled members may still
    // have active administrator rows from before this rule was introduced.
    private static void clearSpaceAdmins(
            Connection c, String tenant, String user, boolean leaving, OrgHistory history)
            throws Exception {
        var memberships =
                rows(
                        c,
                        "SELECT sm.space_id,sm.role,sm.enabled,s.enabled AS space_enabled,EXISTS ("
                                + OTHER_SPACE_ADMIN
                                + " AND t.tenant_id=s.tenant_id AND m.space_id=s.id) AS has_admin"
                                + " FROM studio_org_space_member_view sm JOIN studio_org_space_view"
                                + " s ON s.id=sm.space_id WHERE s.tenant_id=? AND sm.user_id=? AND"
                                + " sm.enabled=TRUE AND sm.role='admin'",
                        user,
                        tenant,
                        user);
        for (var membership : memberships) {
            if (leaving && yes(membership, "space_enabled") && !yes(membership, "has_admin"))
                throw fail(409, "LAST_ADMIN_REQUIRED");
            String space = text(membership, "space_id");
            update(
                    c,
                    "UPDATE studio_org_space_member_view SET role='member' WHERE space_id=? AND"
                        + " user_id=?",
                    space,
                    user);
            history.changed(space, user, membership, "member", true);
        }
    }

    Object setMember(Accounts.Actor a, String tenant, String space, String user, JsonNode input)
            throws Exception {
        fields(input, "role", "enabled");
        String role = Accounts.role(input);
        if (!input.path("enabled").isBoolean()) throw fail(400, "INVALID_ENABLED");
        boolean enabled = input.path("enabled").asBoolean();
        return db.tx(
                c -> {
                    lock(c, a, tenant);
                    if (space == null) tenant(c, a, tenant, true);
                    else manageSpace(c, a, tenant, space);
                    if (one(
                                    c,
                                    "SELECT tm.user_id FROM studio_org_tenant_member_view tm JOIN"
                                            + " studio_iam_user_view u ON u.id=tm.user_id"
                                            + " WHERE tm.tenant_id=? AND tm.user_id=?"
                                            + (enabled ? " AND u.disabled=FALSE" : "")
                                            + (space != null ? " AND tm.enabled=TRUE" : "")
                                            + " FOR UPDATE",
                                    tenant,
                                    user)
                            == null) throw fail(404, "TENANT_MEMBER_NOT_FOUND");
                    String
                            table =
                                    space == null
                                            ? "studio_org_tenant_member_view"
                                            : "studio_org_space_member_view",
                            column = space == null ? "tenant_id" : "space_id",
                            scope = space == null ? tenant : space;
                    var old =
                            one(
                                    c,
                                    "SELECT role,enabled FROM "
                                            + table
                                            + " WHERE "
                                            + column
                                            + "=? AND user_id=?",
                                    scope,
                                    user);
                    if (old != null
                            && yes(old, "enabled")
                            && text(old, "role").equals("admin")
                            && (!enabled || !role.equals("admin"))) {
                        requireOtherAdmin(c, tenant, space, user);
                    }
                    OrgHistory history = new OrgHistory(c, a.userId(), tenant);
                    if (space == null && old != null && yes(old, "enabled") != enabled)
                        clearSpaceAdmins(c, tenant, user, !enabled, history);
                    if (old == null)
                        update(
                                c,
                                "INSERT INTO "
                                        + table
                                        + " ("
                                        + column
                                        + ",user_id,role,enabled) VALUES (?,?,?,?)",
                                scope,
                                user,
                                role,
                                enabled);
                    else
                        update(
                                c,
                                "UPDATE "
                                        + table
                                        + " SET role=?,enabled=? WHERE "
                                        + column
                                        + "=? AND user_id=?",
                                role,
                                enabled,
                                scope,
                                user);
                    history.changed(space, user, old, role, enabled);
                    if (!enabled) RoleAccess.leave(c, a, tenant, space, user);
                    if (space == null) {
                        if (enabled) {
                            var defaultSpace =
                                    one(
                                            c,
                                            "SELECT id FROM studio_org_space_view WHERE tenant_id=?"
                                                + " AND is_default=TRUE",
                                            tenant);
                            if (defaultSpace != null
                                    && one(
                                                    c,
                                                    "SELECT user_id FROM"
                                                        + " studio_org_space_member_view WHERE"
                                                        + " space_id=? AND user_id=?",
                                                    text(defaultSpace, "id"),
                                                    user)
                                            == null) {
                                update(
                                        c,
                                        "INSERT INTO studio_org_space_member_view"
                                                + " (space_id,user_id,role,enabled) VALUES"
                                                + " (?,?,'member',TRUE)",
                                        text(defaultSpace, "id"),
                                        user);
                                history.joined(
                                        text(defaultSpace, "id"), user, "default_join", "member");
                            }
                        }
                    }
                    AccountSecurity.revokeScope(c, a, user, tenant, space, "membership_changed");
                    audit(c, a, "membership.updated", user);
                    return Map.of("ok", true);
                });
    }

    Object addByPhone(Accounts.Actor a, String tenant, JsonNode input) throws Exception {
        fields(input, "phone", "role");
        String phone = Accounts.phone(required(input, "phone", 24)), role = Accounts.role(input);
        return db.tx(
                c -> {
                    lock(c, a, tenant);
                    tenant(c, a, tenant, true);
                    var u =
                            one(
                                    c,
                                    "SELECT id FROM studio_iam_user_view WHERE phone=? AND"
                                            + " disabled=FALSE",
                                    phone);
                    if (u == null) throw fail(404, "ACCOUNT_NOT_FOUND");
                    String user = text(u, "id");
                    if (one(
                                    c,
                                    "SELECT user_id FROM studio_org_tenant_member_view WHERE"
                                        + " tenant_id=? AND user_id=?",
                                    tenant,
                                    user)
                            != null) throw fail(409, "MEMBER_EXISTS");
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view"
                                + " (tenant_id,user_id,role,enabled) VALUES (?,?,?,TRUE)",
                            tenant,
                            user,
                            role);
                    var s =
                            one(
                                    c,
                                    "SELECT id FROM studio_org_space_view WHERE tenant_id=? AND"
                                            + " is_default=TRUE",
                                    tenant);
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view"
                                + " (space_id,user_id,role,enabled) VALUES (?,?,'member',TRUE)",
                            text(s, "id"),
                            user);
                    var history = new OrgHistory(c, a.userId(), tenant);
                    history.joined(null, user, "member_added", role);
                    history.joined(text(s, "id"), user, "default_join", "member");
                    audit(c, a, "member.added", user);
                    return Map.of("ok", true);
                });
    }

    Object createUser(Accounts.Actor a, JsonNode input) throws Exception {
        if (!"admin".equals(a.tenantRole())) throw fail(403, "TENANT_FORBIDDEN");
        fields(input, "phone", "password", "role");
        String phone = Accounts.phone(required(input, "phone", 24)),
                password = secret(input, "password", 128),
                role = Accounts.role(input);
        Passwords.validate(password);
        String hash = Passwords.hash(password);
        return db.tx(
                c -> {
                    lock(c, a, a.tenantId());
                    tenant(c, a, a.tenantId(), true);
                    if (one(c, "SELECT id FROM studio_iam_user_view WHERE phone=?", phone) != null)
                        throw fail(409, "ACCOUNT_EXISTS");
                    String u = id();
                    db.schema.createAccount(
                            c,
                            u,
                            phone,
                            hash,
                            "用户 " + phone.substring(phone.length() - 4),
                            false,
                            System.currentTimeMillis());
                    update(
                            c,
                            "INSERT INTO studio_org_tenant_member_view"
                                + " (tenant_id,user_id,role,enabled) VALUES (?,?,?,TRUE)",
                            a.tenantId(),
                            u,
                            role);
                    var s =
                            one(
                                    c,
                                    "SELECT id FROM studio_org_space_view WHERE tenant_id=? AND"
                                            + " is_default=TRUE",
                                    a.tenantId());
                    update(
                            c,
                            "INSERT INTO studio_org_space_member_view"
                                + " (space_id,user_id,role,enabled) VALUES (?,?,?,TRUE)",
                            text(s, "id"),
                            u,
                            role);
                    var history = new OrgHistory(c, a.userId(), a.tenantId());
                    history.joined(null, u, "account_created", role);
                    history.joined(text(s, "id"), u, "default_join", role);
                    audit(c, a, "account.created", u);
                    return Map.of("id", u);
                });
    }

    Object revokeSessions(Accounts.Actor a, JsonNode input) throws Exception {
        fields(input, "userId");
        String user = required(input, "userId", 64);
        return db.tx(
                c -> {
                    lock(c, a, a.tenantId());
                    manageSpace(c, a, a.tenantId(), a.spaceId());
                    if (one(
                                    c,
                                    "SELECT user_id FROM studio_org_space_member_view WHERE"
                                        + " space_id=? AND user_id=?",
                                    a.spaceId(),
                                    user)
                            == null) throw fail(404, "MEMBER_NOT_FOUND");
                    AccountSecurity.revokeScope(
                            c, a, user, a.tenantId(), a.spaceId(), "admin_revoked");
                    audit(c, a, "sessions.revoked", user);
                    return Map.of("ok", true);
                });
    }

    Object listTenants(Accounts.Actor a) throws Exception {
        return db.read(
                c -> {
                    var current =
                            one(
                                    c,
                                    Accounts.CONTEXT + " AND u.id=? AND t.id=? AND s.id=?",
                                    a.userId(),
                                    a.tenantId(),
                                    a.spaceId());
                    if (current == null
                            || (!yes(current, "platform_admin")
                                    && !RoleAccess.api(c, a, "platform", "platform.tenants.read")))
                        throw fail(403, "PLATFORM_ADMIN_REQUIRED");
                    var items =
                            rows(
                                    c,
                                    "SELECT id,name,enabled,revision,created_at FROM"
                                            + " studio_org_tenant_view ORDER BY created_at");
                    for (var item : items) {
                        item.put("enabled", yes(item, "enabled"));
                        item.put(
                                "createdAt",
                                Instant.ofEpochMilli(number(item, "created_at")).toString());
                    }
                    return Map.of("items", items);
                });
    }

    Object createTenant(Accounts.Actor a, JsonNode input, String key) throws Exception {
        fields(input, "name", "adminUserId", "workspaceName");
        String name = required(input, "name", 120),
                user = required(input, "adminUserId", 64),
                spaceName =
                        input.has("workspaceName") ? required(input, "workspaceName", 80) : "默认空间";
        return db.tx(
                c -> {
                    var admin = WorkspaceScope.lockSession(c, a);
                    if (!yes(admin, "platform_admin")) throw fail(403, "PLATFORM_ADMIN_REQUIRED");
                    return once(
                            c,
                            a,
                            "platform",
                            key,
                            input,
                            () -> {
                                if (one(
                                                c,
                                                "SELECT id FROM studio_iam_user_view WHERE id=? AND"
                                                        + " disabled=FALSE",
                                                user)
                                        == null) throw fail(404, "ACCOUNT_NOT_FOUND");
                                String t = id(), s = id();
                                long now = System.currentTimeMillis();
                                update(
                                        c,
                                        "INSERT INTO studio_org_tenant_view"
                                                + " (id,name,enabled,revision,created_at) VALUES"
                                                + " (?,?,TRUE,1,?)",
                                        t,
                                        name,
                                        now);
                                update(
                                        c,
                                        "INSERT INTO studio_org_space_view"
                                            + " (id,tenant_id,name,is_default,enabled,created_at)"
                                            + " VALUES (?,?,?,TRUE,TRUE,?)",
                                        s,
                                        t,
                                        spaceName,
                                        now);
                                update(
                                        c,
                                        "INSERT INTO studio_org_tenant_member_view"
                                                + " (tenant_id,user_id,role,enabled) VALUES"
                                                + " (?,?,'admin',TRUE)",
                                        t,
                                        user);
                                update(
                                        c,
                                        "INSERT INTO studio_org_space_member_view"
                                                + " (space_id,user_id,role,enabled) VALUES"
                                                + " (?,?,'admin',TRUE)",
                                        s,
                                        user);
                                new OrgHistory(c, a.userId(), t)
                                        .tenantCreated(s, user, name, spaceName);
                                audit(c, a, "tenant.created", t);
                                return Map.of("id", t, "workspaceId", s);
                            });
                });
    }

    interface Mutation {
        Object run() throws Exception;
    }

    private Object once(
            Connection c,
            Accounts.Actor a,
            String scope,
            String key,
            JsonNode input,
            Mutation action)
            throws Exception {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,120}"))
            throw fail(400, "IDEMPOTENCY_KEY_REQUIRED");
        String digest = Passwords.digest(json(input));
        var old =
                one(
                        c,
                        "SELECT digest,response_json FROM studio_biz_request_view WHERE"
                                + " actor_id=? AND scope_id=? AND request_key=?",
                        a.userId(),
                        scope,
                        key);
        if (old != null) {
            if (!text(old, "digest").equals(digest)) throw fail(409, "IDEMPOTENCY_CONFLICT");
            return ConfigurationStore.JSON.readTree(text(old, "response_json"));
        }
        Object result = action.run();
        update(
                c,
                "INSERT INTO studio_biz_request_view"
                    + " (actor_id,scope_id,request_key,digest,response_json) VALUES (?,?,?,?,?)",
                a.userId(),
                scope,
                key,
                digest,
                io.agentstudio.platform.persistence.Jdbc.document(c, json(result)));
        return result;
    }
}
