package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.Jdbc;

import java.sql.Connection;
import java.util.*;

/** Explicit additive grants. Scope IDs come from a live workspace, never from a request body. */
public final class RoleAccess {
    private static final ContractValidator ROLE = new ContractValidator("iam-role.v1.schema.json");
    private final Jdbc db;

    RoleAccess(Jdbc db) {
        this.db = db;
    }

    private static String scope(Actor a, String type) {
        return switch (type) {
            case "platform" -> "global";
            case "tenant" -> a.tenantId();
            case "space" -> a.spaceId();
            default -> throw fail(400, "INVALID_SCOPE");
        };
    }

    private static void manage(Connection c, Actor actor, String type) throws Exception {
        one(c, "SELECT id FROM studio_org_tenant_view WHERE id=? FOR UPDATE", actor.tenantId());
        var ctx = WorkspaceScope.lockSession(c, actor);
        boolean allowed =
                switch (type) {
                    case "platform" -> yes(ctx, "platform_admin");
                    case "tenant" -> "admin".equals(text(ctx, "tenant_role"));
                    case "space" ->
                            "admin".equals(text(ctx, "space_role"))
                                    || "admin".equals(text(ctx, "tenant_role"));
                    default -> false;
                };
        if (!allowed) throw fail(403, "ROLE_ADMIN_REQUIRED");
    }

    private static final String GRANTS =
            " FROM studio_iam_user_role ur JOIN studio_iam_role r ON r.role_id=ur.role_id AND"
                + " r.is_deleted=0 JOIN studio_iam_role_permission rp ON rp.role_id=r.role_id JOIN"
                + " studio_iam_permission p ON p.permission_code=rp.permission_code";
    private static final String ACTIVE =
            " WHERE ur.user_id=? AND ur.is_revoked=0 AND ((r.scope_type='platform' AND"
                    + " r.scope_id='global') OR (r.scope_type='tenant' AND r.scope_id=?) OR"
                    + " (r.scope_type='space' AND r.scope_id=?))";

    static boolean api(Connection c, Actor a, String type, String code) throws Exception {
        WorkspaceScope.access(c, a);
        return one(
                        c,
                        "SELECT 1"
                                + GRANTS
                                + ACTIVE
                                + " AND r.scope_type=? AND p.permission_type='api'"
                                + " AND p.permission_code=? LIMIT 1",
                        a.userId(),
                        a.tenantId(),
                        a.spaceId(),
                        type,
                        code)
                != null;
    }

    public static boolean canEditPrompt(Connection c, Actor actor, String id) throws Exception {
        // Caller holds the workspace write lock and has resolved this exact live prompt.
        return one(
                        c,
                        "SELECT 1"
                                + GRANTS
                                + " JOIN studio_iam_resource_grant g ON g.role_id=r.role_id"
                                + " AND g.permission_code=rp.permission_code"
                                + ACTIVE
                                + " AND r.scope_type='space' AND p.permission_type='resource' AND"
                                + " p.permission_code='prompt.edit' AND g.resource_id=? LIMIT 1",
                        actor.userId(),
                        actor.tenantId(),
                        actor.spaceId(),
                        id)
                != null;
    }

    Object mine(Actor actor) throws Exception {
        return db.read(
                c -> {
                    WorkspaceScope.access(c, actor);
                    var grants =
                            rows(
                                    c,
                                    "SELECT"
                                        + " r.role_id,r.scope_type,p.permission_code,p.permission_type,p.target_key,g.resource_id"
                                            + GRANTS
                                            + " LEFT JOIN studio_iam_resource_grant g ON"
                                            + " g.role_id=r.role_id AND"
                                            + " g.permission_code=p.permission_code"
                                            + ACTIVE
                                            + " ORDER BY r.role_id,p.permission_code,g.resource_id",
                                    actor.userId(),
                                    actor.tenantId(),
                                    actor.spaceId());
                    var menus =
                            grants.stream()
                                    .filter(r -> "menu".equals(text(r, "permission_type")))
                                    .map(r -> text(r, "target_key"))
                                    .distinct()
                                    .toList();
                    return Map.of("customGrants", grants, "customMenus", menus);
                });
    }

