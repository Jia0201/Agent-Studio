package io.agentstudio.platform.config;

import java.util.function.Function;

/** Bound once at startup. No configuration reads during a turn or a reconnect. */
public record GatewaySocketSettings(int port, int pendingLimit, int pendingSeconds, int connectSeconds,
        int sendSeconds, int ackSeconds, int pingSeconds, int reconnects, int backoffMillis) {
    private static final String PREFIX = "STUDIO_AGENT_EVENT_WS_";

    public GatewaySocketSettings {
        range("PORT", port, 1, 65535);
        range("PENDING_LIMIT", pendingLimit, 1, 65535);
        range("PENDING_SECONDS", pendingSeconds, 1, 3600);
        range("CONNECT_SECONDS", connectSeconds, 1, 300);
        range("SEND_SECONDS", sendSeconds, 1, 300);
        range("ACK_SECONDS", ackSeconds, 1, 3600);
        range("PING_SECONDS", pingSeconds, 1, 300);
        range("RECONNECTS", reconnects, 0, 10);
        range("BACKOFF_MS", backoffMillis, 1, 10000);
    }

    public static GatewaySocketSettings from(PlatformConfiguration configuration) {
        return from(number(configuration::configured, "PORT"), configuration::configured);
    }

    public static GatewaySocketSettings forPort(int port) {
        return from(port, PackagedDefaults::value);
    }

    private static GatewaySocketSettings from(int port, Function<String, String> source) {
        return new GatewaySocketSettings(port, number(source, "PENDING_LIMIT"), number(source, "PENDING_SECONDS"),
                number(source, "CONNECT_SECONDS"), number(source, "SEND_SECONDS"), number(source, "ACK_SECONDS"),
                number(source, "PING_SECONDS"), number(source, "RECONNECTS"), number(source, "BACKOFF_MS"));
    }

    private static int number(Function<String, String> source, String name) {
        String value = source.apply(PREFIX + name);
        if (value == null || !value.matches("0|[1-9][0-9]{0,4}"))
            throw new IllegalArgumentException("Invalid " + PREFIX + name);
        return Integer.parseInt(value);
    }

    private static void range(String name, int value, int min, int max) {
        if (value < min || value > max) throw new IllegalArgumentException("Invalid " + PREFIX + name);
    }
}
