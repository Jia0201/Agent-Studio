package io.agentstudio.platform.identity;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.persistence.Jdbc;

import java.sql.Connection;
import java.time.Instant;
import java.util.Map;

/**
 * Only publication metadata is shareable. Never substitute a resource owner's identity for the
 * caller.
 */
public enum DelegatedResources {
    AGENT("agent", null),
    SKILL("skill", "agent-resource"),
    MCP("mcp", "mcp-workspace"),
    EXPERIENCE("experience", "experience");

    private final String kind;
    private final String storageKind;

    DelegatedResources(String kind, String storageKind) {
        this.kind = kind;
        this.storageKind = storageKind;
    }

    private String permission() {
        return kind + ".summary.read";
    }

    static void grant(Connection c, Actor owner, String role, JsonNode groups) throws Exception {
        for (var type : values()) {
            JsonNode ids = groups.path(type.kind);
            if (ids.isMissingNode()) continue;
            if (one(
                            c,
                            "SELECT permission_code FROM studio_iam_permission"
                                    + " WHERE permission_code=? AND permission_type='resource'",
                            type.permission())
                    == null) throw fail(400, "UNKNOWN_PERMISSION");
            update(
                    c,
                    "INSERT INTO studio_iam_role_permission (role_id,permission_code) VALUES (?,?)",
                    role,
                    type.permission());
            for (var id : ids) {
                type.target(c, owner, id.asText(), owner.userId());
                update(
                        c,
                        "INSERT INTO studio_iam_resource_grant"
                                + " (role_id,resource_id,permission_code) VALUES (?,?,?)",
                        role,
                        id.asText(),
                        type.permission());
            }
        }
    }

    private Map<String, Object> target(Connection c, Actor a, String resource, String owner)
            throws Exception {
        if (this == AGENT) {
            if (one(
                            c,
                            "SELECT agent_id FROM studio_agent_app_view WHERE tenant_id=? AND"
                                    + " workspace_id=? AND agent_id=? AND created_by=?",
                            a.tenantId(),
                            a.spaceId(),
                            resource,
                            owner)
                    == null) throw fail(403, "RESOURCE_FORBIDDEN");
            return null;
        }
        String projection =
                switch (this) {
                    case SKILL -> "SELECT d.version_id FROM studio_skill_detail d";
                    case MCP -> "SELECT d.version_id FROM studio_mcp_detail d";
                    case EXPERIENCE ->
                            "SELECT d.version_id,d.is_enabled,d.publication_no,d.published_ms FROM"
                                    + " studio_experience_app d";
                    default -> throw fail(403, "RESOURCE_FORBIDDEN");
                };
        var row =
                one(
                        c,
                        projection
                                + " JOIN studio_res_version_view v ON v.id=d.version_id JOIN"
                                + " studio_res_item_view r ON r.id=v.resource_id AND"
                                + " r.revision=v.revision WHERE r.tenant_id=? AND r.space_id=? AND"
                                + " r.id=? AND r.owner_id=? AND r.kind=? AND r.deleted=FALSE",
                        a.tenantId(),
                        a.spaceId(),
                        resource,
                        owner,
                        storageKind);
        if (row == null) throw fail(403, "RESOURCE_FORBIDDEN");
        return row;
    }

