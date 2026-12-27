package io.agentstudio.platform.knowledge;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.rows;
import static io.agentstudio.platform.persistence.Jdbc.text;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.identity.Accounts.Actor;
import io.agentstudio.platform.resources.Resources;

import java.util.LinkedHashMap;

/** The playground's owner scope applies even to a tenant-wide knowledge base. */
final class KnowledgeBindings {
    private final KnowledgeStore store;

    KnowledgeBindings(Resources resources) {
        store = new KnowledgeStore(resources);
    }

    // Follow the deployment pointer (including rollbacks) and the current draft only.
    // BusinessLinks persists member pins separately from the full Agent configuration.
    private static final String BINDINGS = """
            SELECT a.agent_id,r.agent_name,r.revision AS draft_revision,
                   b.revision AS binding_revision,b.resource_revision,
                   CASE WHEN b.revision=live.revision THEN p.version_number END AS published_version
              FROM studio_agent_app_view a
              JOIN studio_agent_config_view r ON r.tenant_id=a.tenant_id AND r.workspace_id=a.workspace_id
               AND r.agent_id=a.agent_id AND r.revision=a.current_revision
              LEFT JOIN studio_agent_deployment_view d ON d.tenant_id=a.tenant_id AND d.space_id=a.workspace_id
               AND d.agent_id=a.agent_id AND d.user_id=a.created_by
              LEFT JOIN studio_agent_release_view p ON p.id=d.release_id AND p.tenant_id=d.tenant_id
               AND p.space_id=d.space_id AND p.agent_id=d.agent_id AND p.user_id=d.user_id
              LEFT JOIN studio_agent_config_view live ON live.tenant_id=p.tenant_id AND live.workspace_id=p.space_id
               AND live.agent_id=p.agent_id AND live.revision=p.configuration_revision
               AND live.content_sha256=p.configuration_hash
              JOIN studio_agent_binding b ON b.tenant_id=a.tenant_id AND b.space_id=a.workspace_id
               AND b.agent_id=a.agent_id AND (b.revision=r.revision OR b.revision=live.revision)
              JOIN studio_agent_member m ON m.tenant_id=b.tenant_id AND m.space_id=b.space_id
               AND m.agent_id=b.agent_id AND m.revision=b.revision AND m.member_key=b.member_key AND m.is_entry=TRUE
             WHERE a.tenant_id=? AND a.workspace_id=? AND a.created_by=?
               AND b.binding_type='knowledgeBindings' AND b.resource_id=?
             ORDER BY r.created_at DESC,a.agent_id
            """;

    JsonNode list(Actor actor, String id) throws Exception {
        return store.resources.db.read(c -> {
            var base = store.base(c, actor, id, false);
            var agents = new LinkedHashMap<String, ObjectNode>();
            for (var row : rows(c, BINDINGS, actor.tenantId(), actor.spaceId(), actor.userId(), base.id())) {
                var agent = agents.computeIfAbsent(text(row, "agent_id"), key ->
                        JSON.createObjectNode().put("id", key).put("name", text(row, "agent_name")));
                boolean current = base.revision().equals(text(row, "resource_revision"));
                if (text(row, "draft_revision").equals(text(row, "binding_revision")))
                    agent.putObject("draft").put("revision", text(row, "draft_revision")).put("current", current);
                if (row.get("published_version") != null)
                    agent.putObject("published").put("version", text(row, "published_version")).put("current", current);
            }
            var result = JSON.createObjectNode();
            result.putArray("items").addAll(agents.values());
            return result;
        });
    }
}
