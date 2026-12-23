package io.agentstudio.platform.compilation;

import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.persistence.ConfigurationStore;

import java.util.*;

/** Validates the supported fixed supervisor topology before any resources are loaded. */
public final class CompiledTeamDefinition {
    public static final String FILE = "studio/fixed-team.json";
    public static final String MODEL_ROLES = "studio/model-roles.json";

    public static void validateCompiled(JsonNode team) {
        if (!new io.agentstudio.contracts.ContractValidator("fixed-team.v1.schema.json")
                .valid(team)) throw new ConfigurationStore.Failure(422, "INVALID_COMPILED_TEAM");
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
