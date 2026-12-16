package io.agentstudio.agent.model;

import static io.agentstudio.agent.model.AnthropicRequest.required;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** Anthropic Messages wire adapter. AgentScope owns the conversation and all tool execution. */
final class AnthropicCodec extends ModelWireCodec {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String key;
    private final Set<String> allowed = new HashSet<>();
    private final Set<String> toolIds = new HashSet<>();
    private final ArrayNode calls = JSON.createArrayNode();
    private final StringBuilder arguments = new StringBuilder();
    private String id;
    private String reason;
    private boolean finalizing;
    private int index;
    private JsonNode block;
    private JsonNode inputTokens;
    private JsonNode outputTokens;
    private String withheld = "";

    AnthropicCodec(String key) { this.key = key; }

    @Override String request(String chat, boolean stream) throws IOException {
        try {
            return AnthropicRequest.encode(JSON, JSON.readTree(chat), stream, allowed);
        } catch (IOException | RuntimeException rejected) {
            throw new IOException("Invalid Messages request");
        }
    }

    @Override String complete(String data, boolean stream) throws IOException {
        try {
            JsonNode message = JSON.readTree(data);
            start(message);
            if (!message.path("content").isArray()) throw new IOException();
            var text = new StringBuilder();
            for (var item : message.path("content")) {
                switch (required(item, "type")) {
                    case "text" -> text.append(text(item));
                    case "tool_use" -> tool(item, item.path("input"));
                    default -> throw new IOException();
                }
            }
            if (text.indexOf(key) >= 0) throw new IOException();
            reason = required(message, "stop_reason");
            outputTokens = message.at("/usage/output_tokens");
            return finish(stream, text.toString());
        } catch (IOException | RuntimeException rejected) {
            // Parser exceptions can include the payload and upstream secrets.
            throw new IOException("Invalid Messages response");
        }
    }

    @Override boolean event(String data, Consumer<String> send) throws IOException {
        try {
            JsonNode event = JSON.readTree(data);
            String type = required(event, "type");
            if (event.hasNonNull("error")) throw new IOException();
            if ("ping".equals(type)) return false;
            if ("message_start".equals(type)) {
                var message = event.path("message");
                start(message);
                if (!message.path("content").isArray() || !message.get("content").isEmpty())
                    throw new IOException();
                return false;
            }
            if (id == null) throw new IOException();
            if ("message_stop".equals(type)) {
                // Do not release a single tool until the terminal event and all blocks are valid.
                send.accept(finish(true, withheld));
                return true;
            }
            if ("message_delta".equals(type)) {
                if (block != null) throw new IOException();
                // Usage is cumulative. Several message deltas may precede the terminal event.
                finalizing = true;
                var delta = event.path("delta");
                if (delta.hasNonNull("stop_reason")) {
                    String next = required(delta, "stop_reason");
                    if (reason != null && !reason.equals(next)) throw new IOException();
                    reason = next;
                }
                var usage = event.path("usage");
                if (usage.has("input_tokens")) inputTokens = usage.get("input_tokens");
                if (usage.has("output_tokens")) outputTokens = usage.get("output_tokens");
                return false;
            }
            if (finalizing) throw new IOException();
            if (!event.path("index").isIntegralNumber() || !event.path("index").canConvertToInt()
                    || event.get("index").intValue() != index) throw new IOException();
            if ("content_block_start".equals(type)) {
                if (block != null) throw new IOException();
                block = event.path("content_block");
                switch (required(block, "type")) {
                    case "text" -> emit(text(block), send);
                    case "tool_use" -> {
                        if (!block.path("input").isObject()) throw new IOException();
                        arguments.setLength(0);
                    }
                    // The common transcript cannot replay signed thinking or server-side tools.
                    default -> throw new IOException();
                }
                return false;
            }
            if (block == null) throw new IOException();
            boolean tool = "tool_use".equals(block.path("type").asText());
            if ("content_block_delta".equals(type)) {
                var delta = event.path("delta");
                String kind = required(delta, "type");
                if (!tool && "text_delta".equals(kind)) emit(text(delta), send);
                else if (tool && "input_json_delta".equals(kind) && delta.path("partial_json").isTextual())
                    arguments.append(delta.get("partial_json").textValue());
                else throw new IOException();
                return false;
            }
            if (!"content_block_stop".equals(type)) throw new IOException();
            if (tool) {
                JsonNode input = block.get("input");
                if (!arguments.isEmpty()) {
                    if (!input.isEmpty()) throw new IOException();
                    input = JSON.readTree(arguments.toString());
                }
                tool(block, input);
            }
            index++;
            block = null;
            return false;
        } catch (IOException | RuntimeException rejected) {
            throw new IOException("Invalid Messages stream");
        }
    }

    private void start(JsonNode message) throws IOException {
        if (id != null || !"message".equals(required(message, "type"))
                || !"assistant".equals(required(message, "role")) || message.hasNonNull("error"))
            throw new IOException();
        id = required(message, "id");
        if (id.contains(key)) throw new IOException();
        inputTokens = message.at("/usage/input_tokens");
    }

    private static String text(JsonNode item) throws IOException {
        if (!item.path("text").isTextual()) throw new IOException();
        return item.get("text").textValue();
    }

    /** Withhold only a possible partial credential echo across event boundaries. */
    private void emit(String text, Consumer<String> send) throws IOException {
        String value = withheld + text;
        if (value.contains(key)) throw new IOException();
        int tail = Math.min(value.length(), key.length() - 1);
        while (tail > 0 && !value.regionMatches(value.length() - tail, key, 0, tail)) tail--;
        int end = value.length() - tail;
        withheld = value.substring(end);
        if (end > 0) send.accept(envelope(true, value.substring(0, end)).toString());
    }

    private void tool(JsonNode item, JsonNode input) throws IOException {
        String name = required(item, "name");
        String callId = required(item, "id");
        if (!allowed.contains(name) || !toolIds.add(callId) || !input.isObject() || calls.size() >= 32
                || name.contains(key) || callId.contains(key) || input.toString().contains(key))
            throw new IOException();
        int position = calls.size();
        calls.addObject().put("index", position).put("type", "function").put("id", callId)
                .putObject("function").put("name", name).put("arguments", input.toString());
    }

    private ObjectNode envelope(boolean stream, String text) {
        var out = JSON.createObjectNode().put("id", id)
                .put("object", stream ? "chat.completion.chunk" : "chat.completion");
        var message = out.putArray("choices").addObject().put("index", 0)
                .putObject(stream ? "delta" : "message").put("role", "assistant");
        if (!text.isEmpty()) message.put("content", text);
        return out;
    }

    private String finish(boolean stream, String text) throws IOException {
        if (block != null || reason == null) throw new IOException();
        boolean tools = "tool_use".equals(reason);
        if (tools) {
            if (calls.isEmpty()) throw new IOException();
        } else if (!calls.isEmpty() || !Set.of("end_turn", "stop_sequence").contains(reason)) {
            throw new IOException();
        }
        var out = envelope(stream, text);
        var choice = (ObjectNode) out.at("/choices/0");
        choice.put("finish_reason", tools ? "tool_calls" : "stop");
        if (tools) ((ObjectNode) choice.get(stream ? "delta" : "message")).set("tool_calls", calls);
        if (tokens(inputTokens) && tokens(outputTokens)) {
            var usage = out.putObject("usage");
            usage.set("prompt_tokens", inputTokens);
            usage.set("completion_tokens", outputTokens);
        }
        return out.toString();
    }

    private static boolean tokens(JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }
}
