package io.agentstudio.agent.model;

import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import java.util.List;
import reactor.core.publisher.Flux;

/** ReAct's per-call retry count overrides model defaults, even after an ambiguous upstream failure. */
final class SingleAttemptModel implements Model {
    private static final GenerateOptions SINGLE_ATTEMPT = GenerateOptions.builder()
            .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
            .build();
    private final Model delegate;

    SingleAttemptModel(Model delegate) {
        this.delegate = delegate;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        return delegate.stream(messages, tools, GenerateOptions.mergeOptions(SINGLE_ATTEMPT, options));
    }

    @Override public String getModelName() { return delegate.getModelName(); }
    @Override public int getContextWindowSize() { return delegate.getContextWindowSize(); }
    @Override public boolean supportsNativeStructuredOutput() { return delegate.supportsNativeStructuredOutput(); }
    @Override public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }
    @Override public boolean supportsToolChoiceSpecific() { return delegate.supportsToolChoiceSpecific(); }
}
