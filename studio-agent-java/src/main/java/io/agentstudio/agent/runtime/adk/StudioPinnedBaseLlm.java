package io.agentstudio.agent.runtime.adk;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.models.BaseLlm;
import com.google.adk.models.BaseLlmConnection;
import com.google.adk.models.LlmRequest;
import com.google.adk.models.LlmResponse;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionDeclaration;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;

import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.reactivex.rxjava3.core.BackpressureStrategy;
import io.reactivex.rxjava3.core.Flowable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Google ADK {@link BaseLlm} bridge backed by Studio's pinned model configurations so ADK agents
 * work seamlessly with any OpenAI-compatible or Studio-managed model deployment.
 */
public final class StudioPinnedBaseLlm extends BaseLlm {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    @FunctionalInterface
    public interface ModelInvoker {
        OpenAiCompatibleClient.CompletionResult invoke(
                RuntimeModelConfig model,
                List<OpenAiCompatibleClient.ChatMessage> messages,
                List<OpenAiCompatibleClient.ToolDefinition> tools,
                boolean stream,
                AtomicBoolean cancelled,
                OpenAiCompatibleClient.StreamListener listener)
                throws Exception;
    }

    private final RuntimeModelConfig modelConfig;
    private final ModelInvoker invoker;
    private final AtomicBoolean cancelled;

    public StudioPinnedBaseLlm(
            RuntimeModelConfig modelConfig, ModelInvoker invoker, AtomicBoolean cancelled) {
        super(modelConfig.modelName());
        this.modelConfig = modelConfig;
        this.invoker = invoker;
        this.cancelled = cancelled;
    }

    @Override
    public Flowable<LlmResponse> generateContent(LlmRequest llmRequest, boolean stream) {
        return Flowable.create(
                emitter -> {
                    try {
                        List<OpenAiCompatibleClient.ChatMessage> messages = toMessages(llmRequest);
                        List<OpenAiCompatibleClient.ToolDefinition> tools = toTools(llmRequest);

                        OpenAiCompatibleClient.CompletionResult result =
                                invoker.invoke(
                                        modelConfig,
                                        messages,
                                        tools,
                                        stream,
                                        cancelled,
                                        new OpenAiCompatibleClient.StreamListener() {
                                            @Override
                                            public void onTextDelta(String delta) {
                                                if (!emitter.isCancelled()
                                                        && delta != null
                                                        && !delta.isEmpty()) {
                                                    Content chunk =
                                                            Content.builder()
                                                                    .role("model")
                                                                    .parts(
                                                                            List.of(
                                                                                    Part.fromText(
                                                                                            delta)))
                                                                    .build();
                                                    emitter.onNext(
                                                            LlmResponse.builder()
                                                                    .content(chunk)
                                                                    .partial(true)
                                                                    .turnComplete(false)
                                                                    .build());
                                                }
                                            }
                                        });

                        if (emitter.isCancelled()) {
                            return;
                        }

                        List<Part> finalParts = new ArrayList<>();
                        if (result.text() != null && !result.text().isEmpty()) {
                            finalParts.add(Part.fromText(result.text()));
                        }
                        for (OpenAiCompatibleClient.ToolCall tc : result.toolCalls()) {
                            Map<String, Object> args = parseArgs(tc.argumentsJson());
                            FunctionCall fc =
                                    FunctionCall.builder()
                                            .id(tc.id())
                                            .name(tc.name())
                                            .args(args)
                                            .build();
                            finalParts.add(Part.builder().functionCall(fc).build());
                        }
                        if (finalParts.isEmpty()) {
                            finalParts.add(Part.fromText(""));
                        }

                        Content finalContent =
                                Content.builder().role("model").parts(finalParts).build();
                        emitter.onNext(
                                LlmResponse.builder()
                                        .content(finalContent)
                                        .partial(false)
                                        .turnComplete(result.toolCalls().isEmpty())
                                        .build());
                        emitter.onComplete();
                    } catch (Throwable error) {
                        if (!emitter.isCancelled()) {
                            emitter.onError(error);
                        }
                    }
                },
                BackpressureStrategy.BUFFER);
    }

    @Override
    public BaseLlmConnection connect(LlmRequest llmRequest) {
        throw new UnsupportedOperationException(
                "Bidirectional live connections are not enabled for Studio pinned models");
    }

    private static List<OpenAiCompatibleClient.ChatMessage> toMessages(LlmRequest request) {
        List<OpenAiCompatibleClient.ChatMessage> messages = new ArrayList<>();
        List<String> sys = request.getSystemInstructions();
        if (sys != null && !sys.isEmpty()) {
            String joined = String.join("\n\n", sys);
            if (!joined.isBlank()) {
                messages.add(OpenAiCompatibleClient.ChatMessage.system(joined));
            }
        }
        if (request.contents() == null) {
            return messages;
        }
        for (Content content : request.contents()) {
            String adkRole = content.role().orElse("user");
            List<Part> parts = content.parts().orElse(List.of());
            StringBuilder text = new StringBuilder();
            List<OpenAiCompatibleClient.ToolCall> toolCalls = new ArrayList<>();
            List<FunctionResponse> toolResponses = new ArrayList<>();
            for (Part part : parts) {
                part.text().ifPresent(text::append);
                if (part.functionCall().isPresent()) {
                    FunctionCall fc = part.functionCall().get();
                    String id = fc.id().orElse("call_" + toolCalls.size());
                    String name = fc.name().orElse("");
                    String argsJson = encodeJson(fc.args().orElse(Map.of()));
                    toolCalls.add(new OpenAiCompatibleClient.ToolCall(id, name, argsJson));
                }
                if (part.functionResponse().isPresent()) {
                    toolResponses.add(part.functionResponse().get());
                }
            }
            if (!toolResponses.isEmpty()) {
                for (FunctionResponse fr : toolResponses) {
                    String callId = fr.id().orElse("call_0");
                    String name = fr.name().orElse("");
                    String body = encodeJson(fr.response().orElse(Map.of()));
                    messages.add(OpenAiCompatibleClient.ChatMessage.tool(callId, name, body));
                }
                continue;
            }
            if ("model".equals(adkRole) || "assistant".equals(adkRole)) {
                messages.add(
                        OpenAiCompatibleClient.ChatMessage.assistant(
                                text.toString(), toolCalls));
            } else {
                messages.add(OpenAiCompatibleClient.ChatMessage.user(text.toString()));
            }
        }
        return messages;
    }

    private static List<OpenAiCompatibleClient.ToolDefinition> toTools(LlmRequest request) {
        List<OpenAiCompatibleClient.ToolDefinition> tools = new ArrayList<>();
        if (request.tools() == null) {
            return tools;
        }
        for (BaseTool tool : request.tools().values()) {
            FunctionDeclaration decl = tool.declaration().orElse(null);
            String name = decl != null ? decl.name().orElse(tool.name()) : tool.name();
            String desc =
                    decl != null
                            ? decl.description().orElse(tool.description())
                            : tool.description();
            JsonNode schema = null;
            if (decl != null && decl.parametersJsonSchema().isPresent()) {
                schema = JSON.valueToTree(decl.parametersJsonSchema().get());
            }
            tools.add(new OpenAiCompatibleClient.ToolDefinition(name, desc, schema));
        }
        return tools;
    }

    private static Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, MAP_TYPE);
        } catch (Exception ignored) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("raw", json);
            return fallback;
        }
    }

    private static String encodeJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception ignored) {
            return "{}";
        }
    }
}
