package io.agentstudio.platform.persistence;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.context.WorkspacePrincipal;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/** Published tools, MCP servers and Skills retain one resource ID across revisions. */
public final class ToolReferences {
    private ToolReferences() {}

    @FunctionalInterface
    public interface StaticMcp {
        boolean contains(WorkspacePrincipal owner, String agentId, JsonNode pin);
    }

    // Resource compilation precedes the Agent save transaction. Serialize with deletion
    // before advancing the Agent head, without issuing a query per member or pin.
    static void lockBindings(Connection c, WorkspacePrincipal owner, String agentId,
            JsonNode definition, StaticMcp catalog) throws Exception {
        var ids = new TreeSet<String>();
        for (var member : definition.path("members")) {
            for (var binding : member.path("skills")) ids.add(binding.path("id").asText());
            for (var binding : member.path("customToolBindings")) ids.add(binding.path("id").asText());
            // The compiler resolves authorized catalog entries first, regardless of ID format.
            for (var binding : member.path("mcpBindings")) {
                if (!catalog.contains(owner, agentId, binding)) ids.add(binding.path("id").asText());
            }
        }
        if (ids.isEmpty()) return;
        var params = new ArrayList<>(List.of(owner.tenantId(), owner.workspaceId(), owner.userId()));
        params.addAll(ids);
        var rows = Jdbc.rows(c, """
                SELECT id FROM studio_res_item_view
                 WHERE tenant_id=? AND space_id=? AND owner_id=? AND kind='agent-resource'
                   AND deleted=FALSE AND id IN (%s) ORDER BY id FOR UPDATE
                """.formatted(String.join(",", Collections.nCopies(ids.size(), "?"))), params.toArray());
        if (rows.size() != ids.size()) throw Jdbc.fail(409, "TOOL_BINDING_CHANGED");
    }

    public static boolean inUse(Connection c, WorkspacePrincipal owner, String resource, String bindingType)
            throws Exception {
        return Jdbc.one(c, """
                SELECT b.id FROM studio_agent_binding b
                  LEFT JOIN studio_agent_app a ON a.tenant_id=b.tenant_id AND a.space_id=b.space_id
                   AND a.agent_id=b.agent_id AND a.current_revision=b.revision
                  LEFT JOIN studio_agent_release p ON p.tenant_id=b.tenant_id AND p.space_id=b.space_id
                   AND p.agent_id=b.agent_id AND p.configuration_revision=b.revision
                 WHERE b.tenant_id=? AND b.space_id=? AND b.binding_type=? AND b.resource_id=?
                   AND (a.id IS NOT NULL OR p.id IS NOT NULL OR EXISTS (
                       SELECT 1 FROM studio_agent_session s WHERE s.tenant_id=b.tenant_id AND s.space_id=b.space_id
                        AND s.agent_id=b.agent_id AND s.configuration_revision=b.revision))
                 LIMIT 1 FOR UPDATE
                """, owner.tenantId(), owner.workspaceId(), bindingType, resource) != null;
    }

    public static void retire(Connection c, WorkspacePrincipal owner, String kind, String id, long revision)
            throws Exception {
        if (Jdbc.update(c, """
                UPDATE studio_res_item_view SET deleted=TRUE WHERE tenant_id=? AND space_id=?
                   AND owner_id=? AND kind=? AND id=? AND revision=? AND deleted=FALSE
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), kind, id, revision) != 1)
            throw Jdbc.fail(409, "RESOURCE_VERSION_CONFLICT");
    }
}
