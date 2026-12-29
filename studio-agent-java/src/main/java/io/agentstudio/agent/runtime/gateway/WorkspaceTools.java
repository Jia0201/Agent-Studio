package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.SessionCall;

import java.util.List;
import java.util.Map;

/** Optional read-only tools for server-defined assistants. No workspace identifiers come from the model. */
final class WorkspaceTools {
    static final String FILE = ".studio-workspace-tools-v1";
    private static final Map<String, String> LABELS = Map.of(
            "skills", "Skills 和已发布版本",
            "mcp", "MCP 配置和已发布连接",
            "models", "可配置的对话模型和兼容底座",
            "prompts", "提示词模板",
            "cards", "已发布 A2UI 卡片，返回名称、类别和可挂载的 cardId",
            "knowledge", "当前可挂载的知识库，返回名称、id 和 revision，不检索文档内容");

    private WorkspaceTools() {}

    static void register(RuntimeAgentSpec spec, List<ToolDefinition> tools) {
        String manifest = spec.definitionFiles().get(FILE);
        if (manifest == null) return;
        if (spec.agentKey() == null || !spec.agentKey().matches("studio-builder-[a-f0-9]{64}"))
            throw new SecurityException();
        for (String category : manifest.split(",", -1)) {
            String label = LABELS.get(category);
            if (label == null) throw new SecurityException();
            var schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
            var fields = schema.putObject("properties");
            fields.putObject("query").put("type", "string").put("maxLength", 100).put("description", "可选名称关键词");
            fields.putObject("page").put("type", "integer").put("minimum", 1).put("maximum", 10000);
            tools.add(new ToolDefinition("studio_list_" + category,
                    "按需查询当前工作空间可见的" + label + "。返回匹配总数和当前页，查总数时请省略关键词。", schema));
        }
    }

    static boolean mounted(RuntimeAgentSpec spec, String name) {
        if (!name.startsWith("studio_list_") || !spec.definitionFiles().containsKey(FILE)) return false;
        String category = name.substring("studio_list_".length());
        return LABELS.containsKey(category)
                && List.of(spec.definitionFiles().get(FILE).split(",")).contains(category)
                && spec.agentKey() != null && spec.agentKey().matches("studio-builder-[a-f0-9]{64}");
    }

    static String read(PinnedModelResolver resolver, RuntimeAgentSpec spec, String owner,
            String name, JsonNode arguments, SessionCall transport, long deadline) throws Exception {
        String[] scope = owner.split("/", -1);
        if (scope.length != 3 || !mounted(spec, name)) throw new SecurityException();
        var body = JSON.createObjectNode().put("tenantId", scope[0]).put("workspaceId", scope[1])
                .put("userId", scope[2]).put("tool", name);
        body.set("arguments", arguments);
        return resolver.workspaceTools(spec.modelId(), body, transport, deadline);
    }
}
