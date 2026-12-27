# Agent 操场与广场历史会话

## 个人调试

应用详情和保存结果可返回 `draft.versionId`。例如 `{"revision":2,"versionId":"ffffffff-ffff-4fff-8fff-ffffffffffff"}` 是草稿中的部分字段。调试时仅在应用 ID 和已保存修订均匹配时复用它作为 `applicationVersionId`，不额外调用 `/compile`。旧响应缺少该值时按预期修订编译。服务端仍核对版本、访问范围和会话归属。广场仅使用部署指定的正式版。

`GET /api/agent-applications/{applicationId}/sessions?page=1&pageSize=12` 按会话创建时间倒序分页，同一时间按会话 ID 倒序。每页默认 12 条，工作台可选 12、24、48，接口接受 1 到 100。访问范围限当前租户、当前空间、本人和当前应用，必须有服务端记录的个人调试来源。发布渠道和无法确认来源的旧记录不参与分页。

`GET /api/agent-debug/sessions?page=1&pageSize=12` 沿用相同的分页及个人调试范围，覆盖当前空间内本人发起的会话。列表项另外返回 `agentId`。普通应用使用 UUID。首页创建助手固定使用 `studio-internal-builder-v2`，只读项返回 `canDelete=false` 和 `deleteBlockedReason=BUILDER_SESSION_READ_ONLY`。标题先过滤敏感内容再截为最多 60 个 Unicode 字符，空标题使用“新建 Agent”。工作台可在当前页按会话标题或标识筛选，按 Trace ID 或 Session ID 直接定位时使用[观测与 Debug 定位接口](observability-access.md)。

## Agent 广场

广场使用同一组应用接口，列表、详情和删除都要传入服务端返回的 `deploymentId`。

| 操作 | 请求 |
|---|---|
| 分页 | `GET /api/agent-applications/{applicationId}/sessions?page=1&pageSize=12&deploymentId={deploymentId}` |
| 详情 | `GET /api/agent-applications/{applicationId}/runs?sessionId={sessionId}&deploymentId={deploymentId}` |
| 删除 | `DELETE /api/agent-applications/{applicationId}/sessions/{sessionId}?deploymentId={deploymentId}` |
| 当前正式版文件能力 | `GET /api/agent-deployments/{deploymentId}/agent-session-files` |
| 发送 | `POST /api/agent-deployments/{deploymentId}/runs` |

发布渠道按当前用户、租户、空间、应用、部署对应的正式版本及配置修订校验。启用三类模型的新版发布后，同一用户在同一部署的历史会话可继续使用，服务端核对历史发布记录与应用修订。未启用模型分工时保留按当前版本筛选的逻辑。H5、开放接口、个人调试和没有明确广场来源的历史会话不进入该列表。广场发送需要工作台登录、写请求的来源校验和 `Idempotency-Key`。请求体包含 `input`，可选 `sessionId`、`attachments`、`fileAccess`，不接受 `scriptMode`。

文件能力接口按实际正式版配置判断，返回 `{"enabled":true,"scriptFiles":false}` 等结果。只有 `enabled` 为真才可发送附件，`scriptFiles` 表示文件通道是否支持脚本格式。未登录返回 401，部署不存在或不可见返回 404。在 `execution` 模式下，三种底座的单成员、团队和计划任务均通过执行网关使用附件。文件服务未启用时，携带附件返回 409 `SESSION_FILES_DISABLED`。工作台的全局文件能力无法代替本接口。

## 通用返回与删除

历史侧栏只访问 `/sessions`。数据库分页读取归属、版本和加密摘要，缺摘要也不会触发后台遍历。明细入口 `GET /api/agent-applications/{applicationId}/runs` 未指定会话时只返回最近一个可见调试会话的运行，原先默认读取十个会话的行为已取消。要打开更早的对话，先从分页结果选择 `sessionId`。仅提供 Run ID 时，先定位会话并复核应用和渠道归属。

响应格式见 [agent-debug-sessions.v1](../schemas/agent-debug-sessions.v1.schema.json)。标题取首轮可用的输入摘要，时间为 UTC。最后一次根运行提供 `lastRunId`。对应的 `traceId` 与观测导出使用同一标识，不代表观测服务已经完成写入。未采集到可靠证据时返回 `null`。个人调试详情使用 `GET /api/agent-applications/{applicationId}/runs?sessionId={sessionId}`，不受最近十条限制。

