# 团队会话续聊、结构化状态和成员消息

> 成员压缩、模型窗口及循环恢复的后续实现见[执行可靠性](2026-12-27-harness-reliability.md)。

## 适用范围

默认 `execution` 链路继续使用首页和操场已有的协作模式，无需增加开关或调整发布请求。本文更新[原生协作](2026-12-26-native-teams.md)中关于成员状态和互通的约定。用户入口、对外回复和完成条件仍由主智能体持有。

| 已有模式 | 主智能体和成员 | 成员间通信 |
| --- | --- | --- |
| 单智能体 | 原有会话与压缩策略 | 无团队工具 |
| 主从协作 | 同一成员续聊、共享任务记录 | 主智能体分派并汇总 |
| AI Teams | 同上 | 获得入口授权的成员可直接询问同队其他成员并取得答复 |

三个底座都使用当前注册版本的入口 `allowTargets` 限定可用名单。成员通过各自的模型、Skill 和 MCP 执行。成员只能看到自己的历史、显式任务、公开职责和主动读取的共享记录，不会继承父会话原文、附件权限、脚本授权或文件工作区。没有开放后台任务、动态组队、跨会话长期记忆或用户对话接管。

## 成员如何续聊

- AgentScope Java 2.0.5 使用 Studio 补丁提供的固定成员登记和原生 `SubagentDeclaration.persistSession(true)`。同一父会话反复 `agent_spawn` 使用稳定的句柄。也可用返回的 `agent_key` 调用原生 `agent_send`。恢复点只保留经核对的成员句柄，不保留工具授权。成员收到调用时才消费本轮的一次性授权。
- Google ADK Java 1.16.0 由原生 `AgentTool` 进行委派，网关为成员单独恢复原生 Runner 会话。工具调用使用临时会话，成员历史保存在当前聊天的恢复点里。
- Pi 1.10.0 由 SDK 的 `subagent` 扩展发起回调。网关为每次成员调用分配受限 worker，通过成员自己的 JSONL、会话标识和分支叶节点恢复 AgentSession。没有使用外部 CLI。每次启动 worker 有额外开销。
- 模型用 `team_state_put(key, value)` 写入任务对象，用 `team_state_get(key)` 读取最后写入的值和实际作者。读取 `*` 列出已有键。键最长 64 个字符，单个对象上限 8 KiB，最多 64 个键，总量 32 KiB。写入采用同键覆盖，数据不参与身份、权限或完成判定。
- 只有 AI Teams 的成员收到 `sendMessage(to_member, content)`。收件人由工具名单和网关同时检查。AgentScope 使用原生 LocalTeamClient 投递消息，网关驱动收件人的 SDK 同步执行并返回结果。ADK 和 Pi 通过各自的工具回调调用同样的收件人会话。禁止向自己、调用链中正在等待的成员、未授权成员发信。主委派和成员消息共同消耗本轮成员调用次数，最多 16 次，共用本轮截止时间。允许的消息长度为 8192 字符。

## 提交、兼容和回退

网关使用现有 `runtime_checkpoint`。一次成功提交包含主会话、按成员标识隔离的原生会话、显式共享状态，合计仍受 4 MiB 上限约束。成员不单独提交运行终态。主智能体失败、取消或达到上限时保留上次成功的恢复点。外部工具已产生的副作用不能通过检查点回滚。普通会话记录只展示主回复，授权调试可查看成员调用。

原有单会话检查点可继续读取。切换团队注册版本时只迁移已成功提交的公开消息，不带入旧成员上下文或任务记录。网关与 Pi worker 须配套升级，使用同一存储的节点需先停止旧版本派发、排空在途调用。旧版不认识新团队检查点，回退时须保留能读取新格式的版本继续服务已有会话，或从公开历史建立独立会话，不能把新检查点交给旧进程。

## Hooks 和循环边界

本轮未修改压缩阈值。工作空间的 Hooks 在主会话每轮准入时读取开关并记录原生压缩请求。设定中的最近 50 条为记录数。AgentScope 默认按 50 条 SDK 消息或估算达到 160000 Token 触发，ADK 默认间隔 8 轮，Pi 当前默认窗口 65536、预留 16384。AgentScope 和 Pi 尚未收到真实模型上下文容量。独立成员延续原有关闭压缩的策略，持续对话可能先触及模型或传输上限。详见[压缩钩子](2026-12-22-context-compaction-hook.md)。

