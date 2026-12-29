package io.agentstudio.agent.runtime.gateway;

import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BuilderTurnContextTest {
    private static final String KEY = "studio-builder-" + "a".repeat(64);
    private RuntimeAgentSpec spec(String key, String skill) {
        return new RuntimeAgentSpec("agent", "tenant", "space", key, "Agent 创建助手", "pinned",
                "prompt", 1, null, List.of(), List.of(), Map.of(".studio-builder-no-memory-v1","1",
                        "skills/"+skill+"/SKILL.md","rules"), null);
    }

    @Test
    void theDraftIsNotAUserEventOrAWorkerMessage() {
        var original = List.of(ChatMessage.system("root"), ChatMessage.user("追加后缀"));
        var context = "{\"draft\":{\"name\":\"订单\"}}";
        var input = BuilderTurnContext.forModel(original, context);
        assertEquals(3, input.size());
        assertSame(original.get(0), input.get(0));
        assertEquals("user", input.get(1).role());
        assertTrue(input.get(1).content().contains("\"changes\":{}"));
        assertTrue(input.get(1).content().endsWith(context));
        assertSame(original.get(1), input.get(2));
        assertSame(original, BuilderTurnContext.forModel(original, null));
        assertFalse(original.toString().contains("订单"));
    }

    @Test
    void newDraftIsAttachedToCurrentTurnAfterRestoredMessages() {
        var previous = ChatMessage.user("第一轮");
        var current = ChatMessage.user("第二轮");
        var input = BuilderTurnContext.forModel(List.of(previous, current), "最新草稿");
        assertSame(previous, input.get(0));
        assertTrue(input.get(1).content().endsWith("最新草稿"));
        assertSame(current, input.get(2));
    }

    @Test
    void toolsRequireAnExplicitInternalManifestAndDoNotExposePrincipalArguments() {
        var tools = new java.util.ArrayList<io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolDefinition>();
        WorkspaceTools.register(spec(KEY, "skill-creator"), tools);
        WorkspaceTools.register(spec("studio-app", "agent-builder-workflow"), tools);
        assertTrue(tools.isEmpty());
        var selected = new RuntimeAgentSpec("agent", "tenant", "space", KEY, "assistant", "pinned",
                "prompt", 32, null, List.of(), List.of(), Map.of(WorkspaceTools.FILE, "skills,mcp,prompts,models,cards,knowledge"), null);
        WorkspaceTools.register(selected, tools);
        assertEquals(List.of("studio_list_skills", "studio_list_mcp", "studio_list_prompts", "studio_list_models",
                        "studio_list_cards", "studio_list_knowledge"),
                tools.stream().map(tool -> tool.name()).toList());
        for (var tool : tools) {
            assertTrue(WorkspaceTools.mounted(selected, tool.name()));
            assertEquals(2, tool.parametersSchema().get("properties").size());
            assertFalse(tool.parametersSchema().get("additionalProperties").asBoolean());
        }
    }

    @Test
    void bindingMustBeTheHomeRegistrationAndCannotMixWithPrivilegedTurns() {
        var body = SessionNode.JSON.createObjectNode().put("expectedAgentId","agent");
        var context = body.putObject("builderContext");
        context.putArray("history");
        var draft = context.putObject("draft").put("name","订单").putNull("deploymentId").put("systemPrompt","");
        draft.putArray("mcpConnectionIds");
        draft.putArray("skillVersionIds");
        var home = spec(KEY, "agent-builder-workflow");
        assertEquals(context.toString(), BuilderTurnContext.read(body,home,RuntimeKind.AGENTSCOPE));
        for (var fake : List.of(spec(KEY, "skill-creator"), spec("studio-app","agent-builder-workflow")))
            assertThrows(GatewayTurn.Invalid.class, () -> BuilderTurnContext.read(body,fake,RuntimeKind.AGENTSCOPE));
        for (var key : List.of("scriptContext","debugCapture","applicationVersionId","expectedAgentId"))
            assertThrows(GatewayTurn.Invalid.class, () -> BuilderTurnContext.read(
                    body.deepCopy().put(key,"other"), home, RuntimeKind.AGENTSCOPE));
        assertThrows(GatewayTurn.Invalid.class, () -> BuilderTurnContext.read(body,home,RuntimeKind.PI));
    }
}