    /**
     * The same active role must carry both the route permission and this typed, explicit target.
     */
    public JsonNode summary(Jdbc db, Actor a, String resource) throws Exception {
        return db.tx(
                c -> {
                    WorkspaceScope.access(c, a);
                    var grant =
                            one(
                                    c,
                                    "SELECT r.created_by FROM studio_iam_user_role u JOIN"
                                        + " studio_iam_role r ON r.role_id=u.role_id AND"
                                        + " r.scope_type='space' AND r.scope_id=? AND"
                                        + " r.is_deleted=0 JOIN studio_iam_role_permission api ON"
                                        + " api.role_id=r.role_id JOIN studio_iam_permission p ON"
                                        + " p.permission_code=api.permission_code AND"
                                        + " p.permission_type='api' JOIN studio_iam_role_permission"
                                        + " rp ON rp.role_id=r.role_id JOIN"
                                        + " studio_iam_resource_grant g ON g.role_id=r.role_id AND"
                                        + " g.permission_code=rp.permission_code JOIN"
                                        + " studio_iam_permission q ON"
                                        + " q.permission_code=g.permission_code AND"
                                        + " q.permission_type='resource' WHERE u.user_id=? AND"
                                        + " u.is_revoked=0 AND api.permission_code=? AND"
                                        + " g.permission_code=? AND g.resource_id=? LIMIT 1",
                                    a.spaceId(),
                                    a.userId(),
                                    "space." + permission(),
                                    permission(),
                                    resource);
                    if (grant == null) throw fail(403, "RESOURCE_FORBIDDEN");
                    String owner = text(grant, "created_by");
                    var target = target(c, a, resource, owner);
                    ObjectNode result =
                            com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                                    .objectNode()
                                    .put("kind", kind)
                                    .put("resourceId", resource);
                    ArrayNode items = result.putArray("items");
                    switch (this) {
                        case AGENT -> {
                            for (var row :
                                    rows(
                                            c,
                                            "SELECT version_number,created_at FROM"
                                                    + " studio_agent_release_view WHERE tenant_id=?"
                                                    + " AND space_id=? AND user_id=? AND agent_id=?"
                                                    + " ORDER BY version_number DESC",
                                            a.tenantId(),
                                            a.spaceId(),
                                            owner,
                                            resource)) {
                                item(items, row, "version_number", "created_at");
                            }
                        }
                        case SKILL -> {
                            for (var row :
                                    rows(
                                            c,
                                            "SELECT v.revision,v.created_at FROM"
                                                + " studio_res_version_view v JOIN"
                                                + " studio_skill_detail d ON d.version_id=v.id JOIN"
                                                + " studio_res_item_view r ON r.id=v.resource_id"
                                                + " WHERE r.id=? AND r.tenant_id=? AND r.space_id=?"
                                                + " AND r.owner_id=? AND r.kind='agent-resource'"
                                                + " AND r.deleted=FALSE ORDER BY v.revision DESC",
                                            resource,
                                            a.tenantId(),
                                            a.spaceId(),
                                            owner)) {
                                item(items, row, "revision", "created_at");
                            }
                        }
                        case MCP -> {
                            for (var row :
                                    rows(
                                            c,
                                            "SELECT d.publication_no,v.created_at FROM"
                                                + " studio_mcp_detail d JOIN"
                                                + " studio_res_version_view v ON v.id=d.version_id"
                                                + " JOIN studio_res_item_view r ON"
                                                + " r.id=v.resource_id AND r.revision=v.revision"
                                                + " WHERE d.workspace_id=? AND d.publication_no IS"
                                                + " NOT NULL AND r.kind='mcp-workspace-publication'"
                                                + " AND r.tenant_id=? AND r.space_id=? AND"
                                                + " r.owner_id=? AND r.deleted=FALSE ORDER BY"
                                                + " d.publication_no DESC",
                                            resource,
                                            a.tenantId(),
                                            a.spaceId(),
                                            owner)) {
                                item(items, row, "publication_no", "created_at");
                            }
                        }
                        case EXPERIENCE -> {
                            result.put("enabled", yes(target, "is_enabled"));
                            if (target.get("publication_no") != null)
                                item(items, target, "publication_no", "published_ms");
                        }
                    }
                    return result;
                });
    }

    private static void item(
            ArrayNode items, Map<String, Object> row, String version, String time) {
        var item = items.addObject().put("version", Long.toString(number(row, version)));
        if (row.get(time) == null) item.putNull("publishedAt");
        else item.put("publishedAt", Instant.ofEpochMilli(number(row, time)).toString());
    }
}
