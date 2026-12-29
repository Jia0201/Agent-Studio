package io.agentstudio.platform.resources;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.identity.Passwords;
import io.agentstudio.platform.persistence.ConfigurationSecrets;
import io.agentstudio.platform.persistence.Jdbc;
import io.agentstudio.platform.validation.RequestFields;
import java.sql.Connection;

/** Recheck each gateway call against the session's exact agent revision and member. */
public final class InternalToolAccess {
    public static final String PATH = "/internal/agent-tools/execute";
    private static final ContractValidator REQUEST = new ContractValidator("agent-tool-execution.v1.schema.json");
    private final Resources resources;
    private final ToolWorkspace tools;

    public InternalToolAccess(Resources resources) {
        this(resources, new ToolWorkspace(resources));
    }

    InternalToolAccess(Resources resources, ToolWorkspace tools) {
        this.resources = resources;
        this.tools = tools;
    }

    private void authorize(Connection c, Accounts.Actor owner, JsonNode request) throws Exception {
        String session = request.get("officialRuntimeSessionId").asText();
        var grants = rows(c, """
                SELECT b.resource_id,b.resource_revision FROM studio_agent_session_view s
                  JOIN studio_agent_config a ON a.tenant_id=s.tenant_id AND a.space_id=s.workspace_id
                   AND a.agent_id=s.agent_id AND a.revision=s.configuration_revision AND a.created_by=s.user_id
                  JOIN studio_agent_binding b ON b.tenant_id=s.tenant_id AND b.space_id=s.workspace_id
                   AND b.agent_id=s.agent_id AND b.revision=s.configuration_revision
                   AND b.binding_type='customToolBindings'
                  JOIN studio_res_version_view v ON v.resource_id=b.resource_id AND v.revision=b.resource_revision
                 WHERE s.tenant_id=? AND s.workspace_id=? AND s.user_id=?
                   AND s.official_runtime_session_id=? AND s.official_session_id=?
                   AND b.member_key=? AND v.id=? LIMIT 2 FOR UPDATE
                """, owner.tenantId(), owner.spaceId(), owner.userId(), session, session,
                request.get("memberKey").asText(), request.get("resourceVersionId").asText());
        if (grants.size() != 1) throw fail(403, "TOOL_SESSION_FORBIDDEN");
        var row = grants.get(0);
        var resource = resources.get(c, owner, "agent-resource", text(row, "resource_id"),
                RequestFields.revision(text(row, "resource_revision")), true);
        if (!"tool".equals(resource.path("type").textValue())
                || !request.get("resourceVersionId").equals(resource.path("versionId"))
                || !request.get("name").equals(resource.at("/manifest/functionName")))
            throw fail(403, "TOOL_VERSION_FORBIDDEN");
        ToolValidation.arguments(resource.get("manifest"), request.get("input"));
    }

    public JsonNode execute(JsonNode request) throws Exception {
        return execute(request, null);
    }

    public JsonNode execute(JsonNode request, SessionFiles files) throws Exception {
        if (!REQUEST.valid(request)) throw fail(400, "INVALID_TOOL_EXECUTION");
        if (!resources.sessionMode.scopedId(request.get("officialRuntimeSessionId").asText()))
            throw fail(403, "TOOL_SESSION_FORBIDDEN");
        ConfigurationSecrets.check(request.get("input"));
        var principal = new WorkspacePrincipal(request.get("tenantId").asText(),
                request.get("workspaceId").asText(), request.get("userId").asText());
        var actor = new ExecutionResources(resources).actor(principal);
        String operation = request.get("operationId").asText();
        String scope = Passwords.digest("custom-tool/" + actor.tenantId() + "/" + actor.spaceId());
        String digest = Passwords.digest(json(JSON.convertValue(request, Object.class)));
        var key = new SkillExecution.Receipt(actor.userId(), scope, operation, digest);
        String aad = "custom-tool/" + actor.userId() + "/" + scope + "/" + operation + "/" + digest;
        var receipt = JSON.createObjectNode().put("status", "unknown")
                .put("runId", request.get("runId").asText())
                .put("resourceVersionId", request.get("resourceVersionId").asText())
                .put("memberKey", request.get("memberKey").asText());
        String output = resources.db.tx(c -> {
            resources.writeContext(c, actor);
            authorize(c, actor, request);
            var prior = key.prior(c, true);
            if (prior != null && !prior.notStarted()) {
                if (!"succeeded".equals(prior.body().path("status").textValue())
                        || !prior.body().hasNonNull("encryptedOutput")) throw fail(409, "TOOL_EXECUTION_UNKNOWN");
                return resources.decrypt(prior.body().get("encryptedOutput").asText(), aad);
            }
            // Commit before making any network call. Never repeat a potentially successful write.
            key.reserve(c, prior, receipt);
            audit(c, actor, "tool.execution.admitted", operation);
            return null;
        });
        if (output == null) {
            JsonNode result;
            try {
                result = tools.runPublished(principal, request.get("resourceVersionId").asText(),
                        request.get("input"), operation, files, request.get("officialRuntimeSessionId").asText(),
                        request.get("runId").asText());
            } catch (CodeToolRunner.Busy busy) {
                resources.db.tx(c -> {
                    key.replace(c, receipt.put("status", "not_started"));
                    audit(c, actor, "tool.execution.busy", operation);
                    return null;
                });
                throw busy;
            }
            output = JSON.writeValueAsString(result);
            receipt.put("status", "succeeded").put("encryptedOutput", resources.encrypt(output, aad));
            resources.db.tx(c -> {
                if (update(c, """
                        UPDATE studio_biz_request_view SET response_json=?
                         WHERE actor_id=? AND scope_id=? AND request_key=? AND digest=?
                        """, Jdbc.document(c, json(receipt)), actor.userId(), scope, operation, digest) != 1)
                    throw fail(409, "TOOL_RECEIPT_MISSING");
                audit(c, actor, "tool.execution.succeeded", operation);
                return null;
            });
        }
        return JSON.createObjectNode().put("output", output);
    }
}
