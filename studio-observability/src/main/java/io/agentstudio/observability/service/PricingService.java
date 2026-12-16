package io.agentstudio.observability.service;

import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Estimates LLM API cost (USD) per 1M tokens across major model families.
 */
@Service
public class PricingService {
    private record ModelRate(double inputPer1M, double outputPer1M, double cacheReadPer1M) {}

    private static final Map<String, ModelRate> RATES = Map.ofEntries(
            Map.entry("gemini-2.5-pro", new ModelRate(1.25, 10.0, 0.3125)),
            Map.entry("gemini-2.5-flash", new ModelRate(0.15, 0.60, 0.0375)),
            Map.entry("gemini-2.0-flash", new ModelRate(0.10, 0.40, 0.025)),
            Map.entry("claude-sonnet-4", new ModelRate(3.0, 15.0, 0.30)),
            Map.entry("claude-3-7-sonnet", new ModelRate(3.0, 15.0, 0.30)),
            Map.entry("claude-3-5-sonnet", new ModelRate(3.0, 15.0, 0.30)),
            Map.entry("claude-3-5-haiku", new ModelRate(0.80, 4.0, 0.08)),
            Map.entry("gpt-4.1", new ModelRate(2.0, 8.0, 0.50)),
            Map.entry("gpt-4.1-mini", new ModelRate(0.40, 1.60, 0.10)),
            Map.entry("gpt-4o", new ModelRate(2.50, 10.0, 1.25)),
            Map.entry("gpt-4o-mini", new ModelRate(0.15, 0.60, 0.075)),
            Map.entry("o3-mini", new ModelRate(1.10, 4.40, 0.55)),
            Map.entry("deepseek-chat", new ModelRate(0.27, 1.10, 0.07)),
            Map.entry("deepseek-reasoner", new ModelRate(0.55, 2.19, 0.14)),
            Map.entry("qwen-max", new ModelRate(1.60, 6.40, 0.40)),
            Map.entry("qwen-plus", new ModelRate(0.40, 1.20, 0.10)),
            Map.entry("qwen-turbo", new ModelRate(0.08, 0.24, 0.02)),
            Map.entry("glm-4", new ModelRate(0.70, 0.70, 0.15)));

    private static final ModelRate DEFAULT_RATE = new ModelRate(0.50, 1.50, 0.125);

    public double estimateCostUsd(
            String model,
            long inputTokens,
            long outputTokens,
            long cacheReadTokens,
            long reasoningTokens) {
        if (inputTokens <= 0 && outputTokens <= 0 && cacheReadTokens <= 0 && reasoningTokens <= 0) {
            return 0.0;
        }
        ModelRate rate = resolveRate(model);
        long nonCachedInput = Math.max(0L, inputTokens - cacheReadTokens);
        double usd = (nonCachedInput * rate.inputPer1M
                + cacheReadTokens * rate.cacheReadPer1M
                + (outputTokens + reasoningTokens) * rate.outputPer1M) / 1_000_000.0;
        return Math.round(usd * 1_000_000.0) / 1_000_000.0;
    }

    private static ModelRate resolveRate(String model) {
        if (model == null || model.isBlank()) {
            return DEFAULT_RATE;
        }
        String lower = model.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, ModelRate> entry : RATES.entrySet()) {
            if (lower.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return DEFAULT_RATE;
    }
}
