package io.agentstudio.agent.runtime.spi;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/** Immutable agent definition registered into a runtime engine. */
public record RuntimeAgentSpec(
        String id,
        String tenant,
        String namespace,
        String agentKey,
        String displayName,
        String modelId,
        String systemPrompt,
        int maxIters,
        String workspaceId,
        List<SkillSpec> skills,
        List<McpServerSpec> mcpServers,
        Map<String, String> definitionFiles,
        JsonNode rawDefinition) {

    public RuntimeAgentSpec {
        skills = skills == null ? List.of() : List.copyOf(skills);
        mcpServers = mcpServers == null ? List.of() : List.copyOf(mcpServers);
        definitionFiles = definitionFiles == null ? Map.of() : Map.copyOf(definitionFiles);
    }

    public record SkillSpec(String id, String name, String version) {}

    @Override
    public String toString() {
        return "RuntimeAgentSpec[id=" + id + "]";
    }

    public record McpServerSpec(
            String name,
            String url,
            List<String> enableTools,
            Map<String, String> headers,
            String timeout) {
        public McpServerSpec {
            enableTools = enableTools == null ? List.of() : List.copyOf(enableTools);
            headers = headers == null ? Map.of() : Map.copyOf(headers);
        }

        @Override
        public String toString() {
            return "McpServerSpec[name=" + name + "]";
        }
    }
}
