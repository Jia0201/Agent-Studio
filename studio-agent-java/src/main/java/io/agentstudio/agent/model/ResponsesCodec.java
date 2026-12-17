package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import java.util.function.Consumer;

/** Translates only model I/O. AgentScope still owns tools, authorization, history and the agent loop. */
final class ResponsesCodec extends ModelWireCodec {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String key;
    private final StringBuilder emitted = new StringBuilder();
    private final Set<String> allowedTools = new HashSet<>();
    private final Map<Integer, JsonNode> pending = new HashMap<>();
    private final Map<Integer, StringBuilder> arguments = new HashMap<>();
    private boolean reasoning;
    private String responseId;

    private final ResponsesTurn turn;

    ResponsesCodec(String key) { this(key, null); }

    ResponsesCodec(String key, ResponsesTurn turn) {
        this.key = key;
        this.turn = turn;
    }

    static final class MissingContinuation extends IOException {}

    String request(String encoded, boolean stream) throws IOException {
        var chat = JSON.readTree(encoded);
        var out = JSON.createObjectNode().put("store", false).put("stream", stream);
        for (var field : List.of("model", "temperature", "top_p", "parallel_tool_calls"))
            if (chat.hasNonNull(field)) out.set(field, chat.get(field));
        for (var field : List.of("max_tokens", "max_completion_tokens"))
            if (chat.hasNonNull(field)) out.set("max_output_tokens", chat.get(field));
        if (chat.hasNonNull("reasoning_effort"))
            out.putObject("reasoning").set("effort", chat.get("reasoning_effort"));
        if (chat.hasNonNull("response_format")) {
            var format = chat.path("response_format");
            var text = out.putObject("text").putObject("format");
            if (format.path("json_schema") instanceof ObjectNode schema) text.setAll(schema);
            text.set("type", format.path("type"));
        }
        var input = out.putArray("input");
        for (var message : chat.path("messages")) {
            var role = message.path("role").asText();
            var content = message.path("content");
            if ("tool".equals(role)) {
                input.addObject().put("type","function_call_output")
                        .put("call_id", required(message, "tool_call_id"))
                        .put("output", content.isTextual() ? content.textValue() : content.toString());
                continue;
            }
            if (content.isTextual() && (!content.asText().isEmpty() || message.path("tool_calls").isEmpty()))
                input.addObject().put("role", role).put("content", content.asText());
            if (content.isArray()) {
                var parts = input.addObject().put("role", role).putArray("content");
                for (var part : content) {
                    switch (part.path("type").asText()) {
                        case "text" -> parts.addObject().put("type", "input_text").set("text", part.get("text"));
                        case "image_url" -> parts.addObject().put("type", "input_image")
                                .put("image_url", required(part.path("image_url"), "url"));
                        default -> throw new IOException();
                    }
                }
            }
            for (var call : message.path("tool_calls")) {
                var fn = call.path("function");
                if (turn != null) turn.append(input, required(call, "id"), required(fn, "name"));
                input.addObject().put("type", "function_call").put("call_id", required(call, "id"))
                        .put("name", required(fn, "name")).put("arguments", required(fn, "arguments"));
            }
        }
        for (var tool : chat.path("tools")) {
            if (!(tool.path("function") instanceof ObjectNode function)) throw new IOException();
            allowedTools.add(required(function, "name"));
            var entry = out.withArray("tools").addObject();
            entry.setAll(function);
            entry.put("type", "function");
            // Preserve Chat's optional schema fields when the SDK has not selected strict mode.
            if (!entry.hasNonNull("strict")) entry.put("strict", false);
        }
        if (turn != null && !allowedTools.isEmpty()) out.putArray("include").add("reasoning.encrypted_content");
        var choice = chat.path("tool_choice");
        if (choice.isTextual()) out.set("tool_choice", choice);
        else if (choice.isObject()) out.putObject("tool_choice").put("type", "function")
                .put("name", required(choice.path("function"), "name"));
        return out.toString();
    }

