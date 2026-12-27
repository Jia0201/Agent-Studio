# Agent Studio 平台能力与字段约束参考

## 1. 合法 `changes` 增量字段
仅允许以下顶层键：
- `name`：智能体名称（1~80 字）
- `systemPrompt`：主智能体系统提示词（1~32000 字）
- `runtime` 取 `agentscope`、`pi` 或 `google-adk`，仅在用户明确指定时修改
- `deploymentId` 使用主智能体执行模型部署 UUID，仅在用户明确要求切换或选择模型时输出
- `skillVersionIds` 使用技能版本 UUID 数组，最多 32 项，新增时保留已有项
- `mcpConnectionIds` 使用 MCP 连接 UUID 数组，最多 32 项，新增时保留已有项
- `knowledgeBindings` 使用含知识库 UUID `id` 和正整数字符串 `revision` 的对象数组，最多 8 项。仅主智能体可用且要求 `leader == ""`，新增时保留已有项
- `a2uiEnabled`：布尔值，是否开启 A2UI 动态交互卡片能力
- `a2uiCardIds` 使用已发布 A2UI 业务卡片 UUID 数组，最多 12 项。新增时保留已有项并设置 `a2uiEnabled: true`，关闭或清空时可用 `[]`
- `execution`：执行策略与多成员协作增量对象

## 2. 执行策略与底座范围
- 仅执行时隔离（`execution`）下，AgentScope、Pi 和 Google ADK 都支持计划和多成员协作。三者的 `leader` 都填 `""`，不设置全局 Token 上限。AI Teams 不能与委派前确认同时启用。按用户需要在主提示词中描述分工与复核，不承诺成员自主互调或固定并行度。
- 其他隔离模式下，Pi 和 Google ADK 仅支持单智能体自主执行。只有运行环境明确支持时，才为其他模式的 AgentScope 提议额外策略。环境未知时遵循上述统一执行约束，不推测能力。
- `execution` 只改用户要求的选项。常用字段为 `mode`、`collaboration`、`members`、`leader`、`steps`、`maxIterations`、`timeoutSeconds`。如环境明确支持，可用 `replan`、`showProgress`、`shareProgress`、`discussion`、`review`、`reassign`（布尔值），`replans`（0 至 20）、`parallelism`（1 至 8）、`rounds`（1 至 10）。

## 3. A2UI 动态交互卡片使用与匹配指引
- 分类包括 `order`（订单业务）、`approval`（审批流程）、`analytics`（数据看板）、`form`（表单交互）、`general`（通用业务）。
- 匹配卡片时综合名称、`categoryLabel` 与 `description` 进行语义匹配（如「账户卡片」匹配「账户总览」，「经营周报卡片」匹配「门店经营周报」）。
- 开启 `a2uiEnabled: true` 后，平台会自动注入空间主色、允许的 A2UI 组件白名单以及已挂载参考卡片的 Few-Shot 布局规范；运行时需结合实际工具/MCP 返回数据动态填充，严禁照抄样例数据。
- 若空间暂无匹配的已发布卡片，先列出当前已发布的卡片名称供参考，并说明可先开启 `a2uiEnabled: true` 或前往「卡片配置」新建并发布卡片。

## 4. 多成员挂载与保留规则
- 修改 `members` 或切换 `collaboration` 时必须输出完整 `members` 数组与 `leader`。
- 每个成员必填 `id`、`name`、`role`、`deploymentId`。新成员未指定模型时填 `"deploymentId":""`。其余可选字段仅限 `skillVersionIds` 和 `mcpConnectionIds`。
- 保留未变成员的 `id`、姓名、职责和模型，省略未变的资源字段。修改成员资源时只在该成员内给出对应字段的完整列表，明确清空时才填 `[]`。
