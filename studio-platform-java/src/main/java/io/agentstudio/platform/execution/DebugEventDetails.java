package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.contracts.ContractValidator;

/** Keep the private extension only for the exact scoped runtime read and declared event phase. */
final class DebugEventDetails {
    private static final String SCHEMA = "debug-execution-details.v1.schema.json";
    private static final ContractValidator MODEL = new ContractValidator(SCHEMA, "model");
    private static final ContractValidator INPUT = new ContractValidator(SCHEMA, "input");
    private static final ContractValidator OUTPUT = new ContractValidator(SCHEMA, "output");

    private DebugEventDetails() {}

    static void filter(ObjectNode event, String requestedRun) {
        event.remove("debugDetails");
        if (!(event.get("payload") instanceof ObjectNode payload)) return;
        JsonNode details = payload.remove("debugDetails");
        if (details == null || requestedRun == null || !requestedRun.equals(event.path("run_id").textValue())
                || !requestedRun.equals(event.path("runId").textValue())
                || !requestedRun.equals(payload.path("run_id").textValue())) return;
        var validator = switch (event.path("type").asText()) {
            case "span.model_request_end" -> MODEL;
            case "tool.call", "span.agent.start" -> INPUT;
            case "tool.result", "span.agent.end" -> OUTPUT;
            default -> null;
        };
        if (validator != null && validator.valid(details)) payload.set("debugDetails", details);
    }
}