    /** Emit text deltas immediately. Release tool calls only after an unambiguous completion. */
    boolean event(String data, Consumer<String> send) throws IOException {
        var event = JSON.readTree(data);
        if (event.hasNonNull("error")) throw new IOException();
        identify(event.path("response_id"));
        identify(event.at("/response/id"));
        switch (required(event, "type")) {
            case "error", "response.failed", "response.incomplete", "response.cancelled" ->
                    throw new IOException();
            case "response.output_text.delta" -> {
                var text = event.path("delta");
                if (!text.isTextual()) throw new IOException();
                int start = emitted.length();
                emitted.append(text.textValue());
                if (emitted.indexOf(key, Math.max(0, start - key.length())) >= 0) throw new IOException();
                var chunk = envelope(true);
                ((ObjectNode) chunk.at("/choices/0/delta")).put("content", text.textValue());
                send.accept(chunk.toString());
            }
            case "response.output_item.added", "response.output_item.done" -> {
                var item = event.path("item");
                if ("reasoning".equals(item.path("type").asText())) reasoning = true;
                if ("function_call".equals(item.path("type").asText())) {
                    int index = index(event);
                    var previous = pending.put(index, item);
                    if (previous != null) {
                        if (!event.path("type").asText().endsWith(".done")) throw new IOException();
                        verifyCall(previous, item);
                    }
                    if (event.path("type").asText().endsWith(".done"))
                        verifyArguments(index, required(item, "arguments"));
                }
            }
            case "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                int index = index(event);
                var item = pending.get(index);
                if (item == null || event.has("item_id") && !event.get("item_id").equals(item.get("id")))
                    throw new IOException();
                if (event.has("arguments")) verifyArguments(index, required(event, "arguments"));
                else if (event.path("delta").isTextual())
                    arguments.computeIfAbsent(index, ignored -> new StringBuilder()).append(event.get("delta").textValue());
                else throw new IOException();
            }
            case "response.completed" -> {
                send.accept(finish(event.path("response"), true));
                return true;
            }
            default -> { /* creation, lifecycle and progress events have no Chat delta */ }
        }
        return false;
    }

    String complete(String data, boolean stream) throws IOException {
        return finish(JSON.readTree(data), stream);
    }

    private String finish(JsonNode response, boolean stream) throws IOException {
        if (!"completed".equals(response.path("status").asText()) || response.hasNonNull("error"))
            throw new IOException();
        identify(response.path("id"));
        var text = new StringBuilder();
        var calls = JSON.createArrayNode();
        var ids = new HashSet<String>();
        var output = response.path("output");
        if (output.isArray()) {
            for (var item : output) {
                if ("reasoning".equals(item.path("type").asText())) reasoning = true;
                if ("function_call".equals(item.path("type").asText())) addCall(calls, ids, item);
                if ("message".equals(item.path("type").asText()))
                    for (var part : item.path("content")) {
                        if ("output_text".equals(part.path("type").asText())) text.append(part.path("text").asText());
                        if ("refusal".equals(part.path("type").asText())) text.append(part.path("refusal").asText());
                    }
            }
        }
        for (var call : pending.entrySet()) {
            var item = output.path(call.getKey());
            verifyCall(call.getValue(), item);
            verifyArguments(call.getKey(), required(item, "arguments"));
        }
        String result = text.toString();
        if (!result.isEmpty() && (!result.startsWith(emitted.toString()) || result.contains(key)))
            throw new IOException();
        if (reasoning && !calls.isEmpty()) {
            if (turn == null) throw new MissingContinuation();
            turn.remember(output, key);
        }
        var envelope = envelope(stream);
        var choice = (ObjectNode) envelope.at("/choices/0");
        var message = (ObjectNode) choice.get(stream ? "delta" : "message");
        if (result.length() > emitted.length()) message.put("content", result.substring(emitted.length()));
        if (!calls.isEmpty()) message.set("tool_calls", calls);
        choice.put("finish_reason", calls.isEmpty() ? "stop" : "tool_calls");
        var usage = response.path("usage");
        if (usage.hasNonNull("input_tokens") && usage.hasNonNull("output_tokens")) {
            var normalized = envelope.putObject("usage");
            normalized.set("prompt_tokens", usage.get("input_tokens"));
            normalized.set("completion_tokens", usage.get("output_tokens"));
            if (usage.has("input_tokens_details")) normalized.set("prompt_tokens_details", usage.get("input_tokens_details"));
            if (usage.has("output_tokens_details")) normalized.set("completion_tokens_details", usage.get("output_tokens_details"));
        }
        return envelope.toString();
    }

    private void addCall(ArrayNode calls, Set<String> ids, JsonNode item) throws IOException {
        String id = required(item, "call_id"), name = required(item, "name"), args = required(item, "arguments");
        if (!allowedTools.contains(name) || !"completed".equals(item.path("status").asText("completed"))
                || !ids.add(id) || id.contains(key) || name.contains(key) || args.contains(key)
                || !JSON.readTree(args).isObject()) throw new IOException();
        int index = calls.size();
        calls.addObject().put("index", index).put("id", id).put("type", "function")
                .putObject("function").put("name", name).put("arguments", args);
    }

    private static void verifyCall(JsonNode first, JsonNode last) throws IOException {
        for (var field : List.of("type", "id", "call_id", "name"))
            if (first.has(field) && !first.get(field).equals(last.get(field))) throw new IOException();
    }

    private void verifyArguments(int index, String complete) throws IOException {
        var value = arguments.putIfAbsent(index, new StringBuilder(complete));
        if (value != null && !complete.contentEquals(value)) throw new IOException();
    }

    private void identify(JsonNode value) throws IOException {
        if (!value.isTextual()) return;
        if (value.textValue().contains(key) || responseId != null && !responseId.equals(value.textValue()))
            throw new IOException();
        responseId = value.textValue();
    }

    private ObjectNode envelope(boolean stream) {
        var out = JSON.createObjectNode().put("object", stream ? "chat.completion.chunk" : "chat.completion");
        if (responseId != null) out.put("id", responseId);
        out.putArray("choices").addObject().put("index", 0)
                .putObject(stream ? "delta" : "message").put("role", "assistant");
        return out;
    }

    private static String required(JsonNode node, String field) throws IOException {
        var value = node.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) throw new IOException();
        return value.textValue();
    }

    private static int index(JsonNode event) throws IOException {
        var index = event.path("output_index");
        if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0) throw new IOException();
        return index.intValue();
    }
}
