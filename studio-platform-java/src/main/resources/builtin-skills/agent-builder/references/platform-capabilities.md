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
- 首次设计决定 `mode` 和 `collaboration`，已有方案只改本轮涉及的选项。仅执行时隔离下，按需设置 `maxIterations`（1 至 32）、`timeoutSeconds`（1 至 300）和 `steps`（1 至 16），不额外设置全局预算。常用字段为 `mode`、`collaboration`、`members`、`leader`、`steps`、`maxIterations`、`timeoutSeconds`。如环境明确支持，可用 `replan`、`showProgress`、`shareProgress`、`discussion`、`review`、`reassign`（布尔值），`replans`（0 至 20）、`parallelism`（1 至 8）、`rounds`（1 至 10）。

## 3. A2UI 动态交互卡片使用与匹配指引
- 分类包括 `order`（订单业务）、`approval`（审批流程）、`analytics`（数据看板）、`form`（表单交互）、`general`（通用业务）。
- 从 `studio_list_cards` 的结果中结合 `name` 和 `category` 匹配，挂载使用 `cardId`（如「账户卡片」匹配「账户总览」，「经营周报卡片」匹配「门店经营周报」）。
- 开启 `a2uiEnabled: true` 后，平台会自动注入空间主色、允许的 A2UI 组件白名单以及已挂载参考卡片的 Few-Shot 布局规范；运行时需结合实际工具/MCP 返回数据动态填充，严禁照抄样例数据。
- 需要的布局没有已发布卡片时说明缺口，给出建议名称、展示字段和交互，在「卡片配置」新建并发布后重新查询。不能用开关代替用户要求的卡片绑定。

## 4. 多成员挂载与保留规则
- 修改 `members` 或切换 `collaboration` 时必须输出完整 `members` 数组与 `leader`。
- 每个成员必填 `id`、`name`、`role`、`deploymentId`。新成员未指定模型时填 `"deploymentId":""`。用 `role` 说明成员的完整职责。其余可选字段仅限 `skillVersionIds` 和 `mcpConnectionIds`。
- 保留未变成员的 `id`、姓名、职责和模型，省略未变的资源字段。修改成员资源时只在该成员内给出对应字段的完整列表，明确清空时才填 `[]`。

## 5. 选择方式的例子

以下仅示范用户要求调整执行与协作配置时的变更。新建时还要根据实际场景写名称和完整提示词，不得照抄示例资源或编造可用能力。

**制度问答**。一个角色按问题检索条款，命中多个版本时需要追问。即使涉及多份资料，也不必为每份资料各设一人。

```json
{"reply":"建议用 ReAct 单智能体，先确认适用时间，再根据制度版本答复。还需核实可引用的知识库。","changes":{"execution":{"mode":"react","collaboration":"single","leader":"","members":[]}}}
```

**售后分派**。主智能体处理一般咨询，按需委派专员核对运费。后台接口未接入时只能用用户提供的明细试算。

```json
{"reply":"建议用 ReAct 主从协作，主智能体确认意图，运费有争议时交由专员核算。未接入订单数据前只提供试算。","changes":{"execution":{"mode":"react","collaboration":"supervisor","leader":"","members":[{"id":"freight","name":"运费专员","role":"根据件数、基础运费和优惠条款核算应付金额，向主智能体返回计费明细和差额。缺少优惠适用日期时退回追问，金额不一致时保留双方口径，不执行退款。","deploymentId":""}]}}}
```

**经营报告**。需要按验收顺序完成核算、独立复核和统一成稿。主智能体协调两人基于同一份资料独立核查，差异未解时保留分歧。

```json
{"reply":"建议用 Plan 安排核算、复核、成稿三个阶段。采用 AI Teams，由分析与复核成员分别核对同一份报表，主智能体汇总。","changes":{"execution":{"mode":"plan","collaboration":"teams","leader":"","members":[{"id":"analysis","name":"经营分析","role":"按门店和账期核算净销售额，列出退款和异常项，向主智能体交付指标、口径及来源。账期不全时标明缺失日期，不外推整月。","deploymentId":""},{"id":"review","name":"数据复核","role":"按原始收款与退款明细独立复算净额，向主智能体交付核对结果和差异所在的门店、日期。缺少明细时列出待补资料，不把未核对项标为通过。","deploymentId":""}]}}}
```
