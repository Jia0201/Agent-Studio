# 0004 面向多用户对话的长期记忆与主子智能体交接

2026-12-26 · 讨论中，尚未选定实现方案。核对基线为 `studio-v2` 的 `df4fcef` 和当时工作区的默认 `execution` 路径。这份记录不改变运行行为。

## 要解决的问题

同一个已发布的智能体可以服务多个用户，既能对话，也能代表用户执行任务。用户 A 换个会话后，哪些偏好和任务进度应当延续？用户 B 使用同一应用时，如何保证读不到 A 的记录？主智能体再次委派同一个成员时，成员从哪里取得上次工作的依据？

项目已有方向是保留各底座的原生能力。需要复核统一网关中哪些逻辑负责身份、授权和审计，哪些逻辑替代了底座原生的任务委派、状态共享或子会话恢复。是否调整调度方式待讨论。

## 当前代码如何交接

1. 主会话从最近成功的[原生状态](../changes/2026-12-23-native-session-storage.md)恢复。底座按自己的规则压缩模型输入，用户仍能查看历史。当前[压缩开关](../changes/2026-12-22-context-compaction-hook.md)不管理跨会话个人记忆。
2. 在启用角色编排的团队或计划路径上，[编排模型](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/RoleModels.java)根据主会话当前可见的上下文拆分任务。多成员时，决策模型按步骤描述和候选成员选择执行者。
3. [调度器](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/TeamExecution.java)把当前步骤和本轮此前各步的返回文本交给选中的成员。该成员使用自己的指令和获准的工具，不自动取得主会话全文。前序结果目前按顺序整体传递，可能遗漏未写入任务的用户约束，也可能给后续成员带入无关信息。
4. [每个子任务](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/IsolatedRuntimeEngine.java)从空的子会话启动，结束后释放。非入口成员不继承本轮附件和个人 Python 授权。编排模型结合主会话输入与各步结果生成最终答复。下一轮即使再次选中同一成员，也不会恢复它上次独立推理时的会话。

## 哪些原生能力值得验证

| 底座 | 可复用的原生机制 | 接入时要验证的边界 |
|---|---|---|
| AgentScope Java 2.0.5 | [工作区记忆](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/zh/docs/harness/memory.md)可以提取、合并和召回长期事实。[子智能体](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/zh/docs/harness/subagent.md)可通过 `agent_send` 追问，或以 `persistSession(true)` 复用相同父会话、成员和标签对应的子会话。 | [当前 Harness](../../studio-agent-java/src/main/java/io/agentstudio/sandbox/worker/HarnessConversation.java)关闭了记忆工具、记忆钩子和原生子智能体，使用临时工作目录。需要核实持久工作区的用户归属、子会话恢复和工具重新授权。父会话内复用成员和跨父会话记住用户是两个需求。 |
| Google ADK Java 1.16.0 | 可用 [State](https://adk.dev/sessions/state/) 和 `outputKey` 交接结构化结果，用转交机制让成员继续对话，或用 [AgentTool](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/tools/AgentTool.java)处理子任务并返回结果。跨会话检索有独立的记忆服务接口。 | [当前会话服务](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/adk/JournalSessionService.java)只管理单个会话。需区分会话内共享字段、用户级状态和持久记忆，验证字段可见范围和写入策略。 |
| Pi Coding Agent 1.10.0 | 会话树支持分支恢复。官方提供[任务交接](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/examples/extensions/handoff.ts)和[子智能体](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/examples/extensions/subagent/README.md)扩展示例。 | [当前适配器](../../studio-agent-java/pi-native/session.mjs)关闭了外部扩展自动发现。需评估受控扩展能否在现有隔离条件下传递任务和结果。会话树本身不提供跨会话用户偏好提取。 |

## 用户身份和记忆归属

- 工作台已有[租户、空间、用户身份](../../studio-platform-java/src/main/java/io/agentstudio/platform/context/WorkspacePrincipal.java)。客户模式已有[服务端验票与外部用户映射](../../studio-platform-java/src/main/java/io/agentstudio/platform/channels/ExperienceConsumers.java)。现行映射与体验、集成标识相关，换渠道或更换集成后能否认作同一用户需要另定规则。
- [开放接口](../../studio-contracts/docs/external-agent-v1.md)按调用密钥限定会话访问，当前请求没有独立的终端用户身份字段。一个调用方服务多个客户时，不能按密钥、发布者、昵称或浏览器自报的用户编号合并个人记忆。
- 讨论方案是由前端完成登录或票据交换，后端校验最终用户。候选记忆范围为租户、空间、已验证的终端用户和稳定的应用标识。用户身份决定记忆归属，业务角色决定当前可访问的内容，智能体成员身份决定任务分工。三者需要分别确定。

## 下一次讨论

以用户 A 对客服说“以后按月汇总，只查询，别提交申请”为例，第二轮再说“让刚才的分析师继续”。用户 B 随后打开同一个应用。

1. 主智能体如何将“只查询”传给分析师并由服务端限制实际操作？分析师需要上次的独立子会话、订单引用，还是一份包含目标、约束、已核实事实和待办事项的任务说明？
2. A 新开会话时，是否只召回已确认的“按月汇总”偏好？任务进度是否要由用户选择后恢复？同一应用内不同成员可以读取哪些字段？B 必须始终与 A 隔离。
3. 谁可以提取、确认、更正或删除长期记忆？摘要合并后如何保留来源和有效期，避免已撤销的信息从旧摘要中重新出现？历史工具结果不能作为新一轮的执行授权。
4. 工作台、客户渠道、匿名访客和共享 API 调用分别如何识别用户？哪些入口可以复用现有登录，哪些需要调用方补充可信身份？确认这些边界后再决定存储结构、前后端接口和各底座接入顺序。

本次只核对源码与文档。未新增表或接口，未启用记忆、切换调度、运行测试或部署服务。
