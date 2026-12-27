package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.*;

import java.sql.Connection;
import java.time.Instant;
import java.util.*;

/** Page owned keys first. Load only the application labels for that page, never credential digests. */
public final class AgentKeyDirectory {
    private AgentKeyDirectory() {}

    public record Query(int page, int pageSize, String search, String status) {}

    public record Page(List<Map<String, Object>> rows, long total) {}

    private static final String APPLICATIONS = """
            FROM studio_agent_app_view a JOIN studio_agent_config_view cfg
              ON a.tenant_id=cfg.tenant_id AND a.workspace_id=cfg.workspace_id
             AND a.agent_id=cfg.agent_id AND a.current_revision=cfg.revision
            WHERE a.tenant_id=? AND a.workspace_id=? AND a.created_by=?
            """;

    private static final String KEYS = """
            FROM studio_res_item_view r JOIN studio_res_version_view v
              ON v.resource_id=r.id AND v.revision=r.revision
            JOIN studio_value_node nm ON nm.root_id=v.body_json AND nm.parent_id=v.body_json
             AND nm.field_name='name'
            JOIN studio_value_node expiry ON expiry.root_id=v.body_json AND expiry.parent_id=v.body_json
             AND expiry.field_name='expiresAt'
            JOIN studio_value_node revoked ON revoked.root_id=v.body_json AND revoked.parent_id=v.body_json
             AND revoked.field_name='revokedAt'
            LEFT JOIN studio_value_node used_at ON used_at.root_id=v.body_json AND used_at.parent_id=v.body_json
             AND used_at.field_name='lastUsedAt'
            WHERE r.kind='api-key' AND r.deleted=FALSE AND r.tenant_id=? AND r.space_id=? AND r.owner_id=?
            """;

    private static final String GRANTS = """
            FROM studio_value_node apps JOIN studio_value_node permitted
              ON permitted.parent_id=apps.id AND permitted.root_id=apps.root_id AND permitted.value_type='string'
            LEFT JOIN studio_agent_app_view a ON a.agent_id=permitted.value_text
             AND a.tenant_id=? AND a.workspace_id=? AND a.created_by=?
            LEFT JOIN studio_agent_config_view cfg ON a.tenant_id=cfg.tenant_id AND a.workspace_id=cfg.workspace_id
             AND a.agent_id=cfg.agent_id AND a.current_revision=cfg.revision
            WHERE apps.parent_id=apps.root_id AND apps.field_name='applicationIds' AND apps.value_type='array'
            """;

    private static List<Object> owner(AuditActor actor) {
        return new ArrayList<>(List.of(actor.tenantId(), actor.spaceId(), actor.userId()));
    }

    public static Page options(Connection c, AuditActor actor, Query query) throws Exception {
        var args = owner(actor);
        var filter = APPLICATIONS;
        if (!query.search().isEmpty()) {
            filter += " AND LOCATE(?,LOWER(cfg.agent_name))>0";
            args.add(query.search());
        }
        return page(c, query, "a.agent_id AS id,COALESCE(cfg.agent_name,a.agent_id) AS name",
                filter, "cfg.agent_name,a.agent_id", args);
    }

    public static Page keys(Connection c, AuditActor actor, Query query) throws Exception {
        var args = owner(actor);
        var filter = KEYS;
        if (!query.search().isEmpty()) {
            filter += " AND (LOCATE(?,LOWER(nm.value_text))>0 OR EXISTS (SELECT 1 " + GRANTS
                    + " AND apps.root_id=v.body_json AND LOCATE(?,LOWER(cfg.agent_name))>0))";
            args.add(query.search());
            args.addAll(owner(actor));
            args.add(query.search());
        }
        if ("revoked".equals(query.status())) {
            filter += " AND revoked.value_type='string'";
        } else if (!query.status().isEmpty()) {
            // Stored UTC instants have an optional fraction, so compare without their final Z.
            filter += " AND revoked.value_type='null'";
            filter += "active".equals(query.status())
                    ? " AND (expiry.value_type='null' OR REPLACE(expiry.value_text,'Z','')>?)"
                    : " AND expiry.value_type='string' AND REPLACE(expiry.value_text,'Z','')<=?";
            args.add(Instant.now().toString().replace("Z", ""));
        }
        return page(c, query, """
                r.id,r.revision,r.created_at,r.owner_id,r.api_key_requests_per_second,
                v.id AS version_id,v.created_at AS version_time,v.body_json AS value_root,
                nm.value_text AS name,expiry.value_text AS expires_at,revoked.value_text AS revoked_at,
                used_at.value_text AS last_used_at
                """, filter, "r.created_at DESC,r.id DESC", args);
    }

    private static Page page(Connection c, Query query, String columns, String filter, String order,
            List<Object> args) throws Exception {
        String sql = "SELECT " + columns + ",COUNT(*) OVER() AS total " + filter + " ORDER BY " + order;
        var data = PlatformOrm.page(c, sql, args, (query.page() - 1L) * query.pageSize(), query.pageSize());
        if (!data.isEmpty()) return new Page(data, number(data.get(0), "total"));
        long total = query.page() == 1 ? 0
                : number(one(c, "SELECT COUNT(*) AS total " + filter, args.toArray()), "total");
        return new Page(data, total);
    }

    public static Map<Long, Map<String, String>> applications(Connection c, AuditActor actor, Page page)
            throws Exception {
        if (page.rows().isEmpty()) return Map.of();
        var args = owner(actor);
        var result = new HashMap<Long, Map<String, String>>();
        for (var row : page.rows()) args.add(number(row, "value_root"));
        var slots = String.join(",", Collections.nCopies(page.rows().size(), "?"));
        String sql = "SELECT apps.root_id,permitted.value_text AS application_id,cfg.agent_name " + GRANTS
                + " AND apps.root_id IN (" + slots + ") ORDER BY apps.root_id,permitted.position_no";
        for (var row : rows(c, sql, args.toArray())) {
            String id = text(row, "application_id");
            result.computeIfAbsent(number(row, "root_id"), ignored -> new LinkedHashMap<>())
                    .put(id, row.get("agent_name") == null ? id : text(row, "agent_name"));
        }
        return result;
    }
}
