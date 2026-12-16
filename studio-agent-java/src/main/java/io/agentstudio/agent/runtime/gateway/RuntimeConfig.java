package io.agentstudio.agent.runtime.gateway;

import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;

import java.net.URI;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Startup configuration for studio-agent-java's multi-runtime gateway. */
public record RuntimeConfig(
        String host,
        int port,
        RuntimeKind defaultRuntime,
        Set<RuntimeKind> enabledRuntimes,
        URI agentScopeGatewayUrl,
        URI agentScopeDataplaneUrl,
        String agentScopeGatewayToken,
        String agentScopeInternalToken,
        Set<String> allowedEndpoints,
        Path piSessionDirectory) {

    @Override
    public String toString() {
        return "RuntimeConfig[port=" + port + ", defaultRuntime=" + defaultRuntime + "]";
    }

    public static RuntimeConfig load(String[] args, Map<String, String> env) {
        String host = env.getOrDefault("STUDIO_AGENT_RUNTIME_HOST", "127.0.0.1");
        int port = parseInt(env.getOrDefault("STUDIO_AGENT_RUNTIME_PORT", "18108"), 18108);
        String defaultRaw = env.getOrDefault("STUDIO_AGENT_RUNTIME", "agentscope");
        String enabledRaw =
                env.getOrDefault("STUDIO_AGENT_ENABLED_RUNTIMES", "agentscope,pi,google-adk");
        String asGateway =
                env.getOrDefault("STUDIO_AGENT_AGENTSCOPE_GATEWAY_URL", "http://127.0.0.1:18104");
        String asDataplane =
                env.getOrDefault(
                        "STUDIO_AGENT_AGENTSCOPE_DATAPLANE_URL", "http://127.0.0.1:18102");
        String asGatewayToken = env.getOrDefault("STUDIO_AGENT_AGENTSCOPE_TOKEN", "");
        String asInternalToken = env.getOrDefault("BUILDER_INTERNAL_TOKEN", "");
        String allowed = env.getOrDefault("STUDIO_MODEL_ALLOWED_ENDPOINTS", "");
        String piDir = env.getOrDefault("STUDIO_AGENT_PI_SESSION_DIR", "");

        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                String value = null;
                if (arg.contains("=")) {
                    int idx = arg.indexOf('=');
                    value = arg.substring(idx + 1);
                    arg = arg.substring(0, idx);
                } else if (i + 1 < args.length) {
                    value = args[++i];
                }
                if (value == null) {
                    continue;
                }
                switch (arg) {
                    case "--host" -> host = value;
                    case "--port" -> port = parseInt(value, port);
                    case "--runtime" -> defaultRaw = value;
                    case "--enabled-runtimes" -> enabledRaw = value;
                    case "--agentscope-gateway-url" -> asGateway = value;
                    case "--agentscope-dataplane-url" -> asDataplane = value;
                    case "--allowed-endpoints" -> allowed = value;
                    case "--pi-session-dir" -> piDir = value;
                    default -> {
                        // Ignore unrecognized flags so wrapper scripts can evolve cleanly.
                    }
                }
            }
        }

        RuntimeKind defaultKind = RuntimeKind.parse(defaultRaw);
        Set<RuntimeKind> enabled = EnumSet.noneOf(RuntimeKind.class);
        for (String token : enabledRaw.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                enabled.add(RuntimeKind.parse(trimmed));
            }
        }
        enabled.add(defaultKind);

        return new RuntimeConfig(
                host,
                port,
                defaultKind,
                Set.copyOf(new LinkedHashSet<>(enabled)),
                asGateway.isBlank() ? null : URI.create(asGateway),
                asDataplane.isBlank() ? null : URI.create(asDataplane),
                asGatewayToken,
                asInternalToken,
                PinnedModelResolver.parseAllowedEndpoints(allowed),
                piDir.isBlank() ? null : Path.of(piDir));
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
