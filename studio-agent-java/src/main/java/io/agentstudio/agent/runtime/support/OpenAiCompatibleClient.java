package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Single-attempt OpenAI-compatible chat completions client shared by Pi and Google ADK runtimes.
 * Never retries failed or unknown calls automatically.
 */
public final class OpenAiCompatibleClient {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record ChatMessage(
            String role,
            String content,
            String toolCallId,
            String name,
            List<ToolCall> toolCalls) {

        public static ChatMessage system(String content) {
            return new ChatMessage("system", content, null, null, List.of());
        }

        public static ChatMessage user(String content) {
            return new ChatMessage("user", content, null, null, List.of());
        }

        public static ChatMessage assistant(String content, List<ToolCall> toolCalls) {
            return new ChatMessage(
                    "assistant",
                    content,
                    null,
                    null,
                    toolCalls == null ? List.of() : List.copyOf(toolCalls));
        }

        public static ChatMessage tool(String toolCallId, String name, String content) {
            return new ChatMessage("tool", content, toolCallId, name, List.of());
        }
    }

    public record ToolDefinition(String name, String description, JsonNode parametersSchema) {}

    public record ToolCall(String id, String name, String argumentsJson) {}

    public record CompletionResult(
            String text, String reasoning, List<ToolCall> toolCalls, String finishReason) {}

    public interface StreamListener {
        default void onTextDelta(String delta) {}

        default void onReasoningDelta(String delta) {}
    }

    private final HttpClient http;

    public OpenAiCompatibleClient() {
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    public CompletionResult complete(
            RuntimeModelConfig model,
            List<ChatMessage> messages,
            List<ToolDefinition> tools,
            boolean stream,
            AtomicBoolean cancelled,
            StreamListener listener)
            throws Exception {
        if (cancelled != null && cancelled.get()) {
            throw new InterruptedException("Run cancelled before model invocation");
        }
        URI endpoint = chatCompletionsUri(model.baseUrl());
        ObjectNode body = requestBody(model, messages, tools, stream);
        io.agentstudio.agent.model.KnowledgeMessages.apply(body, model);

        return send(model, stream, cancelled, listener, endpoint, body);
    }

    public static ObjectNode requestBody(RuntimeModelConfig model, List<ChatMessage> messages,
            List<ToolDefinition> tools, boolean stream) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", model.modelName());
        body.put("stream", stream);
        if (model.temperature() != null) {
            body.put("temperature", model.temperature());
        }
        if (model.topP() != null) {
            body.put("top_p", model.topP());
        }
        if (model.maxTokens() != null) {
            body.put("max_tokens", model.maxTokens());
        }
        ArrayNode msgArray = body.putArray("messages");
        for (ChatMessage msg : messages) {
            ObjectNode item = msgArray.addObject();
            item.put("role", msg.role());
            if (msg.content() != null) {
                item.put("content", msg.content());
            } else if ("assistant".equals(msg.role()) && !msg.toolCalls().isEmpty()) {
                item.putNull("content");
            } else {
                item.put("content", "");
            }
            if (msg.toolCallId() != null) {
                item.put("tool_call_id", msg.toolCallId());
            }
            if (msg.name() != null && "tool".equals(msg.role())) {
                item.put("name", msg.name());
            }
            if (!msg.toolCalls().isEmpty()) {
                ArrayNode tcArr = item.putArray("tool_calls");
                for (ToolCall tc : msg.toolCalls()) {
                    ObjectNode tcNode = tcArr.addObject();
                    tcNode.put("id", tc.id());
                    tcNode.put("type", "function");
                    ObjectNode fn = tcNode.putObject("function");
                    fn.put("name", tc.name());
                    fn.put("arguments", tc.argumentsJson() == null ? "{}" : tc.argumentsJson());
                }
            }
        }
        if (tools != null && !tools.isEmpty()) {
            ArrayNode toolArr = body.putArray("tools");
            for (ToolDefinition tool : tools) {
                ObjectNode tNode = toolArr.addObject();
                tNode.put("type", "function");
                ObjectNode fn = tNode.putObject("function");
                fn.put("name", tool.name());
                fn.put("description", tool.description() == null ? "" : tool.description());
                if (tool.parametersSchema() != null && !tool.parametersSchema().isNull()) {
                    fn.set("parameters", tool.parametersSchema());
                } else {
                    ObjectNode emptyParams = fn.putObject("parameters");
                    emptyParams.put("type", "object");
                    emptyParams.putObject("properties");
                }
            }
        }

        return body;
    }