    /** Scoped auditors see role definitions without account or resource identifiers. */
    Object review(Actor actor, String type) throws Exception {
        String scopeId = scope(actor, type);
        return db.tx(
                c -> {
                    if (!api(c, actor, type, type + ".roles.review"))
                        throw fail(403, "ROLE_REVIEW_FORBIDDEN");
                    var result = new ArrayList<Map<String, Object>>();
                    var byId = new LinkedHashMap<String, Set<String>>();
                    for (var row :
                            rows(
                                    c,
                                    "SELECT r.role_id,r.role_name,p.permission_code FROM"
                                        + " studio_iam_role r LEFT JOIN studio_iam_role_permission"
                                        + " p ON p.role_id=r.role_id WHERE r.scope_type=? AND"
                                        + " r.scope_id=? AND r.is_deleted=0 ORDER BY"
                                        + " r.role_name,r.role_id,p.permission_code",
                                    type,
                                    scopeId)) {
                        var permissions =
                                byId.computeIfAbsent(
                                        text(row, "role_id"),
                                        key -> {
                                            Set<String> codes = new LinkedHashSet<>();
                                            result.add(
                                                    Map.of(
                                                            "name",
                                                            text(row, "role_name"),
                                                            "permissions",
                                                            codes));
                                            return codes;
                                        });
                        if (row.get("permission_code") != null)
                            permissions.add(text(row, "permission_code"));
                    }
                    return Map.of("scope", type, "items", result);
                });
    }

    Object list(Actor a, String type) throws Exception {
        String scopeId = scope(a, type);
        return db.tx(
                c -> {
                    manage(c, a, type);
                    String where = " WHERE r.scope_type=? AND r.scope_id=? AND r.is_deleted=0";
                    return Map.of(
                            "roles",
                            rows(
                                    c,
                                    "SELECT r.role_id,r.role_name FROM studio_iam_role r" + where,
                                    type,
                                    scopeId),
                            "permissions",
                            rows(
                                    c,
                                    "SELECT r.role_id,p.permission_code FROM studio_iam_role r JOIN"
                                            + " studio_iam_role_permission p ON p.role_id=r.role_id"
                                            + where,
                                    type,
                                    scopeId),
                            "resources",
                            rows(
                                    c,
                                    "SELECT r.role_id,g.resource_id,g.permission_code FROM"
                                        + " studio_iam_role r JOIN studio_iam_resource_grant g ON"
                                        + " g.role_id=r.role_id"
                                            + where,
                                    type,
                                    scopeId),
                            "assignments",
                            rows(
                                    c,
                                    "SELECT r.role_id,u.user_id FROM studio_iam_role r JOIN"
                                            + " studio_iam_user_role u ON u.role_id=r.role_id AND"
                                            + " u.is_revoked=0"
                                            + where,
                                    type,
                                    scopeId));
                });
    }

    Object create(Actor actor, JsonNode input) throws Exception {
        if (!ROLE.valid(input)) throw fail(400, "INVALID_ROLE_DEFINITION");
        String type = required(input, "scope", 16), name = required(input, "name", 80), role = id();
        return db.tx(
                c -> {
                    manage(c, actor, type);
                    try {
                        update(
                                c,
                                "INSERT INTO studio_iam_role"
                                    + " (role_id,scope_type,scope_id,role_name,created_by,is_deleted)"
                                    + " VALUES (?,?,?,?,?,0)",
                                role,
                                type,
                                scope(actor, type),
                                name,
                                actor.userId());
                    } catch (java.sql.SQLIntegrityConstraintViolationException conflict) {
                        throw fail(409, "ROLE_NAME_EXISTS");
                    }
                    for (var permission : input.path("permissions")) {
                        if (one(
                                        c,
                                        "SELECT permission_code FROM studio_iam_permission WHERE"
                                            + " permission_code=?",
                                        permission.asText())
                                == null) throw fail(400, "UNKNOWN_PERMISSION");
                        if (update(
                                        c,
                                        "INSERT INTO studio_iam_role_permission"
                                                + " (role_id,permission_code) VALUES (?,?)",
                                        role,
                                        permission.asText())
                                != 1) throw fail(400, "UNKNOWN_PERMISSION");
                    }
                    for (var id : input.path("resourceIds")) {
                        if (one(
                                        c,
                                        "SELECT id FROM studio_res_item_view WHERE id=? AND"
                                            + " tenant_id=? AND space_id=? AND kind='prompt' AND"
                                            + " deleted=FALSE FOR UPDATE",
                                        id.asText(),
                                        actor.tenantId(),
                                        actor.spaceId())
                                == null) throw fail(403, "RESOURCE_FORBIDDEN");
                        update(
                                c,
                                "INSERT INTO studio_iam_resource_grant"
                                        + " (role_id,resource_id,permission_code) VALUES"
                                        + " (?,?,'prompt.edit')",
                                role,
                                id.asText());
                    }
                    DelegatedResources.grant(c, actor, role, input.path("resourceGrants"));
                    log(c, actor, role, null, "created");
                    return Map.of("roleId", role);
                });
    }

