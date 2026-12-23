package io.agentstudio.platform.validation;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.platform.config.SessionMode;
import java.util.Set;

/** Keep the saved configuration consistent with the execution features the engines implement. */
public final class RuntimePolicy {
    private RuntimePolicy() {}

    public static boolean agentScope(JsonNode definition) {
        return !definition.has("runtime") || "agentscope".equals(definition.get("runtime").textValue());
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
        var execution = definition.path("execution");
        return execution.has("modelRoles") || !agentScope(definition) && (
                definition.path("members").size() > 1
                || "multi".equals(definition.at("/presentation/kind").asText())
                || !"single".equals(execution.path("collaboration").asText("single"))
                || "plan".equals(execution.path("mode").asText()));
    }

    public static void requireRoleGateway(JsonNode definition, SessionMode mode) {
        if (!gatewayRoles(definition) || mode == SessionMode.EXECUTION) return;
        if (definition.at("/execution/modelRoles").isObject())
            throw fail(422, "MODEL_ROLES_REQUIRE_EXECUTION");
        if ("plan".equals(definition.at("/execution/mode").asText()))
            throw fail(422, "EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE");
        throw fail(422, "FIXED_TEAM_REQUIRES_AGENTSCOPE");
    }

    /** Existing revisions must reuse their pinned entry model, never today's personal default. */
    public static boolean usesEntryModelRoles(JsonNode definition, SessionMode mode) {
        return mode == SessionMode.EXECUTION && agentScope(definition) && !gatewayRoles(definition)
                && (!singleExecution(definition, mode) || needsStrategy(definition));
    }

    public static boolean needsStrategy(JsonNode definition) {
        var policy = definition.path("execution");
        return "plan".equals(policy.path("mode").asText())
                || "teams".equals(policy.path("collaboration").asText())
                || policy.path("maxTokens").isNumber()
                || policy.path("timeoutSeconds").isNumber();
    }

    /** Only a setting from the selected SDK can enter a frozen gateway definition. */
    public static String compactionField(JsonNode definition) {
        var execution = definition.path("execution");
        String selected = switch (definition.path("runtime").asText("agentscope")) {
            case "agentscope" -> "harnessCompaction";
            case "pi" -> "piCompaction";
            case "google-adk" -> "adkCompaction";
            default -> "";
        };
        for (String key : java.util.List.of("harnessCompaction", "adkCompaction", "piCompaction"))
            if (execution.has(key) && !key.equals(selected)) throw fail(422, "NATIVE_COMPACTION_ENGINE_MISMATCH");
        if (!execution.has(selected)) return null;
        var cfg = execution.get(selected);
        boolean ok = switch (selected) {
            case "harnessCompaction" -> cfg.size() == 1 && (integer(cfg, "triggerMessages", 0, 0)
                    || integer(cfg, "triggerMessages", 21, 4096));
            case "adkCompaction" -> cfg.size() == 2 && integer(cfg, "compactionInterval", 1, 100)
                    && integer(cfg, "overlapSize", 0, cfg.path("compactionInterval").intValue() - 1);
            case "piCompaction" -> cfg.size() == 2 && integer(cfg, "reserveTokens", 0, 65535)
                    && integer(cfg, "keepRecentTokens", 0, 65535 - cfg.path("reserveTokens").intValue());
            default -> false;
        };
        if (!ok) throw fail(422, "NATIVE_COMPACTION_INVALID");
        return selected;
    }

    private static boolean integer(JsonNode cfg, String field, int min, int max) {
        var n = cfg.path(field);
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() >= min && n.intValue() <= max;
    }

    public static void validate(JsonNode definition) {
        compactionField(definition);
        boolean roles = gatewayRoles(definition);
        if (!roles && agentScope(definition)) return;
        if (roles) {
            if (!definition.path("execution").isObject()) throw fail(422, "INVALID_EXECUTION_SETTINGS");
            if (!definition.at("/execution/leader").asText("").isEmpty())
                throw fail(422, "MODEL_ROLES_LEADER_UNSUPPORTED");
            if (definition.at("/execution/maxTokens").asLong() > 0 || definition.at("/limits/maxTokens").asLong() > 0)
                throw fail(422, "MODEL_ROLES_TOKEN_BUDGET_UNSUPPORTED");
        } else if (needsStrategy(definition)) throw fail(422, "EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE");
        for (var member : definition.path("members")) {
            var ui = definition.at("/presentation/members").path(member.path("key").asText());
            if (!ui.path("memoryResourceIds").isEmpty()
                    || !member.path("memoryBindings").isEmpty()
                    || !"off".equals(ui.path("memoryWrite").asText("off")))
                throw fail(422, roles ? "MODEL_ROLES_MEMORY_UNSUPPORTED" : "MEMORY_REQUIRES_AGENTSCOPE");
        }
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
