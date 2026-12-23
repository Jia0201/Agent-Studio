package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.resources.SkillScripts;
import io.agentstudio.platform.validation.RuntimePolicy;

import java.sql.Connection;

/** Select on the frozen definition before registration. Resume only the persisted route. */
final class ExecutionRouting {
    private final OfficialServiceClient primary;
    private OfficialServiceClient managed;
    private boolean nativeScripts;

    void enableNativeTools(boolean scripts) {
        requireManaged();
        nativeScripts = scripts;
    }

    ExecutionRouting(OfficialServiceClient primary) {
        this.primary = primary;
    }

    void configure(OfficialServiceClient service) {
        if (primary.mode() != SessionMode.EXECUTION || managed != null)
            throw new IllegalStateException("Managed AgentScope is only available in execution mode");
        service.managedBinding();
        managed = service;
    }

    static void validate(JsonNode definition, SessionMode mode) {
        if (RuntimePolicy.compactionField(definition) != null && mode != SessionMode.EXECUTION)
            throw fail(422, "NATIVE_COMPACTION_UNSUPPORTED");
        RuntimePolicy.requireRoleGateway(definition, mode);
        if (RuntimePolicy.gatewayRoles(definition)) {
            RuntimePolicy.validate(definition);
            return;
        }
        if (mode == SessionMode.OFF) return;
        boolean entryRoles = RuntimePolicy.usesEntryModelRoles(definition, mode);
        if (entryRoles && (definition.at("/execution/maxTokens").asLong() > 0
                || definition.at("/limits/maxTokens").asLong() > 0))
            throw fail(422, "MODEL_ROLES_TOKEN_BUDGET_UNSUPPORTED");
        if (entryRoles && !definition.at("/execution/leader").asText("").isEmpty())
            throw fail(422, "MODEL_ROLES_LEADER_UNSUPPORTED");
        if (!entryRoles && !RuntimePolicy.singleExecution(definition, mode)) {
            throw fail(422, "SANDBOX_UNSUPPORTED_TEAM");
        }
        for (var member : definition.path("members")) {
            var ui = definition.at("/presentation/members").path(member.path("key").asText());
            if (!member.path("memoryBindings").isEmpty() || !ui.path("memoryResourceIds").isEmpty()
                    || !"off".equals(ui.path("memoryWrite").asText("off"))) {
                throw fail(422, "SANDBOX_UNSUPPORTED_MEMORY");
            }
        }
        if (!entryRoles && RuntimePolicy.needsStrategy(definition)) {
            throw fail(422, "SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY");
        }
    }

    OfficialServiceClient select(JsonNode definition) {
        validate(definition, primary.mode());
        return primary;
    }

    private OfficialServiceClient requireManaged() {
        if (managed == null) throw fail(503, "AGENTSCOPE_NATIVE_UNAVAILABLE");
        return managed;
    }

    void checkCompiled(OfficialServiceClient selected, JsonNode compiled) {
        if (selected == managed && !nativeScripts && compiled.path("definitionFiles").has(SkillScripts.FILE))
            throw fail(422, "AGENTSCOPE_NATIVE_SCRIPT_UNSUPPORTED");
    }

    private String binding(WorkspacePrincipal owner, String id, String agentId, long revision) throws Exception {
        return ConfigurationStore.hash("managed/v1/" + requireManaged().managedBinding() + "/"
                + owner.tenantId() + "/" + owner.workspaceId() + "/" + owner.userId() + "/"
                + id + "/" + agentId + "/" + revision);
    }

    // The colon is reserved for server operations. A turn key cannot create this marker.
    void reserve(Connection c, WorkspacePrincipal owner, String id, String agentId, long revision)
            throws Exception {
        Jdbc.update(c, """
                INSERT INTO studio_agent_delivery_view
                  (tenant_id,workspace_id,user_id,session_id,request_key,request_sha256,delivery_status,receipt_json)
                 VALUES (?,?,?,?,'origin:managed',?,'acknowledged',NULL)
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), id,
                binding(owner, id, agentId, revision));
    }

    void restore(WorkspacePrincipal owner, ObjectNode link, String status, String digest) throws Exception {
        if (!SessionMode.OFF.matches(link.path("officialSessionId").textValue(),
                link.path("officialRuntimeSessionId").textValue())) return;
        String id = link.get("id").asText();
        if (status == null && digest == null) return;
        if (managed == null) throw fail(409, "SESSION_CONFIGURATION_CHANGED");
        if (primary.mode() != SessionMode.EXECUTION || !ExecutionLinks.isAgentScopeEngine(link.get("engine").asText())
                || !"acknowledged".equals(status)
                || !binding(owner, id, link.get("agentId").asText(), link.get("configurationRevision").asLong())
                        .equals(digest))
            throw fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
        link.put("runner", "managed");
    }

    OfficialServiceClient forSession(JsonNode link) {
        if ("managed".equals(link.path("runner").textValue()))
            throw fail(409, "SESSION_CONFIGURATION_CHANGED");
        return primary;
    }
}
