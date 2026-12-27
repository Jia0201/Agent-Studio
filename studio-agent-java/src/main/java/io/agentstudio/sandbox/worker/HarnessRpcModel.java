package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;

import com.fasterxml.jackson.core.type.TypeReference;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Bridge the native ReAct message blocks at the model boundary only. */
record HarnessRpcModel(SessionConversation rpc) implements Model {
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final String PROVIDER_ID = "studioProviderCallId";

    @Override public int getContextWindowSize() { return rpc.contextWindow(); }

    @Override
    public String getModelName() {
        return "isolated";
    }

    @Override
    public Flux<ChatResponse> stream(
            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        try {
            List<ChatMessage> chat = new ArrayList<>();
            // Harness looks for results by call ID across the whole history. Providers may
            // restart their counters on a new turn. Keep the wire ID on both sides of the
            // model boundary, but disambiguate that collision inside the native session.
            Map<String, String> wireIds = new HashMap<>();
            for (Msg msg : messages) {
                var results = msg.getContentBlocks(ToolResultBlock.class);
                if (!results.isEmpty()) {
                    for (var result : results) {
                        String text = result.getOutput().stream().map(TextBlock.class::cast)
                                .map(TextBlock::getText).collect(Collectors.joining("\n"));
                        chat.add(ChatMessage.tool(wireIds.getOrDefault(result.getId(), result.getId()),
                                result.getName(), text));
                    }
                    continue;
                }
                switch (msg.getRole()) {
                    case USER -> chat.add(ChatMessage.user(msg.getTextContent()));
                    case SYSTEM -> chat.add(ChatMessage.system(msg.getTextContent()));
                    case ASSISTANT -> {
                        var calls = new ArrayList<ToolCall>();
                        for (var use : msg.getContentBlocks(ToolUseBlock.class)) {
                            var wireId = (String) use.getMetadata().getOrDefault(PROVIDER_ID, use.getId());
                            wireIds.put(use.getId(), wireId);
                            calls.add(new ToolCall(wireId, use.getName(),
                                    JSON.writeValueAsString(use.getInput())));
                        }
                        chat.add(ChatMessage.assistant(msg.getTextContent(), calls));
                    }
                    default -> throw new IllegalArgumentException();
                }
            }
            var reply = rpc.model(chat);
            List<ContentBlock> content = new ArrayList<>();
            if (!reply.text().isEmpty()) content.add(TextBlock.builder().text(reply.text()).build());
            for (var call : reply.toolCalls()) {
                var args = JSON.readValue(call.argumentsJson(), MAP);
                content.add(wireIds.containsKey(call.id())
                        ? new ToolUseBlock(UUID.randomUUID().toString(), call.name(), args,
                                Map.of(PROVIDER_ID, call.id()))
                        : new ToolUseBlock(call.id(), call.name(), args));
            }
            return Flux.just(ChatResponse.builder().content(content).finishReason(reply.finishReason()).build());
        } catch (IOException malformed) {
            return Flux.error(new IllegalArgumentException());
        }
    }

    /** AgentScope's compactor sends one text-only prompt, independently of the agent loop. */
    record Summary(SessionConversation rpc) implements Model {
        // AgentScope's compaction middleware reads the summary model's window.
        @Override public int getContextWindowSize() { return rpc.contextWindow(); }
        @Override public String getModelName() { return "isolated-summary"; }

        @Override public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if ((tools != null && !tools.isEmpty()) || messages.size() != 1
                    || messages.get(0).getRole() != MsgRole.USER
                    || messages.get(0).getContent().size() != 1
                    || !(messages.get(0).getContent().get(0) instanceof TextBlock prompt)) {
                return Flux.error(new IllegalArgumentException("Invalid compaction request"));
            }
            var reply = rpc.summarize(List.of(ChatMessage.user(prompt.getText())));
            return Flux.just(ChatResponse.builder()
                    .content(List.of(TextBlock.builder().text(reply.text()).build()))
                    .finishReason(reply.finishReason()).build());
        }
    }

    record ProxyTool(ToolDefinition definition, SessionConversation rpc) implements AgentTool {
        @Override
        public String getName() { return definition.name(); }

        @Override
        public String getDescription() { return definition.description(); }

        @Override
        public Map<String, Object> getParameters() {
            return JSON.convertValue(definition.parametersSchema(), MAP);
        }

        @Override
        public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
            return Mono.fromCallable(() -> ToolResultBlock.text(
                    rpc.tool(getName(), JSON.valueToTree(param.getInput()))));
        }
    }
}