`DELETE /api/agent-applications/{applicationId}/sessions/{sessionId}` 成功返回 `{"deleted":true,"sessionId":"…"}`。软删除后无法查看或继续该调试会话。保留运行证据、文件和审计记录，不终止执行环境。会话不存在、已删除或不属于当前范围时返回 404。运行中返回 409 `SESSION_ACTIVE`，无法确定执行结果或删除前发生并发变更时返回 409 `SESSION_STATE_UNKNOWN`。服务端在删除时重新检查状态。

## 对话正文与步骤

工作台按当前运行读取 `GET /api/agent-runs/{runId}/events?sessionId={sessionId}&after={cursor}`。有持久序号的公开正文和工具操作依 `eventSequence` 排序。若模型调用工具前有可核实的正文，平台可将其投影为 `model.call.completed` 的 `payload.studioReply`。执行记录只在收到实际事件后展示。底座直接执行工具时，页面不生成开场回复。

原生服务可为正在运行的主回复返回可选的 `replyPreview` 对象，字段为 `runId`、`replyId`、`eventId` 和 `text`。每次返回当前文本快照，覆盖前一快照。它不参与游标推进，终态以后使用持久消息。不得把思考内容、子任务输出或工具参数拼成回复。无预览能力的底座仍可通过持久事件和最终回复完成展示。

## 调试消息受理

工作台可以在 `POST /api/agent-runs` 和 `POST /api/agent-deployments/{deploymentId}/runs` 发送 `Prefer: respond-async`。平台在底座确认接收且回执已持久化后返回 HTTP 202 和 `Preference-Applied: respond-async`，不等待运行记录生成。响应示意为 `{"accepted":true,"sessionId":"…","receipt":{"studio":{"requestKey":"k1"},"inputEventSeq":"5","inputEventId":"…"},"run":null}`。未指定时保留原有的即时运行匹配行为。

客户端先核对原请求键及会话，再按应用和会话查询运行。只有会话、配置版本、输入事件序号和事件 ID 唯一匹配时才能展示对应运行。若另一条运行的输入序号为 6，即使输入内容相同，也不能关联到序号 5 的请求。未能确认时只读核对，禁止自动重发。接收成功不代表已经执行。

工作台原生会话采用底座回执中的正整数 `inputEventSeq` 作为本次入站依据，`beforeSequence` 为该序号减一，不再预读整段历史。缺失或无效的序号不能推断为最近一轮，也不会自动重发。普通消息先持久化幂等占位，然后一次写入完整回执。涉及知识库回调时仍先写回调核验信息。

隔离网关的 `execution` 与 `required` 会话使用同一入站规则。网关在保存用户消息和运行开始事件后返回用户消息的序号。平台继续核对引擎、会话和投递键。网关目录可返回进程级 `registrationEpoch`，每次启动生成新的 UUID。仅在当前目录世代、所有者、引擎和冻结定义摘要全部匹配时，平台可以跳过重复查询注册信息。新建会话仍由网关核对世代、冻结绑定与权限。旧网关未返回世代时仍需核对注册。

在浏览器的 Timing 面板可以看到 `Server-Timing`。各阶段按顺序统计，单位为毫秒。AUTH 包括请求身份校验，VALIDATE 为应用或部署校验，CREATE 或 RESUME 为新建或续用会话，CLAIM 为幂等登记，CURSOR 为读取游标，CONTEXT 为准备上下文，SAVE 为派发前必要的写入，DISPATCH 为向底座提交，ACK 为确认并保存回执。同步匹配客户端另有 MATCH。数据库计时包含在这些阶段中。

## 广场使用已发布的版本

在 `execution` 模式下，调试、广场和外部请求统一走执行网关。旧服务的会话标识不能用于网关派发。若无法沿用会话，请新建会话，不能把历史消息作为新请求自动重发。

### 旧版控制面协议（仅供历史排查）

发布时注册智能体并记录回执。广场第一次发送使用同一租户、空间、用户和发布版本的注册信息。平台把原生智能体 ID、注册键和定义版本交给控制面 `POST /api/v1/chats/registered`，与创建会话一起校验。控制面确认目录归属、访问权限、启用状态、托管绑定及定义版本，用同一行的版本创建独立会话，在响应顶层返回 `definitionVersion`。会话后续消息直接发到已有 Chat。前端不得指定底座 ID 或版本。

