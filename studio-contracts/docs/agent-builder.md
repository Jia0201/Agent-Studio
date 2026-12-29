# 首页对话式创建

所有路由都在 /api 下，使用工作空间登录会话和现有写请求防跨站校验。租户、空间与用户由后端确定。

- GET /agent-builder/sessions 返回 items、preference、models、defaultDeploymentId。items 最多包含最近 50 个会话的 id、revision、name、mode、updatedAt。
- GET /agent-builder/sessions/{uuid} 返回当前用户自己的会话。POST 到相同路径，带 Idempotency-Key 和符合 [命令合同](../schemas/agent-builder.v1.schema.json) 的正文。成功返回完整快照，包含 id、revision、mode、builderDeploymentId、lastRequestKey、draft、turns 和适用的 pending、undo、saved、application。revision 每次成功递增一。同一键和相同命令返回原回执。相同键不同内容、过期版本、进行中操作均拒绝。响应丢失只读核对 lastRequestKey。
- GET /agent-builder/builtin 只允许平台管理员，包含 name、version、engine、systemPrompt、tools、models、defaultDeploymentId 和当前用户在本空间的最近操作，不返回模型密钥。禁止修改。
- [模型提案](../schemas/agent-builder-plan.v1.schema.json) 只含 reply 和 changes。变更使用与手动编辑相同的资源 UUID，知识库使用 id 和 revision。首页校验提案结构和草稿修改权限。执行侧负责发现可用资源，缺少可靠标识时不得猜测。确认写入私人草稿，正式保存由应用配置服务授权。回答可以不含变更。模型不能设置权限、审批或提交保存。
- auto 直接应用草稿，step 在任何自动变更前等待，smart 对技能、MCP、知识库和卡片挂载等敏感变更等待。确认前锁定其他命令。拒绝只丢弃等待确认的部分。模式按会话保存，新会话读取该用户在该工作空间上次选择。仅 save 写入正式应用草稿，不发布。

`GET /agent-builder/builtin` 的 `agents` 数组列出 `agent-builder`（首页 Agent 创建助手）、`skill-builder`（Skill 创建助手）、`a2ui-builder`（卡片设计助手）、`evaluation-seed`（种子问题生成助手）和 `evaluation`（评测助手）。每项包含 `id`、`name`、`engine`、`version`、`systemPrompt` 和字符串数组 `tools`。没有工具时 `tools` 为空数组。首页通过 `skills` 数组展示 `agent-builder-workflow` 和 `agent-prompt-design`。首页助手注册两个只读包和读取入口，智能体通过 `load_skill_through_path` 按需读取规范和示例。挂载列表只说明可用能力，执行步骤仅据本轮真实事件展示。Skill 创建助手的 `skills` 数组展示两个只读挂载 `skill-creator` 和 `verification-before-completion`，额外提供 `sourceUrl`、`revision`（上游提交）及 `license`。每项包括 `id`、`name`、`description`、`instructions` 和相对文件路径数组 `files`。这些助手共用当前空间的模型目录与隔离策略。创建 Skill、设计卡片和评测时可单独选择模型。保留首页助手的原顶层字段，`activity` 只记录本人在本空间的首页助手操作。无平台管理员身份的成员访问此接口返回 403，普通会话索引不返回内置提示词。

系统设置仅按各助手自身的 `skills` 展示内置挂载。顶层模型目录、沙箱策略与用户在创建页选择的会话权限不属于某个助手的挂载清单。

`GET /api/agent-builder/builtin/activity/{sessionId}?action=message&createdAt=2026-12-26T01%3A02%3A03Z` 仅限平台管理员按列表中的会话、动作和原始时间读取本人在当前租户、空间内的一次操作。只返回[详情合同](../schemas/builtin-activity.v1.schema.json)允许的字段。匹配不到返回 404，不能唯一定位返回 409。仅成功的开始或消息操作可带本轮处理结果与已记录步骤。其他操作不沿用上一轮记录。旧记录无步骤时返回空数组。不返回对话原文、草稿、幂等键或上游响应。[样例](../fixtures/builtin-activity.json)和[反例](../test/builtin-activity.test.mjs)覆盖字段边界。

卡片设计助手的 `skills` 同样提供来源、提交版本和许可证，依次为 `card-ui-design`、`card-layout`、`card-h5-adapt`、`card-a2ui-compose` 和 `card-code-quality`。每个包的 `files` 包括 `SKILL.md`、场景参考和上游许可。版本和文件由平台固定，生成请求不接收 Skill 指定或覆盖参数。

