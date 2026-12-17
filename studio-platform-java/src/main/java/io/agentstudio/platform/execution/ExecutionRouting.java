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

    static boolean needsManaged(JsonNode definition, SessionMode mode) {
        boolean managed = managedRoute(definition, mode);
        if (RuntimePolicy.compactionField(definition) != null && (mode != SessionMode.EXECUTION || managed))
            throw fail(422, "NATIVE_COMPACTION_UNSUPPORTED");
        return managed;
    }

    private static boolean managedRoute(JsonNode definition, SessionMode mode) {
        if (mode == SessionMode.OFF) return false;
        boolean nativeFeatures = mode == SessionMode.EXECUTION && RuntimePolicy.agentScope(definition);
        if (!RuntimePolicy.singleExecution(definition, mode)) {
            if (nativeFeatures) return true;
            throw fail(422, "SANDBOX_UNSUPPORTED_TEAM");
        }
        for (var member : definition.path("members")) {
            var ui = definition.at("/presentation/members").path(member.path("key").asText());
            if (!member.path("memoryBindings").isEmpty() || !ui.path("memoryResourceIds").isEmpty()
                    || !"off".equals(ui.path("memoryWrite").asText("off"))) {
                if (nativeFeatures) return true;
                throw fail(422, "SANDBOX_UNSUPPORTED_MEMORY");
            }
        }
        if (RuntimePolicy.needsStrategy(definition)) {
            if (nativeFeatures) return true;
            throw fail(422, "SANDBOX_UNSUPPORTED_EXECUTION_STRATEGY");
        }
        return false;
    }

    OfficialServiceClient select(JsonNode definition) {
        return needsManaged(definition, primary.mode()) ? requireManaged() : primary;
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

    void restore(Connection c, WorkspacePrincipal owner, ObjectNode link) throws Exception {
        if (!SessionMode.OFF.matches(link.path("officialSessionId").textValue(),
                link.path("officialRuntimeSessionId").textValue())) return;
        String id = link.get("id").asText();
        var row = Jdbc.one(c, """
                SELECT request_sha256,delivery_status FROM studio_agent_delivery_view
                 WHERE tenant_id=? AND workspace_id=? AND user_id=? AND session_id=?
                   AND request_key='origin:managed'
                """, owner.tenantId(), owner.workspaceId(), owner.userId(), id);
        if (row == null) return;
        if (primary.mode() != SessionMode.EXECUTION || !ExecutionLinks.isAgentScopeEngine(link.get("engine").asText())
                || !"acknowledged".equals(Jdbc.text(row, "delivery_status"))
                || !binding(owner, id, link.get("agentId").asText(), link.get("configurationRevision").asLong())
                        .equals(Jdbc.text(row, "request_sha256")))
            throw fail(409, "SANDBOX_SESSION_MODE_MISMATCH");
        link.put("runner", "managed");
    }

    OfficialServiceClient forSession(JsonNode link) {
        return "managed".equals(link.path("runner").textValue()) ? requireManaged() : primary;
    }
}
