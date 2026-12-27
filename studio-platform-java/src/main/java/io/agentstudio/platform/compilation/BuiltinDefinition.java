package io.agentstudio.platform.compilation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.persistence.ConfigurationStore;

/** Supplied by the server's built-in registry, never deserialized from an application document. */
public interface BuiltinDefinition {
    String runtimeId();
    String displayName();
    ObjectNode files();
    ArrayNode pins();

    default boolean matches(JsonNode saved) {
        var members = saved.at("/definition/members");
        return runtimeId().equals(saved.path("id").textValue())
                && displayName().equals(saved.at("/definition/name").textValue())
                && members.isArray() && members.size() == 1
                && displayName().equals(members.get(0).path("name").textValue());
    }

    default void validate(JsonNode saved) {
        var member = saved.at("/definition/members/0");
        if (!matches(saved) || !member.path("skills").isEmpty() || !member.path("mcpBindings").isEmpty()
                || !member.path("customToolBindings").isEmpty()
                || !member.path("memoryBindings").isEmpty() || !member.path("allowTargets").isEmpty()
                || !ConfigurationStore.knowledgeBindings(saved.path("definition")).isEmpty())
            throw new ConfigurationStore.Failure(409, "BUILDER_DEFINITION_MISMATCH");
    }
}
