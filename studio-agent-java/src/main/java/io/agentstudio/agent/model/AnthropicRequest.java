package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.Set;

/** Translate the common AgentScope/Gateway chat body to Messages without accepting wire overrides. */
final class AnthropicRequest {
    private AnthropicRequest() {}

    static String encode(ObjectMapper json, JsonNode chat, boolean stream, Set<String> allowed)
            throws IOException {
        var out = json.createObjectNode().put("model", required(chat, "model")).put("stream", stream);
        for (String key : List.of("temperature", "top_p", "top_k")) {
            if (chat.hasNonNull(key)) out.set(key, chat.get(key));
        }
        var limit = chat.hasNonNull("max_completion_tokens")
                ? chat.get("max_completion_tokens") : chat.path("max_tokens");
        if (!limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue() < 1)) throw new IOException();
        out.put("max_tokens", limit.asInt(4096));
        if (chat.hasNonNull("response_format") || chat.hasNonNull("reasoning_effort"))
            throw new IOException("Unsupported Messages option");

        for (var tool : chat.path("tools")) {
            var function = tool.path("function");
            String name = required(function, "name");
            if (!allowed.add(name) || !function.path("parameters").isObject()
                    || !"function".equals(tool.path("type").asText())) throw new IOException();
            var spec = out.withArray("tools").addObject().put("name", name);
            if (function.hasNonNull("description")) spec.set("description", function.get("description"));
            spec.set("input_schema", function.get("parameters"));
            if (function.hasNonNull("strict")) spec.set("strict", function.get("strict"));
        }
        var choice = chat.path("tool_choice");
        if (!choice.isMissingNode() && !choice.isNull()) {
            var selection = out.putObject("tool_choice");
            if (choice.isObject()) {
                String name = required(choice.path("function"), "name");
                if (!allowed.contains(name)) throw new IOException();
                selection.put("type", "tool").put("name", name);
                allowed.retainAll(Set.of(name));
            } else {
                if ("none".equals(choice.asText())) allowed.clear();
                selection.put("type", switch (choice.asText()) {
                    case "required" -> "any";
                    case "none", "auto" -> choice.asText();
                    default -> throw new IOException();
                });
            }
        }
        if (!allowed.isEmpty() && chat.has("parallel_tool_calls")
                && !chat.path("parallel_tool_calls").asBoolean()) {
            var selection = out.withObject("/tool_choice");
            if (!selection.has("type")) selection.put("type", "auto");
            if (!"none".equals(selection.path("type").asText())) selection.put("disable_parallel_tool_use", true);
        }

        var messages = out.putArray("messages");
        var system = new StringBuilder();
        for (var message : chat.path("messages")) {
            var role = required(message, "role");
            var content = message.path("content");
            if ("system".equals(role)) {
                if (!messages.isEmpty()) throw new IOException("Unsupported mid-turn system message");
                if (content.isTextual()) addSystem(system, content);
                else if (content.isArray()) {
                    for (var block : content) {
                        if (!"text".equals(required(block, "type"))) throw new IOException();
                        addSystem(system, block.path("text"));
                    }
                } else throw new IOException();
                continue;
            }
            boolean tool = "tool".equals(role);
            if (!tool && !"assistant".equals(role) && !"user".equals(role)) throw new IOException();
            // Consecutive tool results must be in one user turn, before any user text.
            var parts = blocks(messages, tool ? "user" : role);
            if (tool) {
                var result = parts.addObject().put("type", "tool_result")
                        .put("tool_use_id", required(message, "tool_call_id"));
                if (content.isTextual()) result.put("content", content.asText());
                else addContent(result.putArray("content"), content);
                continue;
            }
            addContent(parts, content);
            for (var call : message.path("tool_calls")) {
                if (!"assistant".equals(role)) throw new IOException();
                var fn = call.path("function");
                var input = json.readTree(required(fn, "arguments"));
                if (!input.isObject()) throw new IOException();
                parts.addObject().put("type", "tool_use").put("id", required(call, "id"))
                        .put("name", required(fn, "name")).set("input", input);
            }
            if (parts.isEmpty()) throw new IOException("Empty Messages turn");
        }
        if (messages.isEmpty()) throw new IOException();
        if (!system.isEmpty()) out.put("system", system.toString());
        return out.toString();
    }

    private static void addSystem(StringBuilder system, JsonNode text) throws IOException {
        if (!text.isTextual()) throw new IOException();
        if (text.textValue().isEmpty()) return;
        if (!system.isEmpty()) system.append("\n\n");
        system.append(text.textValue());
    }

    private static ArrayNode blocks(ArrayNode messages, String role) {
        if (!messages.isEmpty() && role.equals(messages.get(messages.size() - 1).path("role").asText()))
            return (ArrayNode) messages.get(messages.size() - 1).get("content");
        return messages.addObject().put("role", role).putArray("content");
    }

    private static void addContent(ArrayNode parts, JsonNode content) throws IOException {
        if (content.isMissingNode() || content.isNull()) return;
        if (content.isTextual()) {
            if (!content.asText().isEmpty()) parts.addObject().put("type", "text").set("text", content);
            return;
        }
        if (!content.isArray()) throw new IOException();
        for (var part : content) {
            switch (required(part, "type")) {
                case "text" -> {
                    if (!part.path("text").isTextual()) throw new IOException();
                    addContent(parts, part.path("text"));
                }
                case "image_url" -> media(parts, required(part.path("image_url"), "url"), false);
                case "file" -> media(parts, required(part.path("file"), "file_data"), true);
                default -> throw new IOException("Unsupported Messages content");
            }
        }
    }

    private static void media(ArrayNode out, String uri, boolean pdf) throws IOException {
        // Only inline data. Never delegate fetching a model-generated URL to the provider.
        int offset = uri.indexOf(";base64,");
        if (!uri.startsWith("data:") || offset < 6 || offset + 8 >= uri.length()) throw new IOException();
        String type = uri.substring(5, offset);
        if (pdf ? !"application/pdf".equals(type)
                : !Set.of("image/png", "image/jpeg", "image/webp", "image/gif").contains(type))
            throw new IOException();
        out.addObject().put("type", pdf ? "document" : "image").putObject("source")
                .put("type", "base64").put("media_type", type).put("data", uri.substring(offset + 8));
    }

    static String required(JsonNode node, String field) throws IOException {
        var value = node.path(field);
        if (!value.isTextual() || value.textValue().isBlank()) throw new IOException();
        return value.textValue();
    }
}
