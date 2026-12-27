package io.agentstudio.agent.model;

import io.agentstudio.agent.runtime.support.RuntimeDefaults;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.util.Map;

/** One gateway's bounded model-call policy. There is no process-wide mutable configuration. */
public record ModelRequestPolicy(long firstResponseMs, long idleMs, int maxAttempts,
        long initialBackoffMs, long jitterMs, long maxRetryAfterMs, long retryMarginMs) {
    public static ModelRequestPolicy from(Map<String, String> env) {
        return new ModelRequestPolicy(
                setting(env, "FIRST_RESPONSE_TIMEOUT_MS", 1, 600000),
                setting(env, "IDLE_TIMEOUT_MS", 1, 600000),
                setting(env, "MAX_ATTEMPTS", 1, 3),
                setting(env, "RETRY_INITIAL_MS", 1, 2000),
                setting(env, "RETRY_JITTER_MS", 0, 1000),
                setting(env, "RETRY_AFTER_MAX_MS", 0, 2000),
                setting(env, "RETRY_MARGIN_MS", 0, 2000));
    }

    private static int setting(Map<String, String> env, String suffix, int min, int max) {
        String key = "STUDIO_MODEL_" + suffix;
        String value = env.get(key);
        if (value == null) value = RuntimeDefaults.value(key, "");
        if (value.matches("[0-9]{1,6}")) {
            int number = Integer.parseInt(value);
            if (number >= min && number <= max) return number;
        }
        throw new IllegalArgumentException("Invalid " + key);
    }

    public void bind(SessionCall transport) {
        transport.attachment(ModelRequestPolicy.class, () -> this, ignored -> {});
    }

    static ModelRequestPolicy forCall(SessionCall transport) {
        return transport.attachment(ModelRequestPolicy.class, () -> from(Map.of()), ignored -> {});
    }
}
