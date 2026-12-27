package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

/** One private root run. History reads replay the ordered prefix, including completed calls. */
final class BuilderAgentSteps {
    private final ArrayNode steps = JSON.createArrayNode();
    private final Consumer<JsonNode> progress;
    private long lastSequence;

    BuilderAgentSteps(Consumer<JsonNode> progress) {
        this.progress = progress;
    }

    static boolean belongsToRoot(JsonNode event, String session, String run) {
        if (!ExecutionEventProjector.unambiguousRoot(event)) return false;
        for (var node : List.of(event, event.path("payload"))) {
            for (String field : List.of("runId", "run_id"))
                if (node.hasNonNull(field) && !run.equals(node.path(field).textValue())) return false;
            for (String field : List.of("sessionId", "session_id"))
                if (node.hasNonNull(field) && !session.equals(node.path(field).textValue())) return false;
        }
        return true;
    }

    void model(JsonNode event, String type) {
        append(event, type.equals("span.model_request_start") ? "model_start" : "model_end", null);
    }

    // Called only after BuilderRunRecords has authorized this particular tool event.
    void tool(JsonNode event, String type, String name) {
        boolean call = type.equals("tool.call") || type.equals("agent.tool_use");
        append(event, call ? "tool_start" : "tool_end", name);
    }

    private void append(JsonNode event, String kind, String tool) {
        long sequence = LegacyExecutionProjection.sequence(event);
        if (sequence <= lastSequence) return;
        lastSequence = sequence;
        String at = LegacyExecutionProjection.time(event);
        var record = steps.addObject().put("step", "agent").put("seq", Long.toString(sequence)).put("kind", kind)
                .put("at", at == null ? Instant.now().toString() : at);
        if (tool != null) record.put("tool", tool);
        var payload = event.path("payload");
        var iteration = payload.path("iteration");
        if (iteration.isIntegralNumber() && iteration.canConvertToInt() && iteration.intValue() > 0)
            record.put("iteration", iteration.intValue());
        if (kind.endsWith("_end") && ("failed".equals(payload.path("status").textValue())
                || payload.path("isError").asBoolean(false) || payload.path("is_error").asBoolean(false)))
            record.put("failed", true);
        if (progress != null) progress.accept(record.deepCopy());
    }

    void attach(ObjectNode turn) {
        turn.set("agentSteps", steps.deepCopy());
    }
}
