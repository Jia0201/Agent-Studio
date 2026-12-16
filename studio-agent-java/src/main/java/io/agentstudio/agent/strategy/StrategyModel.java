package io.agentstudio.agent.strategy;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import reactor.core.publisher.Flux;

/** Capability on the fingerprinted root model. No session data is retained in the model cache. */
public final class StrategyModel implements Model {
    final Model delegate;
    final boolean plan, teams, visible, shareProgress;
    final int steps, replans, parallelism, rounds, tokenLimit;
    final Integer modelMaxTokens;
    final long timeoutMs;
    final Set<String> targets;
    final Set<String> phases;

    public StrategyModel(Model delegate, JsonNode policy, long timeoutMs, Integer modelMaxTokens) {
        this.delegate = delegate;
        this.timeoutMs = timeoutMs;
        this.modelMaxTokens = modelMaxTokens;
        if (timeoutMs < 1000 || timeoutMs > 300000
                || !Set.of("react", "plan").contains(policy.path("mode").asText())
                || !Set.of("single", "supervisor", "teams")
                        .contains(policy.path("collaboration").asText())
                || !policy.path("allowTargets").isArray() || policy.path("allowTargets").size() > 15)
            throw invalid();
        plan = "plan".equals(policy.path("mode").asText());
        teams = "teams".equals(policy.path("collaboration").asText());
        visible = flag(policy, "showProgress");
        shareProgress = flag(policy, "shareProgress");
        steps = number(policy, "steps", 20, 1, 100);
        replans = flag(policy, "replan") ? number(policy, "replans", 3, 0, 20) : 0;
        parallelism = number(policy, "parallelism", 4, 1, 8);
        rounds = number(policy, "rounds", 3, 1, 10);
        tokenLimit = number(policy, "maxTokens", -1, 0, Integer.MAX_VALUE);
        String entry = policy.path("entryMemberKey").asText();
        if (!entry.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")) throw invalid();
        var allowed = new LinkedHashSet<String>();
        for (var key : policy.path("allowTargets")) {
            if (!key.asText().matches("[A-Za-z][A-Za-z0-9_-]{0,63}")
                    || entry.equals(key.asText()) || !allowed.add(key.asText())) throw invalid();
        }
        if (teams && allowed.isEmpty()) throw invalid();
        targets = Set.copyOf(allowed);
        var operations = new LinkedHashSet<>(List.of("delegate"));
        if (flag(policy, "discussion")) operations.add("discuss");
        if (flag(policy, "review")) operations.add("review");
        if (flag(policy, "reassign")) operations.add("reassign");
        phases = Set.copyOf(operations);
    }

    private static int number(JsonNode policy, String key, int fallback, int min, int max) {
        var value = policy.path(key);
        if (value.isTextual() && value.textValue().isEmpty()) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToInt()
                || value.intValue() < min || value.intValue() > max) throw invalid();
        return value.intValue();
    }

    private static boolean flag(JsonNode policy, String key) {
        if (!policy.path(key).isBoolean()) throw invalid();
        return policy.get(key).booleanValue();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("INVALID_EXECUTION_STRATEGY_PIN");
    }

    @Override public String getModelName() { return delegate.getModelName(); }
    @Override public int getContextWindowSize() { return delegate.getContextWindowSize(); }
    @Override public boolean supportsNativeStructuredOutput() { return delegate.supportsNativeStructuredOutput(); }
    @Override public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }
    @Override public boolean supportsToolChoiceSpecific() { return delegate.supportsToolChoiceSpecific(); }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        // Only ExecutionMiddleware supplies the actual delegate to the official model call.
        return Flux.error(new IllegalStateException("EXECUTION_STRATEGY_MIDDLEWARE_MISSING"));
    }
}
