package io.agentstudio.platform.validation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.config.SessionMode;
import io.agentstudio.platform.persistence.DefinitionPolicy;
import java.util.Set;

/** Keep the saved configuration consistent with the execution features the engines implement. */
public final class RuntimePolicy {
    private RuntimePolicy() {}

    public static boolean agentScope(JsonNode definition) {
        return DefinitionPolicy.agentScope(definition);
    }

    /** A one-member supervisor without delegation targets is a single execution. */
    public static boolean singleExecution(JsonNode definition, SessionMode mode) {
        if (definition.path("members").size() != 1) return false;
        String collaboration = definition.at("/execution/collaboration").asText("single");
        if ("single".equals(collaboration) && !"multi".equals(definition.at("/presentation/kind").asText()))
            return true;
        return mode == SessionMode.EXECUTION && agentScope(definition)
                && definition.at("/members/0/allowTargets").isEmpty()
                && ("single".equals(collaboration) || "supervisor".equals(collaboration));
    }

    /** Explicit roles and definitions that acquire role pins when saved. */
    public static boolean gatewayRoles(JsonNode definition) {
        return DefinitionPolicy.gatewayRoles(definition);
    }

    public static void requireRoleGateway(JsonNode definition, SessionMode mode) {
        DefinitionPolicy.requireRoleGateway(definition, mode == SessionMode.EXECUTION);
    }

    /** Existing revisions must reuse their pinned entry model, never today's personal default. */
    public static boolean usesEntryModelRoles(JsonNode definition, SessionMode mode) {
        return mode == SessionMode.EXECUTION && agentScope(definition) && !gatewayRoles(definition)
                && (!singleExecution(definition, mode) || needsStrategy(definition));
    }

    public static boolean needsStrategy(JsonNode definition) {
        return DefinitionPolicy.needsStrategy(definition);
    }

    /** Only a setting from the selected SDK can enter a frozen gateway definition. */
    public static String compactionField(JsonNode definition) {
        return DefinitionPolicy.compactionField(definition);
    }

    public static void validate(JsonNode definition) {
        DefinitionPolicy.validate(definition);
    }

    public static boolean supportsProtocol(JsonNode definition, String protocol, SessionMode mode) {
        if (agentScope(definition) || protocol == null
                || "openai-chat".equals(protocol) || "openai".equals(protocol)) return true;
        // The session proxy handles both exact chat endpoints and the Responses codec.
        // Direct runners still append /chat/completions to a base address.
        String runtime = definition.path("runtime").textValue();
        return mode.scoped() && Set.of("openai-responses", "openai-chat-full").contains(protocol)
                && ("pi".equals(runtime) || "google-adk".equals(runtime));
    }

    public static void validateProtocol(JsonNode definition, String protocol) {
        validateProtocol(definition, protocol, SessionMode.OFF);
    }

    public static void validateProtocol(JsonNode definition, String protocol, SessionMode mode) {
        if (!supportsProtocol(definition, protocol, mode))
            throw fail(422, "MODEL_PROTOCOL_REQUIRES_AGENTSCOPE");
    }
}
