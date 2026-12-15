# 首页对话式创建

所有路由都在 /api 下，使用工作空间登录会话和现有写请求防跨站校验。租户、空间与用户由后端确定。

- GET /agent-builder/sessions 返回 items、preference、models、defaultDeploymentId。items 最多包含最近 50 个会话的 id、revision、name、mode、updatedAt。
- GET /agent-builder/sessions/{uuid} 返回当前用户自己的会话。POST 到相同路径，带 Idempotency-Key 和符合 [命令合同](../schemas/agent-builder.v1.schema.json) 的正文。成功返回完整快照，包含 id、revision、mode、builderDeploymentId、lastRequestKey、draft、turns 和适用的 pending、undo、saved、application。revision 每次成功递增一。同一键和相同命令返回原回执。相同键不同内容、过期版本、进行中操作均拒绝。响应丢失只读核对 lastRequestKey。
- GET /agent-builder/builtin 只允许平台管理员，包含 name、version、engine、systemPrompt、tools、models、defaultDeploymentId 和当前用户在本空间的最近操作，不返回模型密钥。禁止修改。
- [模型提案](../schemas/agent-builder-plan.v1.schema.json) 只含 reply 和 changes。模型只收到当轮资源别名、名称、当前草稿和有限历史。后端校验别名的类型和所有权，确认和保存时再校验。回答可以不含变更。用户不能通过模型提案设置权限、审批或提交保存。
- auto 直接应用草稿，step 在任何自动变更前等待，smart 对技能、MCP 和记忆变更等待。确认前锁定其他命令。拒绝只丢弃等待确认的部分。模式按会话保存，新会话读取该用户在该工作空间上次选择。仅 save 写入正式应用草稿，不发布。

## 操场调试的回执

POST /agent-runs 返回 accepted、sessionId、receipt、run。receipt.studio.requestKey 必须匹配提交键。支持回执的官方托管会话在 receipt 返回本次 user.message 的 inputEventSeq（十进制字符串），如有事件 ID 同时返回 inputEventId。运行记录在有可靠输入事件时返回同名字段。只有相同会话、相同应用版本、输入事件序号和可用的事件 ID 都匹配，且只命中一个运行时才能归属。当 run 为 null 时，可按 sessionId 只读查询应用运行列表。没有回执的旧服务保留未确认状态。

正例为请求 K 在会话 S 收到事件 7，只有同一应用版本中输入事件为 7 的运行可被选中。反例包括同一会话其他客户端的运行、只有时间或顺序相近、缺少回执、同序号但不同事件 ID、多个候选。不得按最新一条、输入文本相同或唯一新增候选自动认领。

## 执行方式、团队和进度

操场 POST /agent-applications 接受可选的 execution，首页会话的 edit 和 save 命令使用 draft.execution。两者遵循 [创建字段](../schemas/agent-builder.v1.schema.json) 的取值范围。首页提案只能用 [模型提案合同](../schemas/agent-builder-plan.v1.schema.json) 允许的字段，模型连接通过当前目录别名引用。命令的 mode 控制草稿变更确认，execution.mode 控制保存后的运行方式。

- mode 可选 react 或 plan。collaboration 可选 single、supervisor、teams。AI Teams 在旧模板中使用 multi 与 supervisor 组合，必须至少有一位额外成员。leader 为空时由 main 负责，否则指向 members 中的成员 id。负责人在保存后的成员列表排第一位。更换负责人不自动转移旧的委派授权。
- 操场的 execution.resources 支持 skill、mcp 和 memory。首页草稿沿用 skillVersionIds、mcpConnectionIds、memoryResourceIds。两个入口都将资源和模型固定到版本成员。合并时冲突的引用不得覆盖。成员未指定模型时，在创建修订时绑定主模型。
- 读回和 PATCH /agent-applications/{id}/draft 使用 [版本策略](../schemas/agent-definition.v1.schema.json) 的 execution，已拆出的成员、资源和委派以 definition.members 为准，不能又在策略里提交第二份。PATCH 使用 If-Match。旧修订没有 execution 时按原定义读取。
- 数值为空串表示继承默认值。maxIterations 默认 8，timeoutSeconds 默认 120，steps 默认 20，replans 默认 3，parallelism 默认 4，rounds 默认 3。零预算或零次调整不会被替换为默认值。showProgress 面向当前用户，shareProgress 面向授权成员。
- 只有固定配置启用计划并允许面向用户展示，且官方根执行器返回完整成功的 studio_plan 回执时，tool.operation.succeeded 的 payload.studioProgress 才会包含 kind、visible、revision、completed、total。其值来自真实执行回执。代入其他工具、子调用、越界计数、失败、截断或无法解析的结果不产生进度。没有回执时不从成员配置推断执行顺序。
- [模型快照](../schemas/model-pin.v1.schema.json) 的 studioExecution 限定在入口成员，应与固定成员键和授权列表一起校验。运行插件不支持时阻止编译。草稿保存不授予外部写权限。未知结果须核实原请求，禁止自动重发。

## 个人默认模型与手动编辑

- GET /model-default 返回当前租户、工作空间和用户的 deploymentId（未设置或已不可用时为 null）与 models（可用聊天部署的 id、name、model）。PUT /model-default 使用[个人模型合同](../schemas/model-default.v1.schema.json)，返回同样的结果。选择有效部署或显式传 null 清除。见[正反例](../fixtures/model-default.json)。拒绝代他人设置、跨空间、禁用、凭据无效和不支持聊天的部署。不可用时不展示旧部署信息。
- GET /agent-builder/sessions 的 defaultDeploymentId 优先使用个人默认值，未设置有效默认值时沿用既有平台配置或唯一可用模型规则。start 显式指定的 builderDeploymentId 控制助手，新草稿优先使用个人默认部署。变更默认值不修改既有会话、手选模型或已保存应用。
- 手动编辑通过 edit 合并连续输入并串行同步，使用已有 revision 和 Idempotency-Key。只更新当前会话。发送时必须使用最新草稿，可在 message 中附带尚未同步的编辑。模型接收的当前草稿优先于历史记录。edit 不发起模型请求，也不保存应用。迟到的响应不能覆盖新输入，版本冲突或未知结果不得自动重放。

## 创建助手和 AgentScope 的模型协议

[模型快照](../schemas/model-pin.v1.schema.json) 只从已授权的固定部署、厂商和凭据版本生成。优先使用部署的聊天适配器，未配置时使用厂商协议。旧版 Chat Completions 快照保持原格式。平台凭据快照新增以下两种取值，见[正反例](../fixtures/model-pin.json)。

- `protocol=openai-responses` 的 `baseUrl` 是最终请求地址。使用继承地址或模型基础地址时，平台补一次 `/responses`。完整地址按已授权配置发送。
- `protocol=openai-chat-full` 的 `baseUrl` 也是最终请求地址，使用 Chat Completions 请求体。
- 两种协议均要求 `credentialRef=platform-version`，平台在签发凭据时再核对协议、模型和地址。数据面禁止拼接第二段路径、自动重试和跨协议回退。聊天输入、模型回复和工具结果不能覆盖请求地址。
