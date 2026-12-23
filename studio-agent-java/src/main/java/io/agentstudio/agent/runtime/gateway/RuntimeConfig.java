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
        return from(args, GatewayConfiguration.load(env));
    }

    static RuntimeConfig from(String[] args, GatewayConfiguration settings) {
        Map<String, String> env = settings.environment;
        String host = env.get("STUDIO_AGENT_RUNTIME_HOST");
        String port = env.get("STUDIO_AGENT_RUNTIME_PORT");
        String defaultRaw = env.get("STUDIO_AGENT_RUNTIME");
        String enabledRaw = env.get("STUDIO_AGENT_ENABLED_RUNTIMES");
        String asGateway = env.get("STUDIO_AGENT_AGENTSCOPE_GATEWAY_URL");
        String asDataplane = env.get("STUDIO_AGENT_AGENTSCOPE_DATAPLANE_URL");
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
                    case "--port" -> port = value;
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

        if (host == null || host.isBlank()) throw new IllegalArgumentException("Invalid STUDIO_AGENT_RUNTIME_HOST");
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
                parsePort(port),
                defaultKind,
                Set.copyOf(new LinkedHashSet<>(enabled)),
                asGateway.isBlank() ? null : URI.create(asGateway),
                asDataplane.isBlank() ? null : URI.create(asDataplane),
                asGatewayToken,
                asInternalToken,
                PinnedModelResolver.parseAllowedEndpoints(allowed),
                piDir.isBlank() ? null : Path.of(piDir));
    }

    private static int parsePort(String raw) {
        if (raw != null && raw.trim().matches("[0-9]{1,5}")) {
            int port = Integer.parseInt(raw.trim());
            // A zero port explicitly requests an ephemeral listener.
            if (port <= 65535) return port;
        }
        throw new IllegalArgumentException("Invalid STUDIO_AGENT_RUNTIME_PORT");
    }
}
