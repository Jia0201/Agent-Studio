package io.agentstudio.platform.applications;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.node;

import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.execution.BuiltinAgent;

import java.util.List;
import java.util.function.Supplier;

/** Read-only projection for platform administrators. Never invokes a model. */
final class BuiltinAgentDirectory {
    private BuiltinAgentDirectory() {}

    static void addDefinitions(ObjectNode output, EvaluationConfiguration evaluation) {
        var home = builderDefinition(BuiltinAgent.AGENT, BuilderProposal::systemPrompt,
                "查询可用对话模型", "查询 Skills", "查询 MCP", "查询空间提示词模板",
                "查询已发布 A2UI 卡片", "查询知识库",
                "分析任务依赖并选择执行和协作方式", "评估 Skill、MCP 和知识库的挂载需求",
                "按内置 Skill 设计主智能体提示词和成员职责",
                "配置并挂载已发布 A2UI 动态交互卡片",
                "提出草稿修改", "撤销修改", "由用户确认保存 Agent");
        var skill = builderDefinition(BuiltinAgent.SKILL, SkillBuilderAgent::systemPrompt,
                "按需只读内置 Skill 文件", "通过对话澄清需求", "整理上传的物料",
                "生成 SKILL.md 和配套文件", "根据现有草稿提出优化和升级建议");
        var card = builderDefinition(BuiltinAgent.CARD, A2uiCardsApi::systemPrompt,
                "按需只读内置 Skill 示例", "根据参考图和功能需求生成 A2UI 卡片", "继续调整现有卡片");
        // Keep the original flat response for clients showing only the homepage assistant.
        output.setAll(home);
        output.remove("id");
        output.putArray("agents")
                .add(home)
                .add(skill)
                .add(card)
                .add(definition(BuiltinAgent.SEED, evaluation.seedPrompt()))
                .add(definition(BuiltinAgent.JUDGE, evaluation.judgePrompt()));
    }

    private static ObjectNode builderDefinition(BuiltinAgent agent, Supplier<String> prompt, String... tools) {
        var catalog = agent.catalog();
        if (!catalog.available()) return definition(agent, "").put("skillStatus", "unavailable");
        return definition(agent, prompt.get(), tools).set("skills", catalog.builtinSkillsMetadata());
    }

    private static ObjectNode definition(BuiltinAgent agent, String prompt, String... tools) {
        var item = JSON.createObjectNode().put("id", agent.id()).put("name", agent.displayName())
                .put("engine", "AgentScope").put("version", agent.version()).put("systemPrompt", prompt);
        item.set("tools", node(List.of(tools)));
        return item;
    }
}
