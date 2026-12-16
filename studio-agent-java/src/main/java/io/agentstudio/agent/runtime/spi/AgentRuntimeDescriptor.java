package io.agentstudio.agent.runtime.spi;

import java.util.List;

/** Public metadata describing one coexisting agent runtime engine. */
public record AgentRuntimeDescriptor(
        String id,
        String engineId,
        String displayName,
        String version,
        boolean enabled,
        boolean available,
        boolean active,
        String status,
        String upstreamUrl,
        String license,
        List<String> capabilities,
        String detail) {

    public AgentRuntimeDescriptor {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }

    public static AgentRuntimeDescriptor of(
            RuntimeKind kind,
            boolean enabled,
            boolean available,
            boolean active,
            String status,
            String detail) {
        return new AgentRuntimeDescriptor(
                kind.id(),
                kind.engineId(),
                kind.displayName(),
                kind.version(),
                enabled,
                available,
                active,
                status,
                kind.upstreamUrl(),
                kind.license(),
                kind.capabilities(),
                detail);
    }
}
