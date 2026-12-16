package io.agentstudio.agent.runtime.adk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.adk.tools.BaseTool;
import com.google.adk.tools.ToolContext;
import com.google.genai.types.FunctionDeclaration;

import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import io.reactivex.rxjava3.core.Single;

import java.util.Map;
import java.util.Optional;

/** Exposes an approved Studio MCP tool as a native Google ADK BaseTool. */
public final class StudioAdkMcpTool extends BaseTool {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final StudioMcpToolClient mcpClient;
    private final StudioMcpToolClient.DiscoveredTool tool;
    private final FunctionDeclaration declaration;

    public StudioAdkMcpTool(
            StudioMcpToolClient mcpClient, StudioMcpToolClient.DiscoveredTool tool) {
        super(tool.name(), tool.description());
        this.mcpClient = mcpClient;
        this.tool = tool;
        Object schemaObj =
                tool.inputSchema() != null && !tool.inputSchema().isNull()
                        ? JSON.convertValue(tool.inputSchema(), Map.class)
                        : Map.of("type", "object", "properties", Map.of());
        this.declaration =
                FunctionDeclaration.builder()
                        .name(tool.name())
                        .description(tool.description() == null ? "" : tool.description())
                        .parametersJsonSchema(schemaObj)
                        .build();
    }

    @Override
    public Optional<FunctionDeclaration> declaration() {
        return Optional.of(declaration);
    }

    @Override
    public Single<Map<String, Object>> runAsync(Map<String, Object> args, ToolContext toolContext) {
        return Single.fromCallable(
                () -> {
                    String output =
                            mcpClient.callTool(tool.server(), tool.name(), JSON.valueToTree(args));
                    return Map.of("status", "ok", "output", output);
                });
    }
}