- 注册键及版本相符时，首发无需预读原生定义或重新注册。续聊无需读取发布回执。
- 版本不符、授权撤销、绑定变化或缺少版本确认时不发送消息，不重试创建。旧回执缺少可核对字段时保留原校验路径。带记忆投影的配置仍需核对投影。

## 工作台快速提交与按需读取

调试和广场发送可使用 `Prefer: respond-async, wait=0`。平台持久登记会话归属和本次投递摘要后返回 202，例如 `{"state":"submitting","sessionId":"…","requestKey":"…","applicationVersionId":"…","run":null}`。这只表示提交中。消息正文和附件授权不会额外写入队列表。底座确认入站后才返回 `accepted:true` 和原有输入事件回执。普通 `respond-async` 和同步客户端保持原约定。

按 `GET /api/agent-sessions/{sessionId}/submission?requestKey={原幂等键}` 查询本次结果。广场必须追加原 `deploymentId`。只允许同一用户、租户、空间和来源读取，删除、跨渠道、非当前部署不可读。查询可返回提交中或已确认的回执。派发前明确拒绝时返回失败原因。超时、断线或进程退出无法确认时仅允许查证，禁止自动重发。没有真实入站序号时不显示已接收或伪造运行 ID。

Web 调试与广场拿到回执但仍未匹配到运行时，可在轮询结束或用户核对时追加 `checkStart=true`。只有此时才会额外读取托管 AgentScope 的持久事件。平台用回执中的输入序号和事件 ID 核对同一会话连续的入站、运行中、错误、停止四条根事件。仅当没有运行标识且终态与错误相符时，返回 [failedBeforeStart](../schemas/agent-debug-sessions.v1.schema.json#/$defs/failedBeforeStart)。此时 `accepted:true` 表示消息已被接收，`state:failed_before_start` 表示本轮在创建运行前失败，`run` 仍为 null。客户端校验会话、应用版本、请求键和原回执匹配后结束等待，沿用统一错误提示，不自动重发。证据缺失或冲突时保留普通回执，禁止根据消息内容或时间推断归属。

历史列表使用数据库分页和已存摘要，不逐条查询底座。旧记录 `summaryPending:true` 表示尚无可确认的完整摘要。需要复制或删除时可按需读取 `GET /api/agent-applications/{app}/sessions/{sessionId}`，广场同样追加 deploymentId，返回单条会话摘要。运行的 `hasActions` 表示有可展开的工具、委派或确认记录。普通对话无需加载动作详情，回看历史不播放打字动画。

## 运行中的精简响应

调用方已有同一用户、会话和运行的运行中快照时，可对 `GET /api/agent-runs/{runId}/events?after={cursor}&sessionId={sessionId}` 发送 `Prefer: return=minimal`。服务端再次确认权限、来源、部署和应用。隔离网关核对上次扫描的末条事件序号和摘要，原生 AgentScope 服务核对根模型请求事件。若底座未新增持久事件，返回 HTTP 200，例如

```json
{"unchanged":true,"sessionId":"…","runId":"…","nextCursor":"4","items":[]}
```

此时可附带最新 `replyPreview`，省略 `run`。客户端只复用同一会话、运行、游标的快照。服务器只暂存校验信息，不保存这段临时正文。权限变化时收到 `replyAllowed:false` 必须清空预览。

工作台在 `Prefer: return=minimal` 之外可发送 `X-Studio-Delta-Page: 1`。个人调试或已授权的广场会话中，若验证过的上次游标之后只有同一运行的连续公开正文增量，平台可以只返回 `{"deltaOnly":true,"sessionId":"…","runId":"…","nextCursor":"13","items":[…]}`。客户端保留同一运行的快照，只推进最后序号。缺少前一页、身份不符、断序、空列表或混入工具及终态时拒收该格式。

其他新增事件、缓存过期、重启或不支持精简响应时，服务端按原协议返回运行和事件。客户端如发现错配应丢弃该响应并从零游标重新读取，不得重新发送输入。

工作台首次提交收到且持久化底座回执后，平台在后台保存最多 60 个 Unicode 码点的加密标题，无需浏览器继续轮询。此时仍可能返回 `summaryPending:true`，Trace ID、Run ID 为空，删除不可用。后续使用已授权的运行事件完善摘要。摘要写入失败不影响已接收的消息，下一次读取该会话时可重建。仅浏览历史列表不会触发重建。