每个助手条目遵循[内置智能体清单契约](../schemas/builtin-agent.v1.schema.json)及[正反例](../fixtures/builtin-agent.json)。正常条目不带 `skillStatus`。内置包不完整时，仅受影响的条目返回 `skillStatus: "unavailable"`，同时将 `systemPrompt` 置空、`tools` 置为 `[]` 并省略 `skills`，保留身份与版本。其他条目照常返回。工作台按条目隔离异常，不展示或缓存残缺的提示词与工具。

## 创建助手流式回复

start、message 和 dispatch 可在原 POST 请求中发送 `Accept: text/event-stream`。仍使用同一把幂等键和版本号。服务端可在开始流式传输前返回普通 JSON。流式响应使用 UTF-8，每帧为一个 `data:` JSON 对象并以空行结束。

- `{"type":"progress","record":{"step":"accepted","at":"2026-12-15T01:02:03Z"}}` 表示服务端已受理。只有取得该次幂等操作的执行资格后才发送。后续按实际处理顺序发送同样的 progress 帧。record.step 依次可为 accepted、runtime、submitted、model、reply、session_retained、validated。旧会话兼容 sandbox_closed。at 为 ISO 8601 的服务端观测时间。model 仅在有实际模型请求证据时出现。不得从草稿挂载推断已调用工具。最终同一轮 turns[].records 保存有序记录，新生成的 turns[].environment 只取 execution 或 sandbox，tools 与 scripts 只放有实际执行证据的名称数组。旧会话无记录时不补造。
- 首页直接接收真实执行步骤的 progress 帧，例 `{"type":"progress","record":{"step":"agent","seq":"5","kind":"tool_start","tool":"studio_read_text","at":"2026-12-26T01:02:03Z"}}`。同一轮的 `turns[].agentSteps` 按运行事件顺序保存这些[执行步骤](../schemas/agent-builder.v1.schema.json#/$defs/agentStep)。平台校验和会话保留回执仍保存在 records 中。
- [步骤正反例](../fixtures/agent-builder-steps.json)中的 seq 是本轮根事件的十进制序号字符串，允许跳号。同一轮按序去重，预览不推进持久游标。连接中断或进度格式异常时沿用 BUILDER_DELIVERY_RESULT_UNKNOWN，按原请求键核对终态，从会话快照恢复已完成步骤。旧会话可省略 agentSteps。
- 仅记录本轮根模型的开始、结束和已授权工具的调用、结果。根据事件序号去重，优先使用事件时间，缺失时取服务端观测时间。iteration 只接受底座上报的轮次。界面按真实模型请求、工具调用及可见回复增量更新。没有循环证据时不推算轮次。禁止附带模型思考正文、工具参数、结果正文或内部标识。
- 首页发送 `Prefer: draft-progress` 时，平台在根回复正文后按接收顺序推送[草稿进度](../schemas/agent-builder.v1.schema.json#/$defs/draftProgress)，如 `{"type":"progress","record":{"step":"draft","at":"2026-12-27T09:09:08Z","field":"execution","members":1}}`。field 仅取 changes 的已知一级字段，members 仅统计已完整接收的团队成员对象。每个字段最多发一次进入信号，每个成员最多一次计数。无变更、无有效增量、回放或未声明偏好时可没有此类帧。该信号仅供显示，禁止包含字段值、部分配置和推理，不写入回执，不改变权限或执行顺序。只有 done 中的已校验快照才能更新草稿。
- `{"type":"delta","text":"建议创建"}` 只追加本次根回复的可见文字，不包含提案、内部事件或思考。允许零到多帧。没有增量事件时直接等待终态。
- `{"type":"done","session":{...}}` 带完整成功快照。用它替换临时文本，按会话、版本和请求键核对后更新草稿。
- `{"type":"error","status":409,"error":"BUILDER_DELIVERY_RESULT_UNKNOWN"}` 表示失败。连接中断、缺少终态或回执不匹配时按原请求查询结果，禁止自动再发。已关闭客户端连接不构成运行被取消的证据。

首页将生成交给平台的创建助手运行入口。内部提交和事件订阅遵循[执行网关事件协议](gateway-event-socket.md)，每轮只提交一次，断线只按游标恢复订阅。浏览器通过工作台会话 POST 接收投影后的进度和可见回复，无权订阅网关原始事件。实时增量不做历史重放，持久会话以平台终态为准。

创建会话索引和内置助手信息的 sandboxMode 表示部署策略。平台和网关采用相同的[会话模式](execution-isolation-v1.md)，默认为 execution。首页的首条需求、后续消息和排队派发均只通过 Agent 执行网关。required 将整会话交给隔离节点。off 或未配置网关时拒绝生成，返回 503 `BUILDER_RUNTIME_UNAVAILABLE`。禁止直连底座或模型服务。设置 `STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED=true` 时只允许 required 生成。要求整会话隔离且节点不可用时拒绝生成。手动编辑、历史读取和已完成请求回放不触发运行。

首页使用当前登录用户、空间和会话固定的模型调用内置创建助手。传给执行网关的消息只含本轮用户输入。例如用户发送“换成 Pi”，消息就是“换成 Pi”。不得把目录、资源说明、草稿、历史或凭据拼进消息。上下文装配由执行侧负责。追问时平台从当前所有者已锁定的创建会话提取最新草稿。已绑定会话通过原底座会话及检查点延续上下文，history 为空，仅旧版已关闭会话首次迁移时提供最近六轮成功问答。草稿包含本轮手动编辑，经独立的内部 `builderContext` 传递。仅模型输入可读，当前草稿优先于过往建议。禁止携带旧模型分工、记忆挂载、附件内容、授权、原始执行事件或排队中的消息。首页以当前会话草稿为基准校验返回的变更，确认只更新私人草稿，保存时由应用配置服务核对权限和资源版本。创建助手可按需使用只读目录、内置 Skill 和[本轮授权的文件工具](sandbox-files-v1.md)，目标应用的底座和挂载不改变它的执行权限。

隔离网关使用固定模型协议请求流式输出。创建助手按需调用工具或直接答复，文件开关不改变 ReAct 循环预算。Responses 的可见文本增量可先于 response.completed 到达，只有收到成功终态才可继续校验提案。提前断开、单独 [DONE] 或失败事件均不算成功。上游按普通 JSON 返回时读取同一次响应，禁止为获得增量再次调用。

- 成功时 runtime 记录的 runner 为 harness，environment 在 execution 下为 execution，在 required 下为 sandbox。submitted 的回执与持久运行归属匹配，reply 之后用 session_retained 表示保留已核验的底座会话，随后 validated。旧回执的 sandbox_closed 仍可读取。两者互斥。
- 派发前，运行目录不可用、建会话时网关返回 5xx 或无法读取新会话历史，返回 503 `BUILDER_RUNTIME_UNAVAILABLE`。例如 `{"type":"error","status":503,"error":"BUILDER_RUNTIME_UNAVAILABLE"}`。保留输入，不自动重发。仅在明确要求整会话隔离且无法满足时使用 `BUILDER_SESSION_SANDBOX_UNAVAILABLE`。不能由通用 502 推断沙箱节点状态。
- 身份、执行器、会话或运行编号不一致，无权工具活动或未确认回收时不应用提案。超时只对已核验的本轮运行请求一次取消，不自动重发用户消息。BUILDER_SANDBOX_EXECUTION_FAILED 表示隔离执行失败，派发后的 BUILDER_SANDBOX_CLEANUP_UNCONFIRMED 和 BUILDER_DELIVERY_RESULT_UNKNOWN 需要按原请求核对。

## 应用底座和成员挂载

- 会话索引、内置助手信息和个人默认模型的 models 项可带 runtimes 数组，对应当前连接可用的执行底座。应用底座选择不依赖已选模型。选择后按兼容目录列出应用模型，不兼容的执行模型需重新选择。创建助手的模型目录保持独立。

- 创建会话 draft、应用草稿 definition 及固定版本 definition 顶层可选 runtime，值为 agentscope、pi 或 google-adk。应用共用同一底座。省略时保持旧版默认行为，创建助手本身保持原有 AgentScope。启用三类模型后，已有调试会话从下一轮开始跟随保存版本，发布入口从下一轮开始跟随已发布版本。不支持的底座、模型和团队组合应明确提示并阻止运行，不自动降级。
- 用户可手选底座或通过对话指定目标。只说“换一个底座”时追问目标，明确指定后通过 changes.runtime 提案。自动模式直接应用，智能确认和逐步确认模式待批准。切换时重置原底座专用压缩参数，保留兼容模型，清空不兼容的入口执行模型。关联的模型及执行设置与底座一起确认或撤销。不得修改创建助手、全局默认值或单个成员的底座。
- 主智能体仍用草稿顶层 skillVersionIds 和 mcpConnectionIds。execution.members 中的各成员可分别带同名数组。每种上限 32，引用各自可用的资源版本。手动配置与智能体返回的修改都使用版本 UUID。知识库使用含 id 和 revision 的固定引用。对话修改同一成员时省略该数组保留已有挂载，显式空数组清除。新成员默认不挂载。智能确认或逐步确认下先确认再应用，确认不授予任何资源访问权。保存后以 definition.members 中对应成员的绑定为准。

## 操场调试的回执

POST /agent-runs 返回 accepted、sessionId、receipt、run。receipt.studio.requestKey 必须匹配提交键。支持回执的官方托管会话在 receipt 返回本次 user.message 的 inputEventSeq（十进制字符串），如有事件 ID 同时返回 inputEventId。运行记录在有可靠输入事件时返回同名字段。只有相同会话、相同应用版本、输入事件序号和可用的事件 ID 都匹配，且只命中一个运行时才能归属。当 run 为 null 时，可按 sessionId 只读查询应用运行列表。没有回执的旧服务保留未确认状态。

正例为请求 K 在会话 S 收到事件 7，只有同一应用版本中输入事件为 7 的运行可被选中。反例包括同一会话其他客户端的运行、只有时间或顺序相近、缺少回执、同序号但不同事件 ID、多个候选。不得按最新一条、输入文本相同或唯一新增候选自动认领。

## 执行方式、团队和进度

操场 POST /agent-applications 接受可选的 execution，首页会话的 edit 和 save 命令使用 draft.execution。两者遵循 [创建字段](../schemas/agent-builder.v1.schema.json) 的取值范围。首页提案只能用 [模型提案合同](../schemas/agent-builder-plan.v1.schema.json) 允许的字段，模型连接使用部署 UUID。命令的 mode 控制草稿变更确认，execution.mode 控制保存后的运行方式。

- mode 可选 react 或 plan。collaboration 可选 single、supervisor、teams。single 只含主智能体，members 和 leader 均为空。
- supervisor 在同一应用中由 main 负责分派与汇总，leader 固定为空字符串。members 是最多 15 个子智能体的完整列表，兼容原有空列表。每项包含稳定的 id、名称 name、职责 role 和 deploymentId。已有成员保留部署 ID。仅执行时隔离模式下，新成员未选模型时填空字符串，保存时解析当前用户的默认模型。成员不继承主智能体的技能、MCP 或记忆，不能相互委派。
- 首页保存时，负责人可直接委派给新成员。再次保存已有成员时，只有负责人、协作方式均未改变，且原授权包含该成员，才保留委派授权。创建助手不可通过修改草稿恢复已撤销的授权。
- AI Teams 使用 `collaboration: "teams"`，必须至少有一位额外成员。仅执行时隔离模式下所有底座均由 main 通过自身模型规划和分派，leader 为空字符串，成员使用各自固定的执行模型。旧模板保存时使用 multi 与 supervisor 组合。兼容读取旧团队时，非空 leader 必须对应成员 id。更换负责人不自动转移旧的委派授权。
- 操场的 execution.resources 支持 skill、mcp 和 memory。首页草稿沿用 skillVersionIds、mcpConnectionIds、memoryResourceIds。两个入口都将资源和模型固定到版本成员。合并时冲突的引用不得覆盖。统一执行模式下各成员的模型在创建修订时独立固定。
- 读回和 PATCH /agent-applications/{id}/draft 使用 [版本策略](../schemas/agent-definition.v1.schema.json) 的 execution，已拆出的成员、资源和委派以 definition.members 为准，不能又在策略里提交第二份。PATCH 使用 If-Match。旧修订没有 execution 时按原定义读取。
- 数值为空串表示继承默认值。maxIterations 默认 8，timeoutSeconds 默认 120，steps 默认 20，replans 默认 3，parallelism 默认 4，rounds 默认 3。零预算或零次调整不会被替换为默认值。showProgress 面向当前用户，shareProgress 面向授权成员。
- 历史 Managed 会话只有固定配置启用计划并允许面向用户展示，且官方根执行器返回完整成功的 studio_plan 回执时，tool.operation.succeeded 的 payload.studioProgress 才会包含 kind、visible、revision、completed、total。其值来自真实执行回执。代入其他工具、子调用、越界计数、失败、截断或无法解析的结果不产生进度。没有回执时不从成员配置推断执行顺序。
- 历史 Managed 会话的[模型快照](../schemas/model-pin.v1.schema.json) 的 studioExecution 限定在入口成员，应与固定成员键和授权列表一起校验。运行插件不支持时阻止编译。草稿保存不授予外部写权限。未知结果须核实原请求，禁止自动重发。

## 个人默认模型与手动编辑

- 空闲时向会话路径一次 POST 提交 `dispatch`、当前 `revision` 和 `enqueue`，幂等键为 `qb-` 加新消息 UUID。`enqueue` 遵循队列合同，版本 0 只允许 start，后续只允许 message。服务端在同一事务中保存会话、消息及执行记录，提交事务后才开始推送。已有队首、执行中、待确认或版本冲突时不得插队或覆盖。同一执行键按整个请求核对回执，断流只核对或订阅。忙时继续用 /queue 追加，已有队首仍以不含 enqueue 的 dispatch 领取。
- GET /agent-builder/sessions 的[查询参数](../schemas/agent-builder.v1.schema.json#/$defs/sessionIndexQuery)仅限 queuePage（1 到 100000，默认 1）、queuePageSize（12、24、48，默认 12）和 includeHistory（仅接受小写 true 或 false，默认 true）。queuedSessions 按最后入队时间倒序、会话标识升序分页，queueHasNext 表明是否有下一页。分页值非法返回 400 INVALID_PAGE_CURSOR。
- 会话索引以 persistentQueue 标记服务端队列能力，queuedSessions 只列出本人当前空间仍有排队任务的会话。POST /agent-builder/sessions/{id}/queue 遵循 [queueCommand 定义](../schemas/agent-builder.v1.schema.json) 和[队列正反例](../fixtures/agent-builder-queue.json)，接收 start 或 message 的输入及本轮文件，去掉 revision 和 draft，Idempotency-Key 为客户端生成的 UUID。服务端按该会话入队顺序保存，最多 20 条含执行中的消息。相同键及内容重复入队只返回原标识。移除使用 action=remove 及原键，明确失败后重试使用 action=retry、previous 原标识及新的键。
- 恢复会话有 runningKey 时，POST /agent-builder/sessions/{id}，带 Accept: text/event-stream 和 [follow 请求](../schemas/agent-builder.v1.schema.json)，正文仅含 action=follow、runningKey 和 waitMs（1 至 100000 毫秒）。此操作只读，无需 Idempotency-Key。仅订阅当前租户、空间、用户和会话的原请求，不领取队首或重新调用智能体。原请求已结束时直接返回当前快照。成功只发送一帧 done，session 与 GET 快照同形。到期仍在执行时返回 409 BUILDER_DELIVERY_RESULT_UNKNOWN。断线或无法核对时保留原键，不自动重发。
- GET /agent-builder/sessions/{id} 同时返回已提交的草稿和 queue 快照。items 只含消息标识、输入、附件名和状态。首次生成前 revision 为 0。runningKey 非空时只读等待。POST 原会话路径以 action=dispatch、最新 revision、非首轮可选 draft 和 qb- 加原消息标识的幂等键领取队首，沿用原流式回执。正文和附件只能由服务端取回。待确认时等待批准或拒绝。失败暂停，结果未知时禁止自动重发。成功或移除后清理队列正文，已消费的键不能重新入队。同键同内容再次派发返回原回执，内容变化返回 IDEMPOTENCY_CONFLICT。

- GET /model-default 返回当前租户、工作空间和用户的 deploymentId（未设置或已不可用时为 null）与 models（可用聊天部署的 id、name、model）。PUT /model-default 使用[个人模型合同](../schemas/model-default.v1.schema.json)，返回同样的结果。选择有效部署或显式传 null 清除。见[正反例](../fixtures/model-default.json)。拒绝代他人设置、跨空间、禁用、凭据无效和不支持聊天的部署。不可用时不展示旧部署信息。
- GET /agent-builder/sessions 的 defaultDeploymentId 优先使用个人默认值，未设置有效默认值时沿用既有平台配置或唯一可用模型规则。start 显式指定的 builderDeploymentId 控制助手，新草稿优先使用个人默认部署。变更默认值不修改既有会话、手选模型或已保存应用。
- 手动编辑通过 edit 合并连续输入并串行同步，使用已有 revision 和 Idempotency-Key。只更新当前会话。发送时必须使用最新草稿，可在 message 中附带尚未同步的编辑。收到变更后应用到本轮最新草稿。edit 不发起模型请求，也不保存应用。迟到的响应不能覆盖新输入，版本冲突或未知结果不得自动重放。

## 创建助手和 AgentScope 的模型协议

首页内置创建助手的 Chat Completions 响应必须明确结束。正文要求 `finish_reason=stop`，工具请求要求 `finish_reason=tool_calls`，流式响应还必须收到 `[DONE]`。中断、截断或提案未通过 JSON 和合同校验时，不合并草稿，不自动重发。仅咨询时同样要求返回 `reply` 和空对象 `changes`。

[模型快照](../schemas/model-pin.v1.schema.json) 只从已授权的固定部署、厂商和凭据版本生成。优先使用部署的聊天适配器，未配置时使用厂商协议。旧版 Chat Completions 快照保持原格式。平台凭据快照支持以下取值，见[正反例](../fixtures/model-pin.json)。

- `protocol=openai-responses` 的 `baseUrl` 是最终请求地址。使用继承地址或模型基础地址时，平台补一次 `/responses`。完整地址按已授权配置发送。
- `protocol=openai-chat-full` 的 `baseUrl` 也是最终请求地址，使用 Chat Completions 请求体。
- `protocol=anthropic` 使用 [Messages](https://platform.claude.com/docs/en/api/messages/create)。继承或覆盖基础地址时追加 `/messages`，完整地址保持原样。只有 AgentScope 可用。使用固定版本凭据发送单个 `x-api-key` 和 `anthropic-version`。流必须以 `message_stop` 完成，结束前不交付工具调用。缺失用量保持未知。
- 三种协议均要求 `credentialRef=platform-version`，平台在签发凭据时再核对协议、模型和地址。数据面禁止拼接第二段路径、自动重试和跨协议回退。聊天输入、模型回复和工具结果不能覆盖请求地址。

## 应用执行模型

首页和操场为主智能体和各成员选择执行模型。主智能体负责规划、选人、工具选择和汇总。保存时未选的字段使用当前用户在当前工作空间的默认模型，若缺少默认模型则要求补选。已停用的 `execution.modelRoles` 仅兼容旧版本输入。

运行网关通过[执行策略清单](../schemas/model-roles.v1.schema.json)读取入口和执行约束，模型按成员固定。三套底座通过[原生协作](../../docs/changes/2026-12-26-native-teams.md)交接任务，模型请求经过同一个模型网关。

## 操场编排创建与调试

操场使用 `POST /api/agent-applications`，请求头带 `Idempotency-Key`。新建时可提交 `{name, goal?, definition}`，其中 definition 与草稿 PATCH 的可编辑定义一致。成员、委派、模型和资源在同一修订保存。旧版扁平请求仍可用，两种格式不能混传。服务端校验成员和资源归属，不接受浏览器提交的模型快照。

`POST /api/agent-runs` 在统一执行模式的应用中按当前草稿调试。响应的 `applicationVersionId` 表示本次实际接受的版本。已发布入口按当前发布指针，授权体验按授权所固定的版本。运行中不会替换配置。仅执行时隔离网关接受平台在原会话上提交的 `POST /api/v1/chats/{chatId}/configuration`，参数仅含 `previousAgentId` 和 `agentId`，必须是同一主体的已注册配置。工具权限和底座状态在切换后重新校验。

## 工作空间只读工具

首页创建助手的根成员通过执行网关发起只读目录查询。网关用服务凭据访问 `POST /internal/agent-models/{fingerprint}/workspace-tools`，传入认证会话的租户、空间和用户。平台按模型快照核对身份。请求见[契约](../schemas/workspace-tools.v1.schema.json)和[样例](../fixtures/workspace-tools.json)。

模型只可指定 `query`（名称关键词，最多 100 字符）和 `page`（从 1 开始）。返回 `total`、`page`、`pageSize`、`items`，每页 12 项。查询不会创建、发布、授权或自动绑定任何资源。

| 目录工具 | 可见范围 | 返回的挂载信息 |
| --- | --- | --- |
| `studio_list_skills` | 当前用户在空间内可见的 Skills | 可用版本的 `skillVersionId` |
| `studio_list_mcp` | 当前用户在空间内可见的 MCP 连接 | 可用版本的 `mcpConnectionId` |
| `studio_list_cards` | 空间已发布卡片，含本人卡片也只取发布版本 | `name`、`category`、`cardId`，选定后用于 `a2uiCardIds` |
| `studio_list_knowledge` | 当前租户的共享库和当前空间的空间库 | 最新名称 `name`、库 `id` 和用于 `knowledgeBindings` 的字符串 `revision` |
| `studio_list_prompts` | 空间提示词模板 | 名称和状态 |
| `studio_list_models` | 可用对话模型 | `deploymentId` 和兼容底座 |

卡片和知识库目录不返回卡片源文件、示例数据、知识文档和连接凭证。助手可依据任务提出挂载建议。未找到时建议创建对应资源，权限不足和查询失败不代表目录为空。普通应用和其他创建助手不声明这些工具。调用、返回及失败按真实 `seq` 进入 `agentSteps`，浏览器不接收工具参数、原始结果或模型私有推理。

## 会话和观测

首页索引传 includeHistory=false 时保留空 items，跳过旧版摘要查询。会话索引、历史和 Debug 接口都只接受各自列出的查询参数。解码后参数名重复返回 400 DUPLICATE_QUERY_PARAMETER，即使两次值相同也拒绝。未知参数、includeHistory 留空或取值非法返回 400 INVALID_QUERY。见[查询正反例](../fixtures/agent-builder-queries.json)。

- GET /agent-builder/sessions/history?page=1&pageSize=12 只读本人的当前空间会话。[历史查询](../schemas/agent-builder.v1.schema.json#/$defs/historyQuery)仅支持 page（1 到 100000，默认 1）和 pageSize（12、24、48，默认 12）。分页值非法返回 400 INVALID_PAGINATION。按 updatedAt 和 id 倒序，返回 page、pageSize、total 和 items。每项为 id、name、updatedAt、revision、mode。列表不读取底座或草稿正文。恢复仍用 GET /agent-builder/sessions/{id}。
- GET /agent-builder/sessions/{id}/debug [不接受查询参数](../schemas/agent-builder.v1.schema.json#/$defs/debugQuery)。/observability/debug?session={id}&builder=1 中的参数仅用于页面定位。接口返回当前账号的 id、turns，每轮包括 input、reply、runId、runtimeSessionId、traceId、agentSteps、records、summary、state。不返回草稿、内部绑定、排队指令、工具入参或附件。Debug 总列表以 studio-internal-builder-v2 区分首页来源，应用和广场的历史范围不变。
- GET /agent-builder/sessions/{id}/debug/steps?runId={uuid} 用于补充只有根节点的旧链路。[单轮查询](../schemas/agent-builder.v1.schema.json#/$defs/debugStepsQuery)只接受一个必填的 runId。服务端按当前租户、空间、账号和会话匹配唯一轮次，返回 id、runId、traceId 和有序的 agentSteps，不读取整场会话或返回问答正文。目标轮次没有步骤时返回空数组。未找到、无权读取或轮次不唯一均返回 404。前端核对三个标识，失败时不回退读取整场 Debug。
- 新运行通过现有观测出口发送会话和运行标识、链路及允许采集的脱敏问答，沿用空间的正文策略和评测采样权限。旧记录可查看已保存的步骤，不反推未采集内容。

## 其他内置助手的会话绑定

卡片和 Skill 请求使用 conversationId，评测生成请求使用 conversation_id。提供会话标识时，每次消息使用新的请求键，重放同一请求仍按原键查回执。会话标识是业务 UUID，不能指定网关 chat 或底座 Session。旧客户端省略标识时仍为一次性请求。

服务端按当前主体、空间、助手角色和业务会话绑定一个底座会话，固定模型部署。新建会话或切换模型时切换业务 UUID。生成与扩写复用同一向导会话。裁判按任务和候选、基线分别绑定。并发首发冲突返回 409 BUILDER_OPERATION_IN_PROGRESS，已绑定会话的部署不匹配返回 409 BUILDER_DEFINITION_MISMATCH。未确认结果不得重发或自动改用另一个会话。续聊仍通过已有 WebSocket submit 接口提交，文件授权和运行标识按轮核验。
