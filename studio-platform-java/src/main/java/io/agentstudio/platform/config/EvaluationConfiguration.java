package io.agentstudio.platform.config;

import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Only non-secret settings are bound. The service token stays in PlatformConfiguration. */
public record EvaluationConfiguration(
        boolean proxyEnabled, int port, String url, int connectTimeoutMs, int proxyTimeoutMs,
        int maxRequestBytes, int maxResponseBytes, int modelTimeoutMs, int roleTimeoutMs,
        int targetTimeoutMs, int reportBatchSize, String seedPrompt, String judgePrompt) {
    private static final List<String> SETTINGS = List.of(
            "PROXY_ENABLED", "PORT", "URL", "CONNECT_TIMEOUT_MS", "PROXY_TIMEOUT_MS",
            "MAX_REQUEST_BYTES", "MAX_RESPONSE_BYTES", "MODEL_TIMEOUT_MS", "ROLE_TIMEOUT_MS",
            "TARGET_TIMEOUT_MS", "REPORT_BATCH_SIZE", "SEED_PROMPT", "JUDGE_PROMPT");

    public EvaluationConfiguration {
        range("PORT", port, 1, 65535);
        url = EvaluationOrigin.validate(url, port);
        range("CONNECT_TIMEOUT_MS", connectTimeoutMs, 1, 3_600_000);
        range("PROXY_TIMEOUT_MS", proxyTimeoutMs, 1, 3_600_000);
        // The shared request limit must also be accepted by the evaluation service's EvalSettings.
        range("MAX_REQUEST_BYTES", maxRequestBytes, 4096, 16 << 20);
        range("MAX_RESPONSE_BYTES", maxResponseBytes, 1, 32 << 20);
        range("REPORT_BATCH_SIZE", reportBatchSize, 1, 512);
        range("MODEL_TIMEOUT_MS", modelTimeoutMs, 1000, 300_000);
        range("ROLE_TIMEOUT_MS", roleTimeoutMs, modelTimeoutMs, 3_600_000);
        range("TARGET_TIMEOUT_MS", targetTimeoutMs, 1, 3_600_000);
        seedPrompt = prompt("SEED_PROMPT", seedPrompt);
        judgePrompt = prompt("JUDGE_PROMPT", judgePrompt);
    }

    /** Bind the platform's highest-priority raw values, never resolving placeholders in prompts. */
    public static EvaluationConfiguration from(Map<String, String> values) {
        var source = new MapConfigurationPropertySource();
        for (var suffix : SETTINGS) {
            String key = "STUDIO_EVAL_" + suffix;
            String value = values.get(key);
            if (value == null) value = PackagedDefaults.value(key);
            if (value.isBlank()) throw new IllegalArgumentException("Missing " + key);
            if (suffix.equals("PROXY_ENABLED") && !value.matches("(?i:true|false)"))
                throw new IllegalArgumentException("Invalid " + key);
            source.put("studio.eval." + suffix.toLowerCase(Locale.ROOT).replace('_', '-'), value);
        }
        try {
            return new Binder(source).bind("studio.eval", EvaluationConfiguration.class).get();
        } catch (BindException invalid) {
            // Binder conversion exceptions may include the rejected value. Only report the key.
            for (Throwable cause = invalid.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof IllegalArgumentException && cause.getMessage() != null
                        && cause.getMessage().matches("Invalid STUDIO_EVAL_[A-Z_]+"))
                    throw new IllegalArgumentException(cause.getMessage());
            }
            throw new IllegalArgumentException("Invalid " + invalid.getName().toString()
                    .toUpperCase(Locale.ROOT).replace('.', '_').replace('-', '_'));
        }
    }

    private static void range(String suffix, int value, int min, int max) {
        if (value < min || value > max) throw new IllegalArgumentException("Invalid STUDIO_EVAL_" + suffix);
    }

    private static String prompt(String suffix, String value) {
        if (value == null || value.isBlank() || value.length() > 32_000
                || value.indexOf(0) >= 0 || value.contains("${"))
            throw new IllegalArgumentException("Invalid STUDIO_EVAL_" + suffix);
        return value.strip();
    }

    @Override
    public String toString() {
        return "EvaluationConfiguration[proxyEnabled=" + proxyEnabled + "]";
    }
}
