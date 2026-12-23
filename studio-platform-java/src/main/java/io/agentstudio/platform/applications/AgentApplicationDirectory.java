package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.persistence.PlatformOrm;
import io.agentstudio.platform.validation.DirectoryPageSize;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;

/** Owner-scoped playground pages. Resolve only the current page's immutable configurations. */
final class AgentApplicationDirectory {
    private static final ContractValidator QUERY =
            new ContractValidator("agent-directory.v1.schema.json", "applicationQuery");

    static final String CURRENT_DRAFT = """
            studio_agent_app_view a JOIN studio_agent_config_view r
              ON a.agent_id=r.agent_id AND a.tenant_id=r.tenant_id
              AND a.workspace_id=r.workspace_id AND a.current_revision=r.revision
            """;
    static final String PUBLICATION_COLUMNS = """
            , (SELECT MAX(pub.version_number) FROM studio_agent_release_view pub
               WHERE pub.tenant_id=a.tenant_id AND pub.space_id=a.workspace_id
                 AND pub.user_id=a.created_by AND pub.agent_id=a.agent_id) AS latest_version,
              d.id AS deployment_id,d.revision AS pointer_revision,d.release_id,d.previous_release_id,
              p.version_number AS published_version,p.configuration_revision
            """;
    static final String PUBLICATION_JOINS = """
             LEFT JOIN studio_agent_deployment_view d
               ON d.tenant_id=a.tenant_id AND d.space_id=a.workspace_id
               AND d.user_id=a.created_by AND d.agent_id=a.agent_id
             LEFT JOIN studio_agent_release_view p
               ON p.id=d.release_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id
               AND p.user_id=d.user_id AND p.agent_id=d.agent_id
            """;

    private AgentApplicationDirectory() {}

    static ObjectNode list(Jdbc db, WorkspaceScope scope, Map<String, String> query) throws Exception {
        var input = JSON.createObjectNode();
        query.forEach((key, value) -> {
            if (key.equals("page") || key.equals("pageSize")) {
                if (!value.matches("[1-9][0-9]{0,5}")) throw fail(400, "INVALID_APPLICATION_PAGE");
                int n = Integer.parseInt(value);
                if (n > (key.equals("page") ? 100000 : DirectoryPageSize.MAX)) throw fail(400, "INVALID_APPLICATION_PAGE");
                input.put(key, n);
            } else input.put(key, value);
        });
        if (!QUERY.valid(input)) throw fail(400, "INVALID_APPLICATION_QUERY");
        return db.read(c -> read(c, scope, input));
    }

    private static ObjectNode read(Connection c, WorkspaceScope scope, ObjectNode input) throws Exception {
        int page = input.path("page").asInt(1);
        int size = input.path("pageSize").asInt(DirectoryPageSize.DEFAULT);
        var args = new ArrayList<Object>();
        long now = System.currentTimeMillis();
        // Keep all filters on the LEFT JOIN so an authorized empty directory retains its scope row.
        String from = " FROM (" + scope.authority(args, now) + ") sc LEFT JOIN ("
                + CURRENT_DRAFT + PUBLICATION_JOINS + """
                ) ON a.tenant_id=sc.tenant_id AND a.workspace_id=sc.space_id
                  AND a.created_by=sc.user_id
                """;
        // This store only has native applications. Status mirrors AgentPublications.applySummary.
        if (!"native".equals(input.path("source").asText("native"))) from += " AND 1=0";
        from += switch (input.path("status").asText("all")) {
            case "published" -> " AND p.version_number IS NOT NULL AND p.configuration_revision=r.revision";
            case "pending_publish" -> " AND (p.version_number IS NULL OR p.configuration_revision<>r.revision)";
            case "archived" -> " AND 1=0";
            default -> "";
        };
        String search = input.path("search").asText("").strip().toLowerCase(Locale.ROOT);
        if (!search.isEmpty()) {
            from += """
                     AND (LOCATE(?, LOWER(r.agent_name))>0 OR EXISTS (
                       SELECT 1 FROM studio_value_node presentation
                       JOIN studio_value_node goal ON goal.parent_id=presentation.id AND goal.field_name='goal'
                       WHERE presentation.parent_id=r.definition_json AND presentation.field_name='presentation'
                         AND LOCATE(?, LOWER(goal.value_text))>0))
                    """;
            args.add(search);
            args.add(search);
        }
        String order = "name".equals(input.path("sort").asText())
                ? " ORDER BY LOWER(r.agent_name),r.agent_id"
                : " ORDER BY r.created_at DESC,r.agent_id DESC";
        String sql = """
                SELECT sc.last_seen,r.agent_id,r.revision,r.definition_json,r.content_sha256,r.created_at,
                  COUNT(r.agent_id) OVER () AS total
                """ + PUBLICATION_COLUMNS + from + order;
        var records = PlatformOrm.page(c, sql, args, (long) (page - 1) * size, size);
        var result = JSON.createObjectNode().put("page", page).put("pageSize", size).putNull("nextCursor");
        var items = result.putArray("items");
        // Past the last page a window has no row. Re-check scope and count without loading bodies.
        if (page > 1 && records.isEmpty()) {
            var totals = rows(c, "SELECT sc.last_seen,COUNT(r.agent_id) AS total" + from
                    + " GROUP BY sc.last_seen", args.toArray());
            scope.verify(c, totals, now);
            return result.put("total", number(totals.get(0), "total"));
        }
        scope.verify(c, records, now);
        for (var row : records) {
            if (row.get("agent_id") == null) continue;
            var summary = AgentApplicationsApi.summary(AgentApplicationsApi.saved(row));
            AgentPublications.applySummary(summary, row);
            items.add(summary);
        }
        return result.put("total", number(records.get(0), "total"));
    }
}
