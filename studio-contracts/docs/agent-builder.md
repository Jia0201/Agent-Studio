# 首页对话式创建

所有路由都在 /api 下，使用工作空间登录会话和现有写请求防跨站校验。租户、空间与用户由后端确定。

- GET /agent-builder/sessions 返回 items、preference、models、defaultDeploymentId。items 最多包含最近 50 个会话的 id、revision、name、mode、updatedAt。
- GET /agent-builder/sessions/{uuid} 返回当前用户自己的会话。POST 到相同路径，带 Idempotency-Key 和符合 [命令合同](../schemas/agent-builder.v1.schema.json) 的正文。成功返回完整快照，包含 id、revision、mode、builderDeploymentId、lastRequestKey、draft、turns 和适用的 pending、undo、saved、application。revision 每次成功递增一。同一键和相同命令返回原回执。相同键不同内容、过期版本、进行中操作均拒绝。响应丢失只读核对 lastRequestKey。
- GET /agent-builder/builtin 只允许平台管理员，包含 name、version、engine、systemPrompt、tools、models、defaultDeploymentId 和当前用户在本空间的最近操作，不返回模型密钥。禁止修改。
- [模型提案](../schemas/agent-builder-plan.v1.schema.json) 只含 reply 和 changes。模型每轮收到当前租户和工作空间内本人可用的资源别名、名称、当前草稿和最近至多 6 轮历史。可选 resourceHints 按同一别名提供 Skill 简介、MCP 工具名等白名单信息。超出上下文预算时优先省略简介和历史，不返回凭据、连接配置、完整指令、文件或记忆正文。后端校验别名的类型和所有权，确认和保存时再校验。回答可以不含变更。用户不能通过模型提案设置权限、审批或提交保存。
- auto 直接应用草稿，step 在任何自动变更前等待，smart 对技能、MCP 和记忆变更等待。确认前锁定其他命令。拒绝只丢弃等待确认的部分。模式按会话保存，新会话读取该用户在该工作空间上次选择。仅 save 写入正式应用草稿，不发布。

`GET /agent-builder/builtin` 的 `agents` 数组列出 `agent-builder`（首页 Agent 创建助手）、`skill-builder`（Skill 创建助手）、`a2ui-builder`（卡片设计助手）、`evaluation-seed`（种子问题生成助手）和 `evaluation`（评测助手）。每项仅含 `id`、`name`、`engine`、`version`、`systemPrompt` 和字符串数组 `tools`。例如评测助手的 `id` 为 `evaluation`，没有工具时 `tools` 为空数组。这些助手共用当前空间的模型目录与隔离策略。卡片设计和评测时可单独选择模型。保留首页助手的原顶层字段，`activity` 只记录本人在本空间的首页助手操作。无平台管理员身份的成员访问此接口返回 403，普通会话索引不返回内置提示词。

## 创建助手流式回复

start 和 message 可在原 POST 请求中发送 `Accept: text/event-stream`。仍使用同一把幂等键和版本号。服务端可在开始流式传输前返回普通 JSON。流式响应使用 UTF-8，每帧为一个 `data:` JSON 对象并以空行结束。

- `{"type":"progress","record":{"step":"accepted","at":"2026-12-15T01:02:03Z"}}` 表示服务端已受理。只有取得该次幂等操作的执行资格后才发送。后续按实际处理顺序发送同样的 progress 帧。record.step 依次可为 accepted、catalog、runtime、submitted、model、reply、sandbox_closed（仅受控会话）、validated。at 为 ISO 8601 的服务端观测时间。catalog 可带 models、skills、mcp、memory 四个非负整数，表示当轮可见的资源数量。model 仅在有实际模型请求证据时出现。不得从草稿挂载推断已调用工具。最终同一轮 turns[].records 保存有序记录，turns[].environment 取 agentscope、execution 或 sandbox，tools 与 scripts 只放有实际执行证据的名称数组。旧会话无记录时不补造。
- `{"type":"delta","text":"建议创建"}` 只追加本次根回复的可见文字，不包含提案、内部事件或思考。允许零到多帧。没有增量事件时直接等待终态。
- `{"type":"done","session":{...}}` 带完整成功快照。用它替换临时文本，按会话、版本和请求键核对后更新草稿。
- `{"type":"error","status":409,"error":"BUILDER_DELIVERY_RESULT_UNKNOWN"}` 表示失败。连接中断、缺少终态或回执不匹配时按原请求查询结果，禁止自动再发。已关闭客户端连接不构成运行被取消的证据。

内部增量通道使用 `GET /api/sessions/{id}/events/stream?after=0&event_deltas=agent.message`。多底座网关仅对通过内部认证、归属和命名空间校验的 AgentScope 创建助手私有会话开放该路径。浏览器通过工作台会话 POST 接收处理后的可见回复，无权订阅内部事件。实时增量不做历史重放，持久会话以平台终态为准。

