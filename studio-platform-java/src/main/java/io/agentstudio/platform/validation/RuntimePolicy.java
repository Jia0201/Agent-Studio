package io.agentstudio.platform.validation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

/** Keep the saved configuration consistent with the execution features the engines implement. */
public final class RuntimePolicy {
    private RuntimePolicy() {}

    public static boolean agentScope(JsonNode definition) {
        return !definition.has("runtime") || "agentscope".equals(definition.get("runtime").textValue());
    }

    // These choices add studioExecution to the frozen model pin. The independent Pi and ADK
    // runners only implement a single-agent loop and cannot interpret that extension.
    public static boolean needsStrategy(JsonNode definition) {
        var policy = definition.path("execution");
        return "plan".equals(policy.path("mode").asText())
                || "teams".equals(policy.path("collaboration").asText())
                || policy.path("maxTokens").isNumber()
                || policy.path("timeoutSeconds").isNumber();
    }

    public static void validate(JsonNode definition) {
        if (agentScope(definition)) return;
        if (definition.path("members").size() > 1
                || "multi".equals(definition.at("/presentation/kind").asText())
                || !"single".equals(definition.at("/execution/collaboration").asText("single")))
            throw fail(422, "FIXED_TEAM_REQUIRES_AGENTSCOPE");
        if (needsStrategy(definition)) throw fail(422, "EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE");
        for (var member : definition.path("members")) {
            var ui = definition.at("/presentation/members").path(member.path("key").asText());
            if (!ui.path("memoryResourceIds").isEmpty()
                    || !member.path("memoryBindings").isEmpty()
                    || !"off".equals(ui.path("memoryWrite").asText("off")))
                throw fail(422, "MEMORY_REQUIRES_AGENTSCOPE");
        }
    }

    public static boolean supportsProtocol(JsonNode definition, String protocol) {
        return agentScope(definition) || protocol == null
                || "openai-chat".equals(protocol) || "openai".equals(protocol);
    }

    public static void validateProtocol(JsonNode definition, String protocol) {
        if (!supportsProtocol(definition, protocol))
            throw fail(422, "MODEL_PROTOCOL_REQUIRES_AGENTSCOPE");
    }
}
