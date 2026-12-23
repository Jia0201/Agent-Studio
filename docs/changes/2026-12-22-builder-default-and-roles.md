# 首页创建助手、主智能体描述和模型分工评估

## 本次改动

- 首页不再提供创建助手模型下拉框。创建新会话时使用会话索引返回的默认部署，优先采用当前空间的个人默认模型，沿用原有平台默认与唯一可用模型规则。加载或刷新期间阻止发送。没有合格默认值时保留输入，提示到「模型管理」设置并可刷新。
- 已创建的会话继续使用原来的助手模型。右侧配置的模型属于目标 Agent，可以单独调整。模型管理中的个人默认入口、Skill 创建页和其他提示词模板入口保留。
- 右侧「系统提示词」改为「主智能体描述」，移除该字段的模板选择。保留复制、字数、编辑和同步，预览、待确认内容及长度错误使用新名称。继续读写 `systemPrompt`，仍作为主智能体执行指令，不迁移历史数据。
- 收起主从协作和对话框底部的常驻提示。上下文压缩旁的问号按当前底座和参数显示[原生压缩规则](2026-12-22-context-compaction-hook.md)。保留参数错误和会阻止保存的原因。

以下为当时的评估。最新实现与适用范围见[三类模型和原生循环](2026-12-23-agent-model-roles.md)。

## 三类模型的可行性

以下是对当前代码和锁定版本的核对，三类模型尚未接入。当前[创建草稿](../../studio-contracts/schemas/agent-builder.v1.schema.json)存储主模型和成员配置。[编译器](../../studio-platform-java/src/main/java/io/agentstudio/platform/compilation/DefinitionCompiler.java)为每个成员固定一份模型配置，主成员另有执行策略。调试和发布仍受[底座校验](../../studio-platform-java/src/main/java/io/agentstudio/platform/validation/RuntimePolicy.java)及[隔离策略](../../studio-platform-java/src/main/java/io/agentstudio/platform/execution/ExecutionRouting.java)约束。

| 执行底座 | 框架能力 | 本项目现状 |
| --- | --- | --- |
| [AgentScope Java 2.0.5](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/en/docs/harness/subagent.md) | 子智能体可指定模型或继承主模型。 | 已可按成员选不同模型。计划和委派由主模型推进，[执行中间件](../../studio-agent-java/src/main/java/io/agentstudio/agent/strategy/ExecutionMiddleware.java)会校验策略模型。启用团队及策略需要对应开关，仅执行时隔离下需要托管服务。整会话隔离目前不支持这种团队和策略组合。 |
| [Google ADK Java 1.16.0](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/agents/LlmAgent.java) | 每个 LlmAgent 可设模型，可组装子智能体与[工作流](https://adk.dev/agents/workflow-agents/sequential-agents/)。 | 当前[适配器](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/adk/GoogleAdkRuntimeEngine.java)为业务会话构造单个 LlmAgent。平台拒绝多成员和计划模式。 |
| [Pi Coding Agent 1.10.0](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/docs/sdk.md) | 创建 SDK 会话时可为会话指定模型。 | [原生接入](../../studio-agent-java/pi-native/session.mjs)只注册一个固定模型，[网关](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/SessionPermissions.java)按会话绑定调用。平台同样拒绝多成员和计划模式。 |

### 多智能体接入差异

Google ADK Java 原生支持父子智能体。可以把成员映射到不同的 LlmAgent，通过 [SequentialAgent](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/agents/SequentialAgent.java) 串行传递任务，通过 [ParallelAgent](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/agents/ParallelAgent.java) 并行执行。接入时还需将每次调用关联到成员，按成员检查模型和工具权限，保存各成员的恢复状态。

Pi 的[官方子智能体示例](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/examples/extensions/subagent/README.md)通过扩展启动独立子进程，提供单次委派、并行与串行链。项目的 `session.mjs` 明确返回空扩展列表。建议由平台创建授权范围独立的子会话，关联父会话、任务与取消信号，再由编排层汇总结果。保留现有的扩展、文件和网络隔离。

现有 `FIXED_TEAM_REQUIRES_AGENTSCOPE` 代表平台适配范围。页面已明确提示当前接入限制，保存校验继续生效。

## 建议方案，待实施

由平台保存角色和模型部署的对应关系，统一校验、固定版本、记录调用，再由底座执行支持的任务。保留现有主模型作为普通任务和旧应用的执行模型。三种职责按任务需要触发，允许复用同一部署。

| 角色 | 职责 | 输入和结果 |
| --- | --- | --- |
| 路由 | 识别意图，在允许委派的成员中选择目标 | 仅提供可用成员和职责，校验返回的成员标识。单成员时可跳过。 |
| 决策 | 用大语言模型或 JEV 判断下一步 | 对同一业务问题定义允许的结果，例如继续、补充资料、转人工。两种适配器均校验返回值，不赋予工具授权。 |
| 编排 | 拆任务、调度成员、汇总结果 | 根据路由结果和决策约束制定计划，记录每步归属、预算与完成状态。简单问题直接由被选中的成员处理。 |

[JEV 决策服务](../../studio-platform-java/src/main/java/io/agentstudio/platform/models/DecisionService.java)接收 `state` 和 `questions` 并返回 `answers`。当前[创建模型目录](../../studio-platform-java/src/main/java/io/agentstudio/platform/applications/BuilderCatalog.java)按聊天能力筛选。应让决策角色同时列出两类能力，JEV 使用独立协议和固定授权，校验结果符合候选值。失败时保留明确错误，不静默改用其他模型。

上线前需覆盖草稿、对话修改、发布快照、续聊和调试事件。用三个不同部署验证每个阶段实际调用的模型，再验证切换为 JEV、单成员短路、未授权目标、非法决策结果和旧会话恢复。平台尚未实现的组合要在保存和执行前明确提示。

## 验证与回退

使用本机示例数据检查 1920×1080、1440×900 和 390×844 下的首页及编辑区，修改主智能体描述后从预览读回。截图保存在本机 `studio-web/output/home-default-1222/`。模型分工是源码评估，未向真实模型、JEV 或沙箱发请求。

回退时仅撤销本次创建助手和个人默认模型提示的前端修改及对应测试并重新构建。无需修改数据库、会话或模型连接。