创建会话索引和内置助手信息的 sandboxMode 表示部署策略。平台和网关采用相同的[会话模式](execution-isolation-v1.md)，默认为 execution。指定 required 后整会话进入隔离节点，指定 off 后使用原 AgentScope Service。设置 `STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED=true` 时只允许 required 生成。要求整会话隔离且节点不可用时拒绝生成。手动编辑、历史读取和已完成请求回放不触发运行。

两种受控模式下，每次 start 或 message 为当前用户新建一个专属的 AgentScope Harness 会话。模型输入仍由创建会话的已授权快照、草稿和历史生成。每轮完成即关闭会话。创建助手只能使用[本轮授权的文件工具](sandbox-files-v1.md)，目标应用的底座和挂载不改变它的执行权限。

隔离网关对无工具的内置创建助手使用固定模型协议请求流式输出。Responses 的可见文本增量可先于 response.completed 到达，只有收到成功终态才可继续校验提案。提前断开、单独 [DONE] 或失败事件均不算成功。上游按普通 JSON 返回时读取同一次响应，禁止为获得增量再次调用。

- 成功时 runtime 记录的 runner 为 harness，environment 在 execution 下为 execution，在 required 下为 sandbox。submitted 的回执与持久运行归属匹配，reply 之后收到网关关闭确认才发送 sandbox_closed，随后 validated。两种模式均使用这个关闭事件，只有 required 涉及会话容器。off 沿用 agentscope。
- 派发前，运行目录不可用、建会话时网关返回 5xx 或无法读取新会话历史，返回 503 `BUILDER_RUNTIME_UNAVAILABLE`。例如 `{"type":"error","status":503,"error":"BUILDER_RUNTIME_UNAVAILABLE"}`。保留输入，不自动重发。仅在明确要求整会话隔离且无法满足时使用 `BUILDER_SESSION_SANDBOX_UNAVAILABLE`。不能由通用 502 推断沙箱节点状态。
- 身份、执行器、会话或运行编号不一致，无权工具活动或未确认回收时不应用提案。超时只对已核验的本轮运行请求一次取消，不自动重发用户消息。BUILDER_SANDBOX_EXECUTION_FAILED 表示隔离执行失败，派发后的 BUILDER_SANDBOX_CLEANUP_UNCONFIRMED 和 BUILDER_DELIVERY_RESULT_UNKNOWN 需要按原请求核对。

## 应用底座和成员挂载

- 会话索引、内置助手信息和个人默认模型的 models 项可带 runtimes 数组，对应当前连接可用的执行底座。应用底座选择不依赖已选模型。选择后按兼容目录列出应用模型，不兼容的执行模型需重新选择。后端筛选当轮模型别名并复验提案。创建助手的模型目录保持独立。

- 创建会话 draft、应用草稿 definition 及固定版本 definition 顶层可选 runtime，值为 agentscope、pi 或 google-adk。应用共用同一底座。省略时保持旧版默认行为，创建助手本身保持原有 AgentScope。底座由用户在页面上选择。启用三类模型后，已有调试会话从下一轮开始跟随保存版本，发布入口从下一轮开始跟随已发布版本。创建助手不能代替用户修改底座或全局默认值。不支持的底座、模型和团队组合应明确提示并阻止运行，不自动降级。
- 主智能体仍用草稿顶层 skillVersionIds 和 mcpConnectionIds。execution.members 中的各成员可分别带同名数组。每种上限 32，引用各自可用的资源版本。手动使用版本 UUID，模型只可返回同类的当轮别名。对话修改同一成员时省略该数组保留已有挂载，显式空数组清除。新成员默认不挂载。智能确认或逐步确认下先确认再应用，确认后再次校验当事人可访问的资源。保存后以 definition.members 中对应成员的绑定为准。

## 操场调试的回执

POST /agent-runs 返回 accepted、sessionId、receipt、run。receipt.studio.requestKey 必须匹配提交键。支持回执的官方托管会话在 receipt 返回本次 user.message 的 inputEventSeq（十进制字符串），如有事件 ID 同时返回 inputEventId。运行记录在有可靠输入事件时返回同名字段。只有相同会话、相同应用版本、输入事件序号和可用的事件 ID 都匹配，且只命中一个运行时才能归属。当 run 为 null 时，可按 sessionId 只读查询应用运行列表。没有回执的旧服务保留未确认状态。

正例为请求 K 在会话 S 收到事件 7，只有同一应用版本中输入事件为 7 的运行可被选中。反例包括同一会话其他客户端的运行、只有时间或顺序相近、缺少回执、同序号但不同事件 ID、多个候选。不得按最新一条、输入文本相同或唯一新增候选自动认领。

