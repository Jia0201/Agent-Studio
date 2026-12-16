package io.agentstudio.platform.execution;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.platform.persistence.ConfigurationStore;

/** Derived only from the root tool's successful receipt for this run's pinned revision. */
final class PlanProgress {
    private PlanProgress() {}

    static void project(JsonNode policy, JsonNode event, ObjectNode payload) {
        if (policy == null
                || !"plan".equals(policy.path("mode").asText())
                || !policy.path("showProgress").asBoolean(false)
                || !"agent.tool_result".equals(LegacyExecutionProjection.type(event))
                || !LegacyExecutionProjection.root(event)
                || payload.path("truncated").asBoolean()
                || !"SUCCESS".equals(payload.path("state").asText())
                || !"studio_plan".equals(payload.path("name").asText(payload.path("toolName").asText()))
                || !"studio_plan".equals(payload.path("toolName").asText("studio_plan"))) return;
        String raw = payload.path("output").asText(payload.path("text").asText(""));
        if (raw.isBlank() || raw.length() > 2048) return;
        try {
            JsonNode result = ConfigurationStore.JSON.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .readTree(raw);
            if (!"studio_plan".equals(result.path("kind").asText())
                    || !result.path("visible").isBoolean() || !result.path("visible").booleanValue()
                    || !integer(result.path("total"), 1, policy.path("steps").asInt(20))
                    || !integer(result.path("revision"), 1, 1 + (policy.path("replan").asBoolean()
                            ? policy.path("replans").asInt(3) : 0))
                    || !integer(result.path("completed"), 0, result.path("total").intValue())) return;
            payload.putObject("studioProgress")
                    .put("kind", "studio_plan").put("visible", true)
                    .put("revision", result.path("revision").intValue())
                    .put("total", result.path("total").intValue())
                    .put("completed", result.path("completed").intValue());
        } catch (java.io.IOException ignored) {
            // An invalid receipt must not conceal the original event or break cursor replay.
        }
    }

    private static boolean integer(JsonNode n, int min, int max) {
        return n.isIntegralNumber() && n.canConvertToInt() && n.intValue() >= min && n.intValue() <= max;
    }
}
