package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.WorkspaceScope;
import io.agentstudio.platform.persistence.PlatformOrm;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.Locale;

/** Projections of the workspace directories for agent tools. Never expose resource documents to the model. */
public final class WorkspaceTools {
    private static final int SIZE = 12;
    private final Resources resources;

    public WorkspaceTools(Resources resources) {
        this.resources = resources;
    }

    public JsonNode read(JsonNode source, JsonNode request) throws Exception {
        for (String field : List.of("tenantId", "workspaceId", "userId"))
            if (!source.path(field).isTextual() || !source.path(field).equals(request.path(field)))
                throw fail(403, "WORKSPACE_FORBIDDEN");
        var principal = new WorkspacePrincipal(source.get("tenantId").asText(), source.get("workspaceId").asText(),
                source.get("userId").asText());
        var actor = new ExecutionResources(resources).actor(principal);
        String tool = request.path("tool").asText();
        int page = request.at("/arguments/page").asInt(1);
        String query = request.at("/arguments/query").asText("").strip().toLowerCase(Locale.ROOT);
        var output = JSON.createObjectNode().put("page", page).put("pageSize", SIZE);
        var items = output.putArray("items");
        int offset = (page - 1) * SIZE;
        if ("studio_list_models".equals(tool)) {
            var catalog = new AgentModelCatalog(resources.privateLists(
                    WorkspaceScope.member(actor), "provider", "credential", "deployment"), resources.sessionMode);
            int count = 0;
            for (var model : catalog.models) {
                String label = model.path("name").asText() + " " + model.path("model").asText();
                if (!label.toLowerCase(Locale.ROOT).contains(query)) continue;
                if (count++ < offset || items.size() == SIZE) continue;
                ObjectNode item = model.deepCopy();
                item.set("deploymentId", item.remove("id"));
                items.add(item);
            }
            return output.put("scope", "可配置的对话模型").put("total", count);
        }
        String pattern = "%" + query.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        if ("studio_list_cards".equals(tool)) {
            var params = new ArrayList<Object>();
            var sql = A2uiCardDirectory.publishedNames(actor, params);
            params.add(pattern);
            return page(output, sql, params, (item, row) -> item.put("cardId", text(row, "id"))
                    .put("category", text(row, "category")));
        }
        if ("studio_list_knowledge".equals(tool)) {
            return page(output, KNOWLEDGE, List.of(actor.tenantId(), actor.spaceId(), pattern),
                    (item, row) -> item.put("id", text(row, "id"))
                            .put("revision", Long.toString(number(row, "revision"))));
        }
        var directory = switch (tool) {
            case "studio_list_skills" -> new Directory(
                    "JOIN studio_skill_detail sk ON sk.version_id=v.id",
                    SkillWorkspaceApi.ELIGIBLE + " AND r.owner_id=?",
                    "sk.skill_name", "sk.publish_state", "sk.skill_id", "sk.published_revision", "skillVersionId");
            case "studio_list_mcp" -> new Directory(
                    "JOIN studio_mcp_detail mc ON mc.version_id=v.id",
                    "r.kind='mcp-workspace' AND r.owner_id=?",
                    "mc.config_name", "mc.publish_state", "mc.published_resource_id", "mc.published_revision",
                    "mcpConnectionId");
            case "studio_list_prompts" -> new Directory(
                    "JOIN studio_value_node n ON n.parent_id=v.body_json AND n.field_name='name'",
                    "r.kind='prompt'", "n.value_text", "'workspace'", null, null, null);
            default -> throw fail(400, "INVALID_WORKSPACE_QUERY");
        };
        if (directory.mount == null) output.put("scope", "空间提示词模板，未标记内置来源");
        var params = new ArrayList<Object>(List.of(actor.tenantId(), actor.spaceId()));
        if (directory.mount != null) params.add(actor.userId());
        params.add(pattern);
        return page(output, directory.select(), params, (item, row) -> {
            item.put("status", text(row, "state_code"));
            if (directory.mount != null && row.get("mount_id") != null)
                item.put(directory.mount, text(row, "mount_id"));
        });
    }

    private ObjectNode page(ObjectNode output, String sql, List<?> params,
            BiConsumer<ObjectNode, Map<String, Object>> project) throws Exception {
        int page = output.get("page").intValue();
        return resources.db.read(c -> {
            var rows = PlatformOrm.page(c, sql, params, (long) (page - 1) * SIZE, SIZE);
            if (rows.isEmpty() && page > 1) {
                var first = PlatformOrm.page(c, sql, params, 0, 1);
                return output.put("total", first.isEmpty() ? 0 : number(first.get(0), "total"));
            }
            for (var row : rows)
                project.accept(output.withArray("items").addObject().put("name", text(row, "label")), row);
            return output.put("total", rows.isEmpty() ? 0 : number(rows.get(0), "total"));
        });
    }

    // Like KnowledgeService.catalog, the current details supply the display name, never the binding revision.
    private static final String KNOWLEDGE = """
            SELECT b.id,b.revision,COALESCE(d.value_text,n.value_text) AS label,COUNT(*) OVER() AS total
              FROM studio_res_item_view b
              JOIN studio_res_version_view v ON v.resource_id=b.id AND v.revision=b.revision
              JOIN studio_value_node n ON n.parent_id=v.body_json AND n.field_name='name'
              LEFT JOIN studio_res_item_view mi ON mi.id=CONCAT('kbm-',b.id)
                AND mi.kind='knowledge-details' AND mi.tenant_id=b.tenant_id
                AND mi.space_id=b.space_id AND mi.deleted=FALSE
              LEFT JOIN studio_res_version_view mv ON mv.resource_id=mi.id AND mv.revision=mi.revision
              LEFT JOIN studio_value_node d ON d.parent_id=mv.body_json AND d.field_name='name'
             WHERE b.tenant_id=? AND b.deleted=FALSE
               AND (b.kind='knowledge-base' OR (b.kind='knowledge-workspace' AND b.space_id=?))
               AND LOWER(COALESCE(d.value_text,n.value_text)) LIKE ? ESCAPE '!'
             ORDER BY b.created_at DESC,b.id
            """;

    /** Only server constants enter the projection. A draft has no mount ID until publication. */
    private record Directory(String join, String filter, String label, String status,
            String resource, String revision, String mount) {
        String select() {
            String version = mount == null ? "" : """
                    ,CASE WHEN r.kind='agent-resource' THEN v.id ELSE (
                        SELECT pv.id FROM studio_res_item_view p JOIN studio_res_version_view pv ON pv.resource_id=p.id
                        WHERE p.tenant_id=r.tenant_id AND p.space_id=r.space_id AND p.owner_id=r.owner_id
                          AND p.kind='agent-resource' AND p.deleted=FALSE AND p.id=%s AND pv.revision=%s
                    ) END AS mount_id
                    """.formatted(resource, revision);
            return "SELECT " + label + " AS label," + status + " AS state_code,COUNT(*) OVER() AS total" + version
                    + " FROM studio_res_item_view r JOIN studio_res_version_view v"
                    + " ON v.resource_id=r.id AND v.revision=r.revision " + join
                    + " WHERE r.tenant_id=? AND r.space_id=? AND r.deleted=FALSE AND " + filter
                    + " AND LOWER(" + label + ") LIKE ? ESCAPE '!' ORDER BY r.created_at DESC,r.id DESC";
        }
    }
}