外层网关限制每会话在途轮次、准入身份、时间、成员调用和模型预算，验证工具回执、最终输出和成功提交。内层由 Harness、Runner 或 AgentSession 在每次模型输出后继续选择工具或结束。不同调用编号的同一操作仍可能执行多次，达到硬上限时本轮失败。业务侧需对写操作落实幂等并以实际结果验收。

## 注册及调用边界

1. 平台经 [AgentApplicationsApi](../../studio-platform-java/src/main/java/io/agentstudio/platform/applications/AgentApplicationsApi.java) 创建和编辑应用。[DefinitionCompiler](../../studio-platform-java/src/main/java/io/agentstudio/platform/compilation/DefinitionCompiler.java) 将底座、模型引用、成员和授权编译成固定定义。团队 MCP 工具不得与内部协作工具重名。
2. [RuntimeRegistrar](../../studio-platform-java/src/main/java/io/agentstudio/platform/execution/RuntimeRegistrar.java) 依据空间、所有者和版本查询或注册定义。[RuntimeRegistry](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/RuntimeRegistry.java) 拒绝同标识变更冻结的定义、身份和底座。发布前 [AgentPublications](../../studio-platform-java/src/main/java/io/agentstudio/platform/applications/AgentPublications.java) 核验注册回执。
3. 内部集成按[执行网关合同](../../studio-contracts/docs/isolated-gateway-v1.md)先注册、再建聊天、提交输入。外部调用方通过[应用开放接口](../../studio-contracts/docs/external-agent-v1.md)访问已发布版本。对外 API Key 不具备内部注册权限。
4. [IsolatedRuntimeEngine](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/IsolatedRuntimeEngine.java) 按会话串行准入，通过 [RuntimeJournal](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/storage/RuntimeJournal.java) 记录在途运行，再进入 SDK 的推理与工具循环。无待执行的工具、授权已消费、最终输出相符且未取消时才能提交成功。超时、取消、失败均有独立处理。若进程在准入后退出，或终态写入结果无法确认，仍需核实在途标识的回收路径，不能自动重发操作。

## 本地验证

使用 JDK 21 编译，Node 24.18，独立构建目录 `output/verify-team-context`、`output/verify-team-platform`。网关使用真实三套 SDK、隔离 H2 和本机回环合成模型响应。没有调用真实厂商、远端数据库或部署共享服务。

- 底座运行 `./mvnw -pl studio-agent-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=TeamConversationTest,TeamBoundaryTest,NativeTeamTest,GatewayResumeTest,RuntimeJournalTest,SessionConversationCheckpointTest test`，设置测试用 Pi Node 路径及 SDK 目录。最终 91 项全部通过，未跳过。前两次回归中 Pi 预览均未在 4 秒内收到首段，单独运行底座回归时通过，未修改超时断言。仍需关注首次响应长尾。
- [团队会话测试](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/TeamConversationTest.java) 验证重新创建网关后的续聊、共享状态、成员互通、不同会话隔离、主失败回滚、重复调用和模型阻塞。[边界测试](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/TeamBoundaryTest.java) 覆盖越权、循环询问、超限和损坏检查点。
- 同一工具与参数每次使用不同调用 ID，在 4 次模型预算下，三个底座均实际执行 3 次工具，第 4 次模型仍要求调用工具时失败。模拟模型不返回并设置 8 秒超时，三套用例耗时分别约 8.10、8.16、8.13 秒，均只请求一次并收到超时失败终态。AgentScope 取消时 Reactor 另记录了 `onErrorDropped`，未影响本轮终态。上述结果不代表下游工具收到取消后一定能终止。
- 平台运行 `AgentModelRolesTest,ExecutionRoutingTest,AgentCreationFlowTest,CreationExecutionTest`，33 项通过，未跳过。JDK 23 的 jdeps 通过两个模块包依赖检查。
- 在 `studio-agent-java/pi-native` 运行 `npm test`，9 项通过，未跳过，覆盖原生会话恢复、压缩、工具授权和异常返回。
