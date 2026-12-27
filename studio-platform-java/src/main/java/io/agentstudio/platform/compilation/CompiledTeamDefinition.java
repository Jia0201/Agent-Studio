package io.agentstudio.platform.compilation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;
import io.agentstudio.platform.resources.SkillRuntimeFiles;

import java.util.*;

/** Validates the team topology and binds completion checks to the compiled lead. */
public final class CompiledTeamDefinition {
    public static final String FILE = "studio/fixed-team.json";
    public static final String MODEL_ROLES = "studio/model-roles.json";
    public static final String COMPLETION = "studio/completion.json";

    public static void validateCompiled(JsonNode team) {
        if (!new io.agentstudio.contracts.ContractValidator("fixed-team.v1.schema.json")
                .valid(team)) throw new ConfigurationStore.Failure(422, "INVALID_COMPILED_TEAM");
    }

    static void attachCompletionPolicy(JsonNode definition, ObjectNode lead, boolean gateway)
            throws Exception {
        if (!definition.has("completionPolicy")) return;
        var policy = definition.get("completionPolicy");
        // Verify against the compiled owner-scoped allowlist, never the editor's display names.
        var permitted = new HashSet<String>();
        for (var server : lead.path("mcpServers"))
            for (var name : server.path("enableTools")) permitted.add(name.asText());
        for (var tool : lead.path("customTools")) permitted.add(tool.path("name").asText());
        for (var receipt : policy.path("receipts"))
            if (!permitted.contains(receipt.path("tool").asText()))
                throw new ConfigurationStore.Failure(422, "INVALID_COMPLETION_POLICY");
        if (policy.has("requirePlanCompletion") && (!gateway
                || "google-adk".equals(definition.path("runtime").asText())
                || !"plan".equals(definition.at("/execution/mode").asText())))
            throw new ConfigurationStore.Failure(422, "PLAN_RECEIPT_UNAVAILABLE");
        ((ObjectNode) lead.path("definitionFiles")).put(COMPLETION,
                ConfigurationStore.JSON.writeValueAsString(policy));
        SkillRuntimeFiles.definitionBudget(lead);
    }

    static List<JsonNode> validate(JsonNode definition) {
        var members = new ArrayList<JsonNode>();
        var keys = new HashSet<String>();
        for (var member : definition.path("members")) {
            if (!keys.add(member.path("key").asText()))
                throw new ConfigurationStore.Failure(422, "DUPLICATE_MEMBER_KEY");
            members.add(member);
        }
        String root = definition.path("entryMemberKey").asText();
        if (!keys.contains(root))
            throw new ConfigurationStore.Failure(422, "ENTRY_MEMBER_NOT_FOUND");
        String template = definition.at("/presentation/templateKey").asText();
        if (members.size() > 1 && !template.isEmpty() && !template.equals("supervisor"))
            throw new ConfigurationStore.Failure(422, "TEAM_TOPOLOGY_NOT_SUPPORTED");
        for (var member : members) {
            var seen = new HashSet<String>();
            for (var target : member.path("allowTargets")) {
                if (!member.path("key").asText().equals(root)
                        || target.asText().equals(root)
                        || !keys.contains(target.asText())
                        || !seen.add(target.asText()))
                    throw new ConfigurationStore.Failure(422, "TEAM_TOPOLOGY_NOT_SUPPORTED");
            }
        }
        return List.copyOf(members);
    }
}
