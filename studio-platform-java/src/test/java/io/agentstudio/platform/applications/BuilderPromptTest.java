package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.persistence.DefinitionPolicy;

import org.junit.jupiter.api.Test;

import java.util.List;

class BuilderPromptTest {
    @Test
    void inlineTeamExampleCanBeAppliedWithEveryNativeRuntime() {
        var examples = BuilderProposal.systemPrompt().lines().map(String::strip)
                .filter(line -> line.startsWith("{") && line.contains("\"members\"")).toList();
        assertFalse(examples.isEmpty(), "Provide a complete, executable team proposal");
        for (var example : examples) {
            var session = AgentBuilderApi.start("session", JSON.createObjectNode().put("mode", "auto"));
            BuilderProposal.propose(session, "创建团队", new BuilderRuntime.Result(example, "session", "run"));
            var draft = session.path("draft");
            assertFalse(draft.path("name").asText().isBlank());
            assertFalse(draft.path("systemPrompt").asText().isBlank());
            var execution = CreationExecution.complete(draft.path("execution"));
            CreationExecution.validateTeam(execution);
            assertFalse(execution.path("members").isEmpty());
            for (var member : execution.path("members")) {
                assertEquals("", member.required("deploymentId").textValue());
                assertFalse(member.path("role").asText().isBlank());
            }
            for (String runtime : List.of("agentscope", "pi", "google-adk")) {
                var definition = JSON.createObjectNode().put("runtime", runtime);
                definition.set("execution", execution.deepCopy().put("nativeExecution", true));
                DefinitionPolicy.validate(definition);
            }
        }
    }

    @Test
    void compiledInstructionsDoNotOfferRetiredOrConflictingTeamSettings() {
        String prompt = BuilderProposal.systemPrompt();
        for (String stale : List.of("modelRoles", "编排模型", "决策模型", "或指定成员 id",
                "指定团队负责人时采用", "Teams 会在委派前暂停", "maxTokens 为非负整数",
                "否则省略 `deploymentId`", "支持完整能力（单智能体"))
            assertFalse(prompt.contains(stale), stale);
        assertTrue(prompt.contains("AgentScope、Pi 和 Google ADK 都支持计划和多成员协作"));
        assertTrue(prompt.contains("不设置全局 Token 上限"));
        assertTrue(prompt.contains("AI Teams 不能与委派前确认同时启用"));
    }
}
