package io.agentstudio.platform.persistence;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.HashSet;

/** Pure definition policy checks shared by ConfigurationStore and RuntimePolicy without package cycles. */
public final class DefinitionPolicy {
    private DefinitionPolicy() {}

    public static boolean agentScope(JsonNode definition) {
        return !definition.has("runtime") || "agentscope".equals(definition.get("runtime").textValue());
    }

    public static boolean gatewayRoles(JsonNode definition) {
        var execution = definition.path("execution");
        return execution.path("nativeExecution").asBoolean() || execution.has("modelRoles") || !agentScope(definition) && (
                definition.path("members").size() > 1
                || "multi".equals(definition.at("/presentation/kind").asText())
                || !"single".equals(execution.path("collaboration").asText("single"))
                || "plan".equals(execution.path("mode").asText()));
    }

    public static void requireRoleGateway(JsonNode definition, boolean executionMode) {
        if (!gatewayRoles(definition) || executionMode) return;
        if (definition.at("/execution/nativeExecution").asBoolean() || definition.at("/execution/modelRoles").isObject())
            throw fail(422, "MODEL_ROLES_REQUIRE_EXECUTION");
        if ("plan".equals(definition.at("/execution/mode").asText()))
            throw fail(422, "EXECUTION_STRATEGY_REQUIRES_AGENTSCOPE");
        throw fail(422, "FIXED_TEAM_REQUIRES_AGENTSCOPE");
    }

    public static boolean needsStrategy(JsonNode definition) {
        var policy = definition.path("execution");
        return "plan".equals(policy.path("mode").asText())
                || "teams".equals(policy.path("collaboration").asText())
                || policy.path("maxTokens").isNumber()
                || policy.path("timeoutSeconds").isNumber();
    }

    public static String compactionField(JsonNode definition) {
        var execution = definition.path("execution");
        String selected = switch (definition.path("runtime").asText("agentscope")) {
            case "agentscope" -> "harnessCompaction";
            case "pi" -> "piCompaction";
            case "google-adk" -> "adkCompaction";
            default -> "";
        };
        for (String key : List.of("harnessCompaction", "adkCompaction", "piCompaction"))
            if (execution.has(key) && !key.equals(selected)) throw fail(422, "NATIVE_COMPACTION_ENGINE_MISMATCH");
        if (!execution.has(selected)) return null;
        var cfg = execution.get(selected);
        boolean ok = switch (selected) {
            case "harnessCompaction" -> cfg.size() == 1 && (integer(cfg, "triggerMessages", 0, 0)
                    || integer(cfg, "triggerMessages", 21, 4096));
            case "adkCompaction" -> cfg.size() == 2 && integer(cfg, "compactionInterval", 1, 100)
                    && integer(cfg, "overlapSize", 0, cfg.path("compactionInterval").intValue() - 1);
            case "piCompaction" -> {
                // Deployment revisions and default bindings are resolved later in the owner scope.
                int bound = Integer.MAX_VALUE;
                for (var member : definition.path("members")) {
                    if (member.hasNonNull("model") && !member.at("/model/id").asText().matches("[a-fA-F0-9-]{36}"))
                        bound = 65536;
                }
                yield piBudgetFits(cfg, bound);
            }
            default -> false;
        };
        if (!ok) throw fail(422, "NATIVE_COMPACTION_INVALID");
        return selected;
    }

    /** The same explicit budget must fit every execution member's pinned deployment. */
    public static void validatePiWindow(JsonNode definition, JsonNode model) {
        var cfg = definition.at("/execution/piCompaction");
        if (!cfg.isMissingNode() && !piBudgetFits(cfg, model.path("contextWindow").asInt(65536)))
            throw fail(422, "NATIVE_COMPACTION_INVALID");
    }

    private static boolean piBudgetFits(JsonNode cfg, int window) {
        return window > 0 && cfg.size() == 2 && integer(cfg, "reserveTokens", 0, window - 1)
                && integer(cfg, "keepRecentTokens", 0, window - 1 - cfg.path("reserveTokens").intValue());
    }

    private static boolean integer(JsonNode cfg, String field, int min, int max) {
        var n = cfg.path(field);
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() >= min && n.intValue() <= max;
    }

    public static void validate(JsonNode definition) {
        compactionField(definition);
        validateCompletion(definition);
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

    /** Check the frozen lead's grants before a draft can be persisted or compiled. */
    private static void validateCompletion(JsonNode definition) {
        var policy = definition.get("completionPolicy");
        if (policy == null) return;
        if (!policy.isObject() || policy.isEmpty() || policy.toString().length() > 8192)
            throw fail(422, "INVALID_COMPLETION_POLICY");
        if (policy.has("requirePlanCompletion") && ("google-adk".equals(definition.path("runtime").asText())
                || !"plan".equals(definition.at("/execution/mode").asText())))
            throw fail(422, "PLAN_RECEIPT_UNAVAILABLE");
        var targets = new HashSet<String>();
        boolean hasBindings = false;
        for (var member : definition.path("members")) {
            if (!member.path("key").equals(definition.path("entryMemberKey"))) continue;
            member.path("allowTargets").forEach(key -> targets.add(key.asText()));
            hasBindings = !member.path("mcpBindings").isEmpty() || !member.path("customToolBindings").isEmpty();
        }
        for (var key : policy.path("members"))
            if (!targets.contains(key.asText())) throw fail(422, "INVALID_COMPLETION_POLICY");
        for (var name : policy.path("files"))
            if (name.asText().isBlank() || !name.asText().matches("[^/\\\\\\p{Cntrl}]{1,256}"))
                throw fail(422, "INVALID_COMPLETION_POLICY");
        var tools = new HashSet<String>();
        for (var receipt : policy.path("receipts")) {
            var expected = receipt.path("equals");
            if (!hasBindings || !tools.add(receipt.path("tool").asText())
                    || expected.isTextual() && (expected.asText().isBlank() || expected.asText().length() > 128)
                    || expected.isNumber() && !expected.isIntegralNumber())
                throw fail(422, "INVALID_COMPLETION_POLICY");
        }
    }
}
