package io.agentstudio.agent.strategy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.util.List;
import java.util.Map;
import java.util.Set;
import reactor.core.publisher.Mono;

/** Changes only this invocation's plan, never external resources. The SDK emits the tool evidence. */
final class PlanTool implements AgentTool {
    static final String NAME = "studio_plan";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final int limit;
    private final int replans;

    PlanTool(StrategyModel policy) {
        this.limit = policy.steps;
        this.replans = policy.replans;
    }

    @Override public String getName() { return NAME; }

    @Override public String getDescription() {
        return "First call create with a list of concise task titles, no reasoning or secrets. "
                + "Then execute each step automatically, calling advance after completing each one. "
                + "Never batch plan changes with other calls. Before a critical external action, "
                + "ask the user for confirmation and do not execute it. "
                + (replans == 0 ? "No replanning." : "When blocked, replan the remaining steps only, at most "
                        + replans + " times. ") + "After the last advance, return the final answer.";
    }

    @Override public Map<String, Object> getParameters() {
        return Map.of("type", "object", "additionalProperties", false, "required", List.of("action"),
                "properties", Map.of(
                        "action", Map.of("type", "string", "enum", replans == 0
                                ? List.of("create", "advance") : List.of("create", "advance", "replan")),
                        "steps", Map.of("type", "array", "minItems", 1, "maxItems", limit,
                                "items", Map.of("type", "string", "minLength", 1, "maxLength", 160))));
    }

    @Override public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(() -> {
            var state = param.getRuntimeContext().get(Turn.class);
            if (state == null || state.owner != param.getAgent())
                return ToolResultBlock.error("PLAN_SCOPE_MISSING");
            synchronized (state) {
                String error = update(state, param.getInput());
                return error == null
                        ? ToolResultBlock.text(JSON.writeValueAsString(Map.of(
                                "kind", NAME, "visible", state.policy.visible, "revision", state.revision,
                                "completed", state.completed, "total", state.total)))
                        : ToolResultBlock.error(error);
            }
        });
    }

    private String update(Turn state, Map<String, Object> input) {
        if (!Set.of("action", "steps").containsAll(input.keySet())
                || !(input.get("action") instanceof String action)) return "INVALID_PLAN_ACTION";
        if (action.equals("advance")) {
            if (input.containsKey("steps") || state.completed >= state.total) return "NO_ACTIVE_STEP";
            state.completed++;
            return null;
        }
        if (!(input.get("steps") instanceof List<?> steps)
                || steps.isEmpty() || steps.size() > limit - state.completed
                || steps.stream().anyMatch(t -> !(t instanceof String s) || s.isBlank() || s.length() > 160))
            return "INVALID_PLAN_STEPS";
        boolean initial = state.revision == 0 && action.equals("create");
        boolean replan = state.completed < state.total && state.revision <= replans && action.equals("replan");
        if (!initial && !replan) return "PLAN_CHANGE_NOT_ALLOWED";
        state.total = state.completed + steps.size();
        state.revision++;
        return null;
    }
}
