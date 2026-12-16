package io.agentstudio.agent.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.*;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.*;
import io.agentscope.core.middleware.*;

import reactor.core.publisher.Flux;

import java.util.*;
import java.util.function.Function;

/** Observes the official model stream. Never executes, retries or substitutes a model call. */
public final class ModelEvidenceMiddleware implements MiddlewareBase {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 65536;
    public static final String KEY = "studio.model.evidence";

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        return Flux.defer(
                () -> {
                    var response = new LinkedHashMap<String, ObjectNode>();
                    int[] remaining = {LIMIT};
                    boolean[] truncated = {false};
                    return next.apply(input)
                            .map(
                                    event -> {
                                        if (event instanceof ModelCallStartEvent start) {
                                            var request = JSON.createObjectNode();
                                            request.put("captureKind", "sdk-normalized");
                                            request.put("model", input.model().getModelName());
                                            request.set("messages", safe(input.messages()));
                                            request.set("tools", safe(input.tools()));
                                            var options = request.putObject("parameters");
                                            if (input.options() != null) {
                                                if (input.options().getTemperature() != null)
                                                    options.put(
                                                            "temperature",
                                                            input.options().getTemperature());
                                                if (input.options().getTopP() != null)
                                                    options.put("top_p", input.options().getTopP());
                                                if (input.options().getMaxTokens() != null)
                                                    options.put(
                                                            "max_tokens",
                                                            input.options().getMaxTokens());
                                            }
                                            event.withMetadataEntry(
                                                    KEY,
                                                    Map.of(
                                                            "reply_id",
                                                            start.getReplyId(),
                                                            "request",
                                                            bounded(request)));
                                        } else if (event instanceof TextBlockDeltaEvent delta) {
                                            append(
                                                    response,
                                                    remaining,
                                                    truncated,
                                                    JSON.createObjectNode()
                                                            .put("type", "text")
                                                            .put("block_id", delta.getBlockId())
                                                            .put("delta", delta.getDelta()));
                                        } else if (event instanceof ThinkingBlockDeltaEvent delta) {
                                            // Only actual provider-returned reasoning is recorded,
                                            // never an inferred thought.
                                            append(
                                                    response,
                                                    remaining,
                                                    truncated,
                                                    JSON.createObjectNode()
                                                            .put("type", "reasoning")
                                                            .put("block_id", delta.getBlockId())
                                                            .put("delta", delta.getDelta()));
                                        } else if (event instanceof ToolCallDeltaEvent delta) {
                                            append(
                                                    response,
                                                    remaining,
                                                    truncated,
                                                    JSON.createObjectNode()
                                                            .put("type", "tool_call")
                                                            .put(
                                                                    "tool_call_id",
                                                                    delta.getToolCallId())
                                                            .put("name", delta.getToolCallName())
                                                            .put("delta", delta.getDelta()));
                                        } else if (event instanceof ModelCallEndEvent end) {
                                            var output =
                                                    JSON.createObjectNode()
                                                            .put(
                                                                    "captureKind",
                                                                    "sdk-response-deltas")
                                                            .put("truncated", truncated[0]);
                                            output.set("blocks", safe(response.values()));
                                            event.withMetadataEntry(
                                                    KEY,
                                                    Map.of(
                                                            "reply_id",
                                                            end.getReplyId(),
                                                            "response",
                                                            bounded(output)));
                                        }
                                        return event;
                                    });
                });
    }

    private static void append(
            Map<String, ObjectNode> values, int[] remaining, boolean[] truncated, JsonNode value) {
        String key =
                value.path("type").asText()
                        + ":"
                        + value.path("block_id").asText()
                        + ":"
                        + value.path("tool_call_id").asText();
        var target = values.get(key);
        String delta = value.path("delta").asText();
        if (target == null) {
            if (remaining[0] < value.toString().length()) {
                truncated[0] = true;
                return;
            }
            target = (ObjectNode) value.deepCopy();
            target.put("delta", "");
            values.put(key, target);
            remaining[0] -= target.toString().length();
        }
        if (!value.path("name").asText().isBlank()) target.put("name", value.path("name").asText());
        if (delta.length() <= remaining[0]) {
            target.put("delta", target.path("delta").asText() + delta);
            remaining[0] -= delta.length();
        } else truncated[0] = true;
    }

    private static JsonNode bounded(JsonNode value) {
        String encoded = value.toString();
        if (encoded.length() <= LIMIT) return value;
        return JSON.createObjectNode()
                .put("truncated", true)
                .put("originalChars", encoded.length())
                .put("jsonPrefix", encoded.substring(0, LIMIT));
    }

    static JsonNode safe(Object value) {
        try {
            JsonNode node = JSON.valueToTree(value);
            return redact(node);
        } catch (IllegalArgumentException unsupported) {
            return JSON.createObjectNode().put("unavailable", "serialization_not_supported");
        }
    }

    private static JsonNode redact(JsonNode node) {
        if (node.isObject()) {
            var result = JSON.createObjectNode();
            node.fields()
                    .forEachRemaining(
                            e -> {
                                String key =
                                        e.getKey()
                                                .toLowerCase(Locale.ROOT)
                                                .replace("_", "")
                                                .replace("-", "");
                                result.set(
                                        e.getKey(),
                                        key.contains("apikey")
                                                        || key.contains("authorization")
                                                        || key.contains("password")
                                                        || key.contains("secret")
                                                        || key.equals("accesstoken")
                                                        || key.equals("cookie")
                                                ? TextNode.valueOf("[REDACTED]")
                                                : redact(e.getValue()));
                            });
            return result;
        }
        if (node.isArray()) {
            var result = JSON.createArrayNode();
            for (var item : node) result.add(redact(item));
            return result;
        }
        if (node.isTextual())
            return TextNode.valueOf(
                    node.asText()
                            .replaceAll("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+", "Bearer [REDACTED]")
                            .replaceAll("\\bsk-[A-Za-z0-9_-]{10,}", "[REDACTED]"));
        return node;
    }
}
