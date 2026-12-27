# 手机对话的实时回复

智能体验新会话的 `sessionId` 使用执行网关返回的 `exec_` 加 32 位小写十六进制字符。已有 UUID 会话继续使用原标识。历史列表、详情、发送回执、事件、附件及预览窗口消息共用该标识。体验、首页、文件与运行标识的校验规则不变。

## 从发送回执订阅

独立 H5 使用原有消费端凭证和渠道路径。智能体验使用 `/api/mobile/experience-channel`，对话首页使用 `/api/mobile/channel`。工作台登录不能代替渠道凭证。[首页图标](experience-api.md#首页图标)沿用相同凭证，打开历史会话时按会话绑定的首页版本读取。

1. 通过 `POST /runs` 携带原幂等键投递一次。平台通过[执行网关](gateway-event-socket.md)提交，收到持久化回执后返回 202。响应含 `accepted`、`sessionId`、`presentation` 和 `run`。此时 `run` 只含 `id`、`sessionId`、`input`、`status: "queued"` 与 `lastSequence`。这里的 `lastSequence` 是本次输入前的序号，对应回执的 `studio.beforeSequence`，允许为 `"0"`。不代表已有回复。旧幂等回执缺少关联信息时，`run` 可为 null，H5 只核对一次会话。
2. 通过 `GET /sessions/{sessionId}/events?runId={runId}&after={cursor}` 携带 `Accept: text/event-stream` 订阅。新提交使用发送回执的游标。历史详情中 `lastSequence` 表示快照进度，未必含正文增量。打开尚在运行的历史时，从 0 恢复所选运行。普通 JSON 请求仅用于明确的查询，不能定时读取。
3. 平台核验凭证、来源、会话归属和绑定版本。用户、空间、登录预览和发布渠道的权限分别检查。执行网关连接和凭据只在服务端使用。禁止将原始帧、提示词、思考、工具参数、子任务或调试信息传给 H5。

若返回 503 且错误码为 `GRANTED_REGISTRATION_UNAVAILABLE`，平台尚未创建会话或提交消息。H5 恢复草稿和附件，提示稍后再试。网络中断、无明确拒绝原因的 5xx 和投递结果未知仍需使用原幂等键核对，不自动重发。

## SSE 帧

- `event: state` 的 data 是[运行状态](../schemas/experience-reply-delta.v1.schema.json#/$defs/state)，含 `sessionId`、`runId`、`nextCursor` 和渠道可见的 `run`。服务端在运行开始、等待确认、取消及终态时推送。首个运行状态可带正式附件。终态的 `result.text` 替换临时正文，关闭订阅。
- 智能体验的工作台预览与已授权公开访客均可接收 `event: delta`。data 是一条[公开正文增量](../schemas/experience-reply-delta.v1.schema.json)，`payload.reply_id` 标识回复，`payload.delta` 是本次片段。两种身份均仅能读取自身会话中当前轮主回复的正文。单独的对话首页仍只接收状态。
- 仅接收会话和运行均匹配的帧。用 `eventSequence` 或 `nextCursor` 递增去重，序号为十进制字符串，可跳过非公开事件。注释行仅保活。缺少运行标识返回 400 `RUN_ID_REQUIRED`，非法游标返回 400 `INVALID_CURSOR`，跨会话身份不允许订阅。
- 网关掉线时由共用客户端按最后消费序号重新订阅。H5 断开后最多续订三次，只请求已处理序号之后的事件。平台仅在从运行途中恢复时按需读取一次先前证据。鉴权失效立即停止，不自动重新提交消息。用户主动核对未知投递结果时复用原幂等键。

[共享正反例](../fixtures/experience-reply-delta-v1.json)覆盖大序号、非公开字段、错误类型和无效回复标识。