    private static void log(Connection c, Actor actor, String role, String subject, String action)
            throws Exception {
        update(
                c,
                "INSERT INTO studio_iam_grant_log (role_id,actor_id,subject_id,action_code) VALUES"
                        + " (?,?,?,?)",
                role,
                actor.userId(),
                subject,
                action);
        audit(c, actor, "role." + action, role);
    }

    Object change(Actor a, String type, String role, String subject, boolean grant)
            throws Exception {
        String scopeId = scope(a, type);
        return db.tx(
                c -> {
                    manage(c, a, type);
                    if (one(
                                    c,
                                    "SELECT id FROM studio_iam_role WHERE role_id=? AND"
                                            + " scope_type=? AND scope_id=? AND is_deleted=0 FOR"
                                            + " UPDATE",
                                    role,
                                    type,
                                    scopeId)
                            == null) throw fail(404, "ROLE_NOT_FOUND");
                    if (subject == null) {
                        update(c, "UPDATE studio_iam_role SET is_deleted=1 WHERE role_id=?", role);
                        log(c, a, role, null, "disabled");
                    } else if (grant) {
                        var user =
                                switch (type) {
                                    case "platform" ->
                                            one(
                                                    c,
                                                    "SELECT id FROM studio_iam_user_view WHERE id=? AND"
                                                            + " disabled=FALSE",
                                                    subject);
                                    case "tenant" ->
                                            one(
                                                    c,
                                                    "SELECT u.id FROM studio_iam_user_view u JOIN"
                                                        + " studio_org_tenant_member_view m ON"
                                                        + " m.user_id=u.id WHERE u.id=? AND"
                                                        + " u.disabled=FALSE AND m.tenant_id=? AND"
                                                        + " m.enabled=TRUE",
                                                    subject,
                                                    scopeId);
                                    default ->
                                            one(
                                                    c,
                                                    Accounts.CONTEXT
                                                            + " AND u.id=? AND t.id=? AND s.id=?",
                                                    subject,
                                                    a.tenantId(),
                                                    scopeId);
                                };
                        if (user == null) throw fail(403, "ROLE_SUBJECT_FORBIDDEN");
                        var old =
                                one(
                                        c,
                                        "SELECT is_revoked FROM studio_iam_user_role WHERE"
                                                + " role_id=? AND user_id=?",
                                        role,
                                        subject);
                        if (old == null)
                            update(
                                    c,
                                    "INSERT INTO studio_iam_user_role"
                                            + " (role_id,user_id,granted_by,is_revoked) VALUES"
                                            + " (?,?,?,0)",
                                    role,
                                    subject,
                                    a.userId());
                        else if (yes(old, "is_revoked"))
                            update(
                                    c,
                                    "UPDATE studio_iam_user_role SET is_revoked=0,granted_by=?"
                                            + " WHERE role_id=? AND user_id=?",
                                    a.userId(),
                                    role,
                                    subject);
                        else return Map.of("ok", true);
                        log(c, a, role, subject, "granted");
                    } else if (update(
                                    c,
                                    "UPDATE studio_iam_user_role SET is_revoked=1 WHERE role_id=?"
                                            + " AND user_id=? AND is_revoked=0",
                                    role,
                                    subject)
                            > 0) log(c, a, role, subject, "revoked");
                    return Map.of("ok", true);
                });
    }

    static void leave(Connection c, Actor a, String tenant, String space, String subject)
            throws Exception {
        String condition =
                space == null
                        ? "((r.scope_type='tenant' AND r.scope_id=?) OR (r.scope_type='space' AND"
                                + " r.scope_id IN (SELECT id FROM studio_org_space_view WHERE"
                                + " tenant_id=?)))"
                        : "(r.scope_type='space' AND r.scope_id=?)";
        Object[] args =
                space == null
                        ? new Object[] {subject, tenant, tenant}
                        : new Object[] {subject, space};
        for (var row :
                rows(
                        c,
                        "SELECT u.role_id FROM studio_iam_user_role u JOIN studio_iam_role r ON"
                                + " r.role_id=u.role_id WHERE u.user_id=? AND u.is_revoked=0 AND "
                                + condition,
                        args)) {
            String role = text(row, "role_id");
            update(
                    c,
                    "UPDATE studio_iam_user_role SET is_revoked=1 WHERE role_id=? AND user_id=?",
                    role,
                    subject);
            log(c, a, role, subject, "member_disabled");
        }
    }
}
