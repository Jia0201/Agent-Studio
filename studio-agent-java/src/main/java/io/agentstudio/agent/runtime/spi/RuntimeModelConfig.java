package io.agentstudio.agent.runtime.spi;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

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

    /** Summaries share the member's model limits, never its retrieval or tool context. */
    public RuntimeModelConfig forSummary() {
        var retained = new HashMap<String, Object>();
        for (var key : Set.of("top_k", "studioMaxInputTokens")) {
            if (extraParameters.containsKey(key)) retained.put(key, extraParameters.get(key));
        }
        return new RuntimeModelConfig(modelId, modelName, baseUrl, apiKey, protocol,
                requestTimeout, temperature, topP, maxTokens, retained);
    }

    @Override
    public String toString() {
        return "RuntimeModelConfig[modelId=" + modelId + "]";
    }
}