    private CompletionResult send(RuntimeModelConfig model, boolean stream, AtomicBoolean cancelled,
            StreamListener listener, URI endpoint, ObjectNode body) throws Exception {
        HttpRequest request =
                HttpRequest.newBuilder(endpoint)
                        .timeout(model.requestTimeout())
                        .header("Authorization", "Bearer " + model.apiKey())
                        .header("Content-Type", "application/json")
                        .header("Accept", stream ? "text/event-stream" : "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofByteArray(
                                        JSON.writeValueAsBytes(body)))
                        .build();

        if (!stream) {
            HttpResponse<byte[]> response =
                    http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Model HTTP error: " + response.statusCode());
            }
            return parseNonStreaming(checkEcho(JSON.readTree(response.body()), model.apiKey()), listener);
        }

        HttpResponse<java.io.InputStream> response =
                http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            try (var in = response.body()) {
                in.readNBytes(4096);
            }
            throw new IllegalStateException("Model HTTP error: " + response.statusCode());
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        if (contentType.contains("application/json")) {
            try (var in = response.body()) {
                return parseNonStreaming(checkEcho(JSON.readTree(in), model.apiKey()), listener);
            }
        }

        return parseStream(model, cancelled, listener, response.body());
    }

    public static CompletionResult parseStream(RuntimeModelConfig model, AtomicBoolean cancelled,
            StreamListener listener, java.io.InputStream source) throws Exception {
        return parseStream(model, cancelled, listener, source, reader -> {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("data:")) return line.substring(5).trim();
            }
            return null;
        });
    }

    @FunctionalInterface
    public interface StreamFrames {
        String next(BufferedReader source) throws java.io.IOException;
    }

    /** Normalize each provider event before applying the same credential and tool guards. */
    public static CompletionResult parseStream(RuntimeModelConfig model, AtomicBoolean cancelled,
            StreamListener listener, java.io.InputStream source, StreamFrames frames) throws Exception {
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        var textGuard = new EchoGuard(model.apiKey(), listener == null ? null : listener::onTextDelta);
        var reasoningGuard = new EchoGuard(model.apiKey(), listener == null ? null : listener::onReasoningDelta);
        Map<Integer, ToolCallAccumulator> accumulators = new LinkedHashMap<>();
        String finishReason = "stop";
        try (var reader =
                new BufferedReader(
                        new InputStreamReader(source, StandardCharsets.UTF_8))) {
            String data;
            while ((data = frames.next(reader)) != null) {
                if (cancelled != null && cancelled.get()) {
                    throw new InterruptedException("Run cancelled during model stream");
                }
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    break;
                }
                JsonNode chunk = JSON.readTree(data);
                JsonNode choices = chunk.path("choices");
                if (!choices.isArray() || choices.isEmpty()) {
                    continue;
                }
                JsonNode choice = choices.get(0);
                if (choice.hasNonNull("finish_reason")) {
                    finishReason = choice.path("finish_reason").asText(finishReason);
                }
                JsonNode delta = choice.path("delta");
                String reasoningDelta = delta.path("reasoning_content").asText("");
                if (reasoningDelta.isEmpty()) {
                    reasoningDelta = delta.path("reasoning").asText("");
                }
                if (!reasoningDelta.isEmpty()) {
                    reasoning.append(reasoningDelta);
                    reasoningGuard.accept(reasoningDelta);
                }
                String textDelta = delta.path("content").asText("");
                if (!textDelta.isEmpty()) {
                    text.append(textDelta);
                    textGuard.accept(textDelta);
                }
                JsonNode tcDeltas = delta.path("tool_calls");
                if (tcDeltas.isArray()) {
                    for (JsonNode tcDelta : tcDeltas) {
                        int idx = tcDelta.path("index").asInt(0);
                        ToolCallAccumulator acc =
                                accumulators.computeIfAbsent(idx, k -> new ToolCallAccumulator());
                        if (tcDelta.hasNonNull("id") && !tcDelta.path("id").asText().isBlank()) {
                            acc.id = tcDelta.path("id").asText();
                        }
                        JsonNode fn = tcDelta.path("function");
                        if (fn.hasNonNull("name") && !fn.path("name").asText().isBlank()) {
                            acc.name.append(fn.path("name").asText());
                        }
                        if (fn.hasNonNull("arguments")) {
                            acc.arguments.append(fn.path("arguments").asText(""));
                        }
                    }
                }
            }
        }
        List<ToolCall> calls = new ArrayList<>();
        for (ToolCallAccumulator acc : accumulators.values()) {
            String callId =
                    acc.id == null || acc.id.isBlank()
                            ? "call_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
                            : acc.id;
            calls.add(new ToolCall(callId, acc.name.toString(), acc.arguments.toString()));
        }
        checkEcho(JSON.valueToTree(calls), model.apiKey());
        checkEcho(JSON.valueToTree(finishReason), model.apiKey());
        textGuard.finish();
        reasoningGuard.finish();
        return new CompletionResult(text.toString(), reasoning.toString(), calls, finishReason);
    }

    private static JsonNode checkEcho(JsonNode node, String key) {
        if (node == null || node.isTextual() && node.textValue().contains(key))
            throw new IllegalStateException("MODEL_RESPONSE_UNAVAILABLE");
        if (node.isContainerNode()) node.forEach(child -> checkEcho(child, key));
        return node;
    }

    /** Retain only the suffix that might start an echoed credential in the next chunk. */
    static final class EchoGuard {
        private final String key;
        private final Consumer<String> listener;
        private String pending = "";

        EchoGuard(String key, Consumer<String> listener) {
            this.key = key;
            this.listener = listener;
        }

        void accept(String delta) {
            String value = pending + delta;
            if (value.contains(key)) throw new IllegalStateException("MODEL_RESPONSE_UNAVAILABLE");
            int retained = Math.min(value.length(), key.length() - 1);
            while (retained > 0 && !value.regionMatches(value.length() - retained, key, 0, retained)) retained--;
            int end = value.length() - retained;
            pending = value.substring(end);
            if (listener != null && end > 0) listener.accept(value.substring(0, end));
        }

        void finish() {
            if (listener != null && !pending.isEmpty()) listener.accept(pending);
            pending = "";
        }
    }

    public static CompletionResult parseChecked(JsonNode root, String key, StreamListener listener) {
        return parseNonStreaming(checkEcho(root, key), listener);
    }

    private static CompletionResult parseNonStreaming(JsonNode root, StreamListener listener) {
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return new CompletionResult("", "", List.of(), "stop");
        }
        JsonNode choice = choices.get(0);
        JsonNode message = choice.path("message");
        String text = message.path("content").asText("");
        String reasoning = message.path("reasoning_content").asText("");
        if (!reasoning.isEmpty() && listener != null) {
            listener.onReasoningDelta(reasoning);
        }
        if (!text.isEmpty() && listener != null) {
            listener.onTextDelta(text);
        }
        List<ToolCall> calls = new ArrayList<>();
        JsonNode toolCalls = message.path("tool_calls");
        if (toolCalls.isArray()) {
            for (JsonNode tc : toolCalls) {
                String id = tc.path("id").asText("call_" + UUID.randomUUID());
                String name = tc.path("function").path("name").asText("");
                String args = tc.path("function").path("arguments").asText("{}");
                calls.add(new ToolCall(id, name, args));
            }
        }
        return new CompletionResult(
                text, reasoning, calls, choice.path("finish_reason").asText("stop"));
    }

    public static URI chatCompletionsUri(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (trimmed.endsWith("/chat/completions")) {
            return URI.create(trimmed);
        }
        return URI.create(trimmed + "/chat/completions");
    }

    private static final class ToolCallAccumulator {
        String id;
        final StringBuilder name = new StringBuilder();
        final StringBuilder arguments = new StringBuilder();
    }
}
