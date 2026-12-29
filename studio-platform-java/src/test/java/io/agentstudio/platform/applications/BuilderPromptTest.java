package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static org.junit.jupiter.api.Assertions.*;

import io.agentstudio.platform.execution.BuilderRuntime;
import io.agentstudio.platform.persistence.DefinitionPolicy;

import org.junit.jupiter.api.Test;

import java.util.List;

class BuilderPromptTest {
    @Test
    void mountedTeamExampleCanBeAppliedWithEveryNativeRuntime() {
        var files = io.agentstudio.platform.execution.BuiltinAgent.AGENT.catalog().definitionFiles();
        String prompt = BuilderProposal.systemPrompt();
        assertTrue(prompt.contains("load_skill_through_path"));
        assertTrue(prompt.contains("agent-prompt-design"));
        var skill = files.get("skills/agent-prompt-design/SKILL.md");
        assertNotNull(skill);
        assertFalse(prompt.contains("成员职责只写分工"));
        assertFalse(prompt.contains("优先精简回复与提示词"));
        for (var field : List.of("角色与目标", "职责与边界", "输入与追问", "执行流程", "工具与数据",
                "协作与交接", "输出格式", "异常处理")) assertTrue(skill.contains(field), field);
        var examples = files.get("skills/agent-prompt-design/references/examples.md").lines().map(String::strip)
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
                assertTrue(member.path("role").asText().length() <= 240);
                assertFalse(member.has("systemPrompt"));
                assertTrue(member.path("role").asText().contains("主智能体"));
            }
            for (var field : List.of("## 角色与目标", "## 职责与边界", "## 输入与追问", "## 执行流程",
                    "## 工具与数据", "## 协作与交接", "## 输出格式", "## 异常处理"))
                assertTrue(draft.path("systemPrompt").asText().contains(field), field);
            for (String runtime : List.of("agentscope", "pi", "google-adk")) {
                var definition = JSON.createObjectNode().put("runtime", runtime);
                definition.set("execution", execution.deepCopy().put("nativeExecution", true));
                DefinitionPolicy.validate(definition);
            }
        }
    }

    @Test
    void workflowUsesRealDirectoriesAndItsRoutingExamplesApplyToDrafts() {
        var home = io.agentstudio.platform.execution.BuiltinAgent.AGENT;
        var files = home.catalog().definitionFiles();
        var workflow = files.get("skills/agent-builder-workflow/SKILL.md");
        for (String directory : home.files().get(".studio-workspace-tools-v1").textValue().split(",")) {
            String tool = "studio_list_" + directory;
            assertTrue(workflow.contains(tool), tool);
            assertTrue(BuilderProposal.systemPrompt().contains(tool), tool);
        }
        var examples = files.get("skills/agent-builder-workflow/references/platform-capabilities.md");
        var selected = new java.util.HashSet<String>();
        for (String example : examples.lines().filter(line -> line.startsWith("{")).toList()) {
            var session = AgentBuilderApi.start("session", JSON.createObjectNode().put("mode", "auto"));
            BuilderProposal.propose(session, "调整协作方式", new BuilderRuntime.Result(example, "session", "run"));
            var execution = CreationExecution.complete(session.at("/draft/execution"));
            CreationExecution.validateTeam(execution);
            selected.add(execution.get("mode").textValue() + "/" + execution.get("collaboration").textValue());
        }
        assertEquals(java.util.Set.of("react/single", "react/supervisor", "plan/teams"), selected);
    }

    @Test
    void compiledInstructionsDoNotOfferRetiredOrConflictingTeamSettings() {
        String prompt = BuilderProposal.systemPrompt();
        String combined = prompt + "\n" + String.join("\n",
                io.agentstudio.platform.execution.BuiltinAgent.AGENT.catalog().definitionFiles().values());
        for (String stale : List.of("modelRoles", "编排模型", "决策模型", "或指定成员 id",
                "指定团队负责人时采用", "Teams 会在委派前暂停", "maxTokens 为非负整数",
                "否则省略 `deploymentId`", "支持完整能力（单智能体"))
            assertFalse(combined.contains(stale), stale);
        assertTrue(combined.contains("AgentScope、Pi 和 Google ADK 都支持计划和多成员协作"));
        assertTrue(prompt.contains("不设置全局 Token 上限"));
        assertTrue(combined.contains("AI Teams 不能与委派前确认同时启用"));
    }
}