## 执行方式、团队和进度

操场 POST /agent-applications 接受可选的 execution，首页会话的 edit 和 save 命令使用 draft.execution。两者遵循 [创建字段](../schemas/agent-builder.v1.schema.json) 的取值范围。首页提案只能用 [模型提案合同](../schemas/agent-builder-plan.v1.schema.json) 允许的字段，模型连接通过当前目录别名引用。命令的 mode 控制草稿变更确认，execution.mode 控制保存后的运行方式。

- mode 可选 react 或 plan。collaboration 可选 single、supervisor、teams。single 只含主智能体，members 和 leader 均为空。
- supervisor 在同一应用中由 main 负责分派与汇总，leader 固定为空字符串。members 是最多 15 个子智能体的完整列表，兼容原有空列表。每项包含稳定的 id、名称 name、职责 role 和 deploymentId（三类模型开启时，留空使用个人默认模型）。手动编辑用实际部署 ID，对话提案只用当前目录内的模型别名。成员不继承主智能体的技能、MCP 或记忆，不能相互委派。
- 首页保存时，负责人可直接委派给新成员。再次保存已有成员时，只有负责人、协作方式均未改变，且原授权包含该成员，才保留委派授权。创建助手不可通过修改草稿恢复已撤销的授权。
- AI Teams 在旧模板中使用 multi 与 supervisor 组合，必须至少有一位额外成员。leader 为空时由 main 负责，否则指向 members 中的成员 id。负责人在保存后的成员列表排第一位。更换负责人不自动转移旧的委派授权。提案合入当前草稿后校验成员、模型、负责人和协作方式的一致性。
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

[模型快照](../schemas/model-pin.v1.schema.json) 只从已授权的固定部署、厂商和凭据版本生成。优先使用部署的聊天适配器，未配置时使用厂商协议。旧版 Chat Completions 快照保持原格式。平台凭据快照支持以下取值，见[正反例](../fixtures/model-pin.json)。

- `protocol=openai-responses` 的 `baseUrl` 是最终请求地址。使用继承地址或模型基础地址时，平台补一次 `/responses`。完整地址按已授权配置发送。
- `protocol=openai-chat-full` 的 `baseUrl` 也是最终请求地址，使用 Chat Completions 请求体。
- `protocol=anthropic` 使用 [Messages](https://platform.claude.com/docs/en/api/messages/create)。继承或覆盖基础地址时追加 `/messages`，完整地址保持原样。只有 AgentScope 可用。使用固定版本凭据发送单个 `x-api-key` 和 `anthropic-version`。流必须以 `message_stop` 完成，结束前不交付工具调用。缺失用量保持未知。
- 三种协议均要求 `credentialRef=platform-version`，平台在签发凭据时再核对协议、模型和地址。数据面禁止拼接第二段路径、自动重试和跨协议回退。聊天输入、模型回复和工具结果不能覆盖请求地址。

## 应用模型分工

配置 `execution.modelRoles` 启用模型分工。决策模型 `decisionDeploymentId` 和编排模型 `orchestrationDeploymentId` 分别选择聊天部署。各成员在 `deploymentId` 独立选择执行模型。没有第四项主模型。保存时未选的字段使用当前用户在当前工作空间的默认模型，若缺少默认模型则要求补选。只允许 `decisionType=llm`。

运行网关通过 [模型分工清单](../schemas/model-roles.v1.schema.json) 读取平台编译的固定模型引用，运行时通过授权代理解析。仅执行时隔离支持三套底座，固定成员和计划执行需开启对应的平台功能。Pi 和 Google ADK 的会话代理支持 Responses 和已授权的完整 Chat Completions 地址。直接模式的地址限制保持不变。

## 操场编排创建与调试

操场使用 `POST /api/agent-applications`，请求头带 `Idempotency-Key`。新建时可提交 `{name, goal?, definition}`，其中 definition 与草稿 PATCH 的可编辑定义一致。成员、委派、模型和资源在同一修订保存。旧版扁平请求仍可用，两种格式不能混传。服务端校验成员和资源归属，不接受浏览器提交的模型快照。

`POST /api/agent-runs` 在三类模型生效的应用中按当前草稿调试。响应的 `applicationVersionId` 表示本次实际接受的版本。已发布入口按当前发布指针，授权体验按授权所固定的版本。运行中不会替换配置。仅执行时隔离网关接受平台在原会话上提交的 `POST /api/v1/chats/{chatId}/configuration`，参数仅含 `previousAgentId` 和 `agentId`，必须是同一主体的已注册配置。工具权限和底座状态在切换后重新校验。
