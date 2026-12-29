# 执行网关后的原生多智能体协作

> 2026-12-27 更新。成员历史、任务状态和 AI Teams 消息以[团队会话](2026-12-27-team-conversations.md)为准。

## 范围

工作台、首页创建的应用、操场、已发布渠道和评测沿用[统一执行入口](2026-12-26-gateway-turn-websocket.md)。一次用户输入只提交一个 Turn，继续由现有的 `followTurn` 在同一连接上消费事件。按已发布版本复用注册。子任务不重新注册应用、开平台会话或发第二次 Turn。

在 `execution` 模式，主智能体使用自己的执行模型规划、选择成员或工具、检查结果并作答。平台不再运行 `TeamExecution` 和 `RoleModels`。子智能体使用各自固定的执行模型。模型请求、后续工具回合和压缩都经 `SessionModelProxy`、`PinnedModelTransport` 和 `GatewayInterceptor.SHARED` 复用[模型网关连接](2026-12-26-model-gateway.md)。SDK 不持有厂商密钥。此变更不涉及长期记忆。

## 各底座如何交接任务

| 底座 | 计划执行 | 委派及返回 |
|---|---|---|
| AgentScope Java 2.0.5 | Harness 的任务清单与 `todo_write`。聊天中自动推进，未启用需要人工批准退出的只读 Plan Mode | `SubagentsMiddleware` 注册授权名单，`agent_spawn` 同步创建 ReActAgent。子智能体用自己的工具集执行任务，结果返回主智能体 |
| Google ADK | 主 LlmAgent 开启 `planning(true)` | 每个授权成员暴露一个工具，收到 request 时按授权组装 LlmAgent，由 ADK 的 `AgentTool` 运行和返回结果 |
| Pi SDK 1.10.0 | 通过 SDK 的 `customTools` 扩展实现 `update_plan`。任务清单和修订随当前会话分支的工具结果保存 | 同一受限进程内通过 `subagent` 扩展创建独立的内存 AgentSession。结果返回父会话，子会话退出后释放。没有加载外部扩展或另起 CLI |

- 入口按版本的 `allowTargets` 暴露成员名称、标识和简短公开职责。首页使用成员职责前 80 个字符作为短描述。完整系统提示词仅用于对应成员。跨团队同名不会共享模型、工具或上下文。
- 主智能体显式写出任务和必要上下文。子智能体不继承整段主对话、其他成员、附件、脚本授权和主智能体工具。成员按各自的 Skill 和 MCP 绑定运行。只有主会话提交恢复点，成员结果通过框架的工具响应进入主会话。
- `supervisor` 和 `teams` 都使用主智能体负责的授权名单，每个团队最多 16 人。成员不可继续委派。没有启用后台任务、跨会话消息、任意动态子智能体或自由相互转交。单轮委派和计划清单最多 16 项，同时受本轮超时和各成员模型调用上限约束。模型自行决定是否需要委派。
- Debug 继续记录模型请求、工具调用、成员开始和结束。成员实例由 `member_instance_id` 标识，`execution_request_id` 指向作出选择的模型请求。历史决策和编排事件保留，新运行不合成这些阶段。

## 配置和兼容

首页和操场仅选择执行模型。创建助手自身的模型保持独立。成员未选择模型时，统一执行模式在保存时按当前所有者的工作空间默认模型固定。缺少授权或依赖时明确拒绝。新修订内部标记 `execution.nativeExecution`，可编辑视图不返回该标记。历史草稿重存时剔除 `execution.modelRoles`。

`DefinitionCompiler` 只冻结主智能体及成员执行模型。沿用注册文件名 [studio/model-roles.json](../../studio-contracts/schemas/model-roles.v1.schema.json)，新文件仅含版本、入口、协作方式、执行模式、超时和步数。已冻结的九字段文件仍能读取，旧模型引用不再解析或授权。旧快照和历史事件不重写。版本续聊识别新入口执行模型绑定和旧版本标记。历史 Managed 会话保持原绑定。

## 部署与回退

- 默认仅在 execution 模式开启 `STUDIO_FIXED_TEAM_ENABLED` 和 `STUDIO_EXECUTION_STRATEGIES_ENABLED`。显式配置优先。保留已有模式、发布权限及确认策略检查。Pi 需要匹配的 Node 与 SDK，缺失时拒绝多成员或计划注册。
- 先升级支持新旧文件的运行时与 Pi worker，再升级平台和工作台。对历史版本验证原会话恢复与新建会话。检查模型网关统计和 Debug，确认只有授权的执行模型和成员。
- 如需阻止新配置，显式关闭对应开关并重新加载平台。已注册版本需先停止新派发并等待在途运行结束。回退旧运行时前应切回兼容旧清单的发布版本，保留新版本的会话与恢复点。不得把新版六字段清单交给旧运行时或自动重放结果未知的请求。

## 本地验证

- [NativeTeamTest](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/NativeTeamTest.java) 和 GatewayResumeTest 覆盖三套 SDK、计划配置、成员选取、任务和结果交接、子工具授权、主会话恢复及跨团队同名隔离。模型网关使用回环测试实例，厂商返回合成响应。
- SessionModelGatewayTest 检查准入拦截和用量统计。Pi worker 测试检查任务分支恢复及新会话隔离。
- AgentModelRolesTest、ExecutionRoutingTest 和 AgentCreationFlowTest 覆盖配置冻结、旧字段兼容、首页与操场存取和版本续聊。前端使用组件测试及本地预览核对执行模型字段。
- 这些验证不覆盖真实厂商自主选人质量、生产流量、外部数据库或线上发布。

### 2026-12-26 工作区验证结果

- Maven 使用独立构建目录。底座 258 项通过，契约 32 项通过，模型网关 10 项通过。跳过外部 Redis 持久化用例和依赖旧策略输入文件的测试。平台另跑创建、编译、发布、渠道与注册相关测试 97 项通过。
- Pi 使用锁定的 SDK 和 Node 24，9 项 worker 测试通过。工作台 87 项相关单测和 15 项边界检查通过，类型检查、Vite 生产构建、后端包依赖检查和源码凭据检查通过。
- 浏览器自动化在操场用例通过后发现首页预览缺少创建回执。停止自动启动浏览器的套件，补齐预览数据后在已打开的 Chrome 中核对首页生成草稿、团队预览和操场模型选择。没有重跑整套浏览器测试，未部署或重启共享服务。
