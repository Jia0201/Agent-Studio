package io.agentstudio.platform;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.contracts.ContractValidator;
import java.util.Map;
import static io.agentstudio.platform.Jdbc.*;

/** Adapter is resolved from the frozen deployment, never supplied by a parameter. */
final class AgentModelParameters {
    private static final Map<String, ContractValidator> SCHEMAS = Map.of(
        "openai", schema("openaiParameters"),
        "openai-responses", schema("openairesponsesParameters"),
        "anthropic", schema("anthropicParameters"));

    private static ContractValidator schema(String definition) {
        return new ContractValidator("agent-definition.v1.schema.json", definition);
    }

    static void validate(String adapter, JsonNode parameters) {
        if (adapter.isEmpty()) adapter = "openai";
        var validator = SCHEMAS.get(adapter);
        if (validator == null) throw fail(422, "AGENT_MODEL_ADAPTER_UNSUPPORTED");
        if (!parameters.isObject()) throw fail(422, "AGENT_PARAMETER_INVALID");
        var keys = ModelParameterKeys.PARAMETERS.get(adapter);
        parameters.fieldNames().forEachRemaining(key -> {
            if (!keys.contains(key)) throw fail(422, "AGENT_PARAMETER_UNSUPPORTED");
        });
        if (parameters.has("reasoning_effort") &&
            !ModelParameterKeys.REASONING_EFFORTS.get(adapter).contains(parameters.path("reasoning_effort").asText()))
            throw fail(422, "AGENT_REASONING_EFFORT_UNSUPPORTED");
        if (adapter.equals("anthropic")) validateAnthropic(parameters);
        if (!validator.valid(parameters)) throw fail(422, "AGENT_PARAMETER_INVALID");
    }

    private static void validateAnthropic(JsonNode parameters) {
        var maximum = parameters.path("max_tokens");
        if (!maximum.isIntegralNumber() || maximum.bigIntegerValue().signum() <= 0)
            throw fail(422, "ANTHROPIC_MAX_TOKENS_REQUIRED");
        var thinking = parameters.path("thinking");
        if (!thinking.path("type").asText().equals("enabled")) return;
        var budget = thinking.path("budget_tokens");
        if (!budget.isIntegralNumber() || budget.bigIntegerValue().signum() <= 0)
            throw fail(422, "ANTHROPIC_THINKING_BUDGET_REQUIRED");
        if (budget.bigIntegerValue().compareTo(maximum.bigIntegerValue()) >= 0)
            throw fail(422, "ANTHROPIC_THINKING_BUDGET_EXCEEDS_MAX_TOKENS");
        if (parameters.has("temperature") || parameters.has("top_p"))
            throw fail(422, "ANTHROPIC_THINKING_SAMPLING_CONFLICT");
    }
}
