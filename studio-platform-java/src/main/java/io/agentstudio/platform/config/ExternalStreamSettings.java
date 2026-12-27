package io.agentstudio.platform.config;

import java.util.function.Function;

/** Limits for the platform's public agent endpoint, resolved once at startup. */
public record ExternalStreamSettings(int timeoutMillis, int streams, int streamsPerKey,
        int activeKeys, int idleSeconds) {

    public ExternalStreamSettings {
        if (timeoutMillis < 1 || timeoutMillis > 3_600_000 || streams < 1 || streams > 65_535
                || streamsPerKey < 1 || streamsPerKey > streams || activeKeys < 1 || activeKeys > 1_000_000
                || idleSeconds < 2 || idleSeconds > 3600)
            throw new IllegalArgumentException("Invalid external agent stream settings");
    }

    public static ExternalStreamSettings from(PlatformConfiguration config) {
        return read(config::configured);
    }

    public static ExternalStreamSettings defaults() {
        return read(PackagedDefaults::value);
    }

    private static ExternalStreamSettings read(Function<String, String> source) {
        return new ExternalStreamSettings(
                Integer.parseInt(source.apply("STUDIO_AGENT_STREAM_TIMEOUT_MS")),
                Integer.parseInt(source.apply("STUDIO_AGENT_STREAM_CONCURRENCY")),
                Integer.parseInt(source.apply("STUDIO_AGENT_STREAM_PER_KEY")),
                Integer.parseInt(source.apply("STUDIO_AGENT_RATE_ACTIVE_KEYS")),
                Integer.parseInt(source.apply("STUDIO_AGENT_RATE_IDLE_SECONDS")));
    }
}
