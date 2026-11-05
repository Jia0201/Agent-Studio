package io.agentstudio.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Set;

/** Reject invalid frozen parameters before creating any HTTP client. */
final class ModelParameters {
    static void validate(String adapter, JsonNode parameters) {
        if (!parameters.isObject()) throw new IllegalArgumentException("MODEL_PARAMETER_INVALID");
        var keys = ModelParameterKeys.PARAMETERS.get(adapter);
        parameters.fieldNames().forEachRemaining(key -> {
            if (!keys.contains(key)) throw new IllegalArgumentException(switch (adapter) {
                case "anthropic" -> "ANTHROPIC_PARAMETER_NOT_SUPPORTED";
                case "openai-responses" -> "RESPONSES_PARAMETER_NOT_SUPPORTED";
                default -> "MODEL_PARAMETER_NOT_SUPPORTED";
            });
        });
        if (parameters.has("reasoning_effort") &&
            !ModelParameterKeys.REASONING_EFFORTS.get(adapter).contains(parameters.path("reasoning_effort").asText()))
            throw new IllegalArgumentException("AGENT_REASONING_EFFORT_UNSUPPORTED");
        if (!adapter.equals("anthropic")) return;
        var maximum = parameters.path("max_tokens");
        if (!maximum.isIntegralNumber() || maximum.bigIntegerValue().signum() <= 0)
            throw new IllegalArgumentException("ANTHROPIC_MAX_TOKENS_REQUIRED");
        if (!parameters.has("thinking")) return;
        var thinking = parameters.path("thinking");
        if (!thinking.isObject() || !Set.of("enabled", "disabled").contains(thinking.path("type").asText()))
            throw new IllegalArgumentException("MODEL_PARAMETER_INVALID");
        thinking.fieldNames().forEachRemaining(key -> {
            if (!Set.of("type", "budget_tokens").contains(key))
                throw new IllegalArgumentException("MODEL_PARAMETER_INVALID");
        });
        if (!thinking.path("type").asText().equals("enabled")) return;
        var budget = thinking.path("budget_tokens");
        if (!budget.isIntegralNumber() || budget.bigIntegerValue().signum() <= 0)
            throw new IllegalArgumentException("ANTHROPIC_THINKING_BUDGET_REQUIRED");
        if (budget.bigIntegerValue().compareTo(maximum.bigIntegerValue()) >= 0)
            throw new IllegalArgumentException("ANTHROPIC_THINKING_BUDGET_EXCEEDS_MAX_TOKENS");
        if (parameters.has("temperature") || parameters.has("top_p"))
            throw new IllegalArgumentException("ANTHROPIC_THINKING_SAMPLING_CONFLICT");
    }
}
