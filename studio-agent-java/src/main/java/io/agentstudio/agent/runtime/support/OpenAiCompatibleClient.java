package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
        /** Only normalized text, reasoning or tool fragments count as progress, never SSE pings. */
        default void onProgress() {}

        default void onTextDelta(String delta) {}

        default void onReasoningDelta(String delta) {}
    }

    private static final okhttp3.OkHttpClient HTTP = new okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY).followRedirects(false).retryOnConnectionFailure(false)
            .addInterceptor(io.agentstudio.contracts.model.GatewayInterceptor.SHARED).build();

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
        KnowledgeMessages.apply(body, model);

        return send(model, stream, cancelled, listener, endpoint, body);
    }

    /** Only compatible Chat and Messages endpoints can accept this optional sampling field. */
    public static int checkedTopK(String protocol, Object value) {
        if (!(value instanceof Integer k) || k < 0 || k > 1_000_000
                || !List.of("openai", "openai-chat", "openai-chat-full", "anthropic").contains(protocol)) {
            throw new IllegalArgumentException("Invalid or unsupported top_k");
        }
        return k;
    }

    public static ObjectNode requestBody(RuntimeModelConfig model, List<ChatMessage> messages,
            List<ToolDefinition> tools, boolean stream) {
        ObjectNode body = JSON.createObjectNode();
        body.put("model", model.modelName());
        body.put("stream", stream);
        if (stream && ("openai-chat".equals(model.protocol()) || "openai".equals(model.protocol())))
            body.putObject("stream_options").put("include_usage", true);
        if (model.temperature() != null) {
            body.put("temperature", model.temperature());
        }
        if (model.topP() != null) {
            body.put("top_p", model.topP());
        }
        if (model.extraParameters().containsKey("top_k")) {
            body.put("top_k", checkedTopK(model.protocol(), model.extraParameters().get("top_k")));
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
        var request = new okhttp3.Request.Builder().url(endpoint.toString())
                .header("Authorization", "Bearer " + model.apiKey())
                .header("Accept", stream ? "text/event-stream" : "application/json")
                .post(SessionCall.once(JSON.writeValueAsBytes(body))).build();
        var call = HTTP.newCall(request);
        call.timeout().timeout(model.requestTimeout().toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        try (var response = call.execute()) {
            if (!response.isSuccessful() || response.body() == null)
                throw new IllegalStateException("Model HTTP error: " + response.code());
            var input = response.body().byteStream();
            if (!stream || response.header("Content-Type", "").contains("application/json"))
                return parseNonStreaming(checkEcho(JSON.readTree(input), model.apiKey()), listener);
            return parseStream(model, cancelled, listener, input);
        }
    }

    public static CompletionResult parseStream(RuntimeModelConfig model, AtomicBoolean cancelled,
            StreamListener listener, java.io.InputStream source) throws Exception {
        return parseStream(model, cancelled, listener, source, false);
    }

    public static CompletionResult parseStream(RuntimeModelConfig model, AtomicBoolean cancelled,
            StreamListener listener, java.io.InputStream source, boolean requireCompleteChat) throws Exception {
        return parseStream(model, cancelled, listener, source, reader -> {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("event:") && "error".equals(line.substring(6).strip()))
                    throw new IOException("Model stream failed");
                if (line.startsWith("data:")) return line.substring(5).trim();
            }
            return null;
        }, requireCompleteChat, false);
    }

    @FunctionalInterface
    public interface StreamFrames {
        String next(BufferedReader source) throws java.io.IOException;
    }

    /** Normalize each provider event before applying the same credential and tool guards. */
    public static CompletionResult parseStream(RuntimeModelConfig model, AtomicBoolean cancelled,
            StreamListener listener, java.io.InputStream source, StreamFrames frames) throws Exception {
        // Responses and Anthropic validate their own native terminal events in the codec.
        return parseStream(model, cancelled, listener, source, frames, false, true);
    }

    private static CompletionResult parseStream(RuntimeModelConfig model, AtomicBoolean cancelled,
            StreamListener listener, java.io.InputStream source, StreamFrames frames,
            boolean requireCompleteChat, boolean nativeTerminal) throws Exception {
        StringBuilder text = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        var textGuard = new EchoGuard(model.apiKey(), listener == null ? null : listener::onTextDelta);
        var reasoningGuard = new EchoGuard(model.apiKey(), listener == null ? null : listener::onReasoningDelta);
        Map<Integer, ToolCallAccumulator> accumulators = new LinkedHashMap<>();
        String finishReason = null;
        boolean done = false;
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
                    done = true;
                    break;
                }
                JsonNode chunk = JSON.readTree(data);
                if (chunk.hasNonNull("error") || "error".equals(chunk.path("type").asText()))
                    throw new IOException("Model stream failed");
                JsonNode choices = chunk.path("choices");
                if (!choices.isArray() || choices.isEmpty()) {
                    continue;
                }
                // Usage-only chunks may follow the finish reason, additional choices may not.
                if (!nativeTerminal && finishReason != null)
                    throw new IOException("Unexpected model output after completion");
                JsonNode choice = choices.get(0);
                if (choice.hasNonNull("finish_reason")) {
                    String reason = choice.path("finish_reason").textValue();
                    if (reason != null && !reason.isBlank()) finishReason = reason;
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
                boolean progressed = !reasoningDelta.isEmpty() || !textDelta.isEmpty();
                if (tcDeltas.isArray()) {
                    for (JsonNode tcDelta : tcDeltas) {
                        String id = tcDelta.path("id").textValue();
                        String name = tcDelta.path("function").path("name").textValue();
                        String arguments = tcDelta.path("function").path("arguments").textValue();
                        // Index/type placeholders are not progress. Preserve whitespace inside split JSON.
                        boolean hasId = id != null && !id.isBlank();
                        boolean hasName = name != null && !name.isBlank();
                        boolean hasArguments = arguments != null && !arguments.isEmpty();
                        if (!hasId && !hasName && !hasArguments) continue;
                        int idx = tcDelta.path("index").asInt(0);
                        if (!hasId && !hasName && arguments.isBlank() && !accumulators.containsKey(idx)) continue;
                        var acc = accumulators.computeIfAbsent(idx, k -> new ToolCallAccumulator());
                        if (hasId) acc.id = id;
                        if (hasName) acc.name.append(name);
                        if (hasArguments) acc.arguments.append(arguments);
                        progressed |= hasId || hasName || hasArguments && !arguments.isBlank();
                    }
                }
                if (listener != null && progressed) listener.onProgress();
            }
        }
        // Ordinary Chat accepts either terminal marker. EOF alone may be a truncated tool call.
        if (!nativeTerminal && !done && (requireCompleteChat || finishReason == null || finishReason.isBlank()))
            throw new java.io.EOFException("Incomplete model stream");
        if (requireCompleteChat) requireChatFinish(finishReason, !accumulators.isEmpty());
        if (finishReason == null) finishReason = "stop";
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

    public static CompletionResult parseChecked(JsonNode root, String key, StreamListener listener,
            boolean requireCompleteChat) throws IOException {
        if (requireCompleteChat) {
            if (root.hasNonNull("error")) throw new IOException("Model response failed");
            var choice = root.at("/choices/0");
            requireChatFinish(choice.path("finish_reason").textValue(), !choice.at("/message/tool_calls").isEmpty());
        }
        return parseChecked(root, key, listener);
    }

    private static void requireChatFinish(String reason, boolean tools) throws IOException {
        if (!(tools ? "tool_calls" : "stop").equals(reason))
            throw new IOException("Incomplete model response");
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
