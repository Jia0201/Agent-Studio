package io.agentstudio.agent.runtime.spi;

import java.time.Duration;
import java.util.Map;

/** Resolved immutable model execution parameters loaded from Studio's pinned model store. */
public record RuntimeModelConfig(
        String modelId,
        String modelName,
        String baseUrl,
        String apiKey,
        String protocol,
        Duration requestTimeout,
        Double temperature,
        Double topP,
        Integer maxTokens,
        Map<String, Object> extraParameters) {

    public RuntimeModelConfig {
        extraParameters = extraParameters == null ? Map.of() : Map.copyOf(extraParameters);
    }

    @Override
    public String toString() {
        return "RuntimeModelConfig[modelId=" + modelId + "]";
    }
}
