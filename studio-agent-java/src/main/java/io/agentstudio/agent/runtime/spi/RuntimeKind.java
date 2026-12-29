package io.agentstudio.agent.runtime.spi;

import java.util.List;
import java.util.Locale;

/** Coexisting agent runtime engines supported by studio-agent-java. */
public enum RuntimeKind {
    AGENTSCOPE(
            "agentscope",
            "agentscope-service-java-2.0.5",
            "AgentScope Java",
            "2.0.5",
            "https://github.com/agentscope-ai/agentscope-java",
            "Apache-2.0",
            List.of("react", "skills", "mcp", "fixed-team", "streaming", "cancel")),
    PI(
            "pi",
            "pi-agent-java-0.1.0",
            "Pi Agent Runtime",
            "0.1.0",
            "https://github.com/badlogic/pi-mono",
            "MIT",
            List.of("agent-loop", "session-tree", "jsonl", "tool-hooks", "skills", "mcp", "streaming", "cancel")),
    GOOGLE_ADK(
            "google-adk",
            "google-adk-java-1.16.0",
            "Google ADK Java",
            "1.16.0",
            "https://github.com/google/adk-java",
            "Apache-2.0",
            List.of("llm-agent", "runner", "base-llm", "skills", "mcp", "streaming", "cancel"));

    public static final String PI_SDK_VERSION = "1.12.0";
    // Persisted session and replay identifier. Compatible SDK updates do not change this key.
    public static final String NATIVE_PI = "pi-coding-agent-1.10.0";
    private final String id;
    private final String engineId;
    private final String displayName;
    private final String version;
    private final String upstreamUrl;
    private final String license;
    private final List<String> capabilities;

    RuntimeKind(
            String id,
            String engineId,
            String displayName,
            String version,
            String upstreamUrl,
            String license,
            List<String> capabilities) {
        this.id = id;
        this.engineId = engineId;
        this.displayName = displayName;
        this.version = version;
        this.upstreamUrl = upstreamUrl;
        this.license = license;
        this.capabilities = List.copyOf(capabilities);
    }

    public String id() {
        return id;
    }

    public String engineId() {
        return engineId;
    }

    public String displayName() {
        return displayName;
    }

    public String version() {
        return version;
    }

    public String upstreamUrl() {
        return upstreamUrl;
    }

    public String license() {
        return license;
    }

    public List<String> capabilities() {
        return capabilities;
    }

    public static RuntimeKind parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Runtime identifier is required");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "agentscope", "agent-scope",
                    "agentscope-service-java-2.0.5" -> AGENTSCOPE;
            case "pi", "pi-agent", "pi-mono", "pi-mono-java", "pi-agent-java-0.1.0" -> PI;
            case "google-adk", "adk", "adk-java", "google_adk", "google-adk-java-1.16.0" -> GOOGLE_ADK;
            default -> throw new IllegalArgumentException("Unsupported agent runtime: " + raw);
        };
    }
}
