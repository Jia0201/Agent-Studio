package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.Jdbc.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.execution.ExecutionLinks;
import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.validation.RequestFields;
import java.util.Set;

/** Called only after channel-specific authentication and session binding. Never persist preview source. */
final class ScriptDecisions {
    private static final Set<String> TOOLS = Set.of("studio_python", "studio_node", "studio_java", "studio_shell");

    static void project(JsonNode run, ObjectNode safe) {
        if (!"waiting_tool_confirmation".equals(run.path("status").textValue())) return;
        for (var ticket : run.path("toolConfirmations")) {
            if (!TOOLS.contains(ticket.path("toolName").asText("")) || !ticket.path("canDecide").asBoolean()) continue;
            var view = safe.putObject("scriptApproval");
            view.put("language", ticket.get("toolName").asText().substring(7));
            view.set("approvalId", ticket.get("id"));
            view.set("inputSha256", ticket.get("inputSha256"));
            view.set("expiresAt", ticket.get("expiresAt"));
            return;
        }
    }

    static JsonNode handle(ExecutionLinks links, WorkspacePrincipal principal, String session, String run,
                           JsonNode body) throws Exception {
        fields(body, "approvalId", "decision");
        String approval = RequestFields.uuid(required(body, "approvalId", 64));
        if (!body.has("decision")) return links.previewPython(principal, session, run, approval);
        var decision = ConfigurationStore.JSON.createObjectNode();
        decision.set("decision", body.get("decision"));
        links.decide(principal, session, run, approval, decision);
        return decision.put("sessionId",session).put("runId",run).put("approvalId",approval);
    }
}
