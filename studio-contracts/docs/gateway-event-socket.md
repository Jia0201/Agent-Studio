# 执行网关事件推送 v1

提交、回执、事件共用同一条 WebSocket，每条连接只允许一个首帧命令。独立内部监听沿用运行网关主机及数据面身份，端口由两端的 `STUDIO_AGENT_EVENT_WS_PORT` 指定，默认 18208。网关通过 `STUDIO_AGENT_EVENT_WS_LIMIT` 限制并发连接，默认 512。HTTPS 对应 WSS，TLS 在内部代理终止。禁止把端口暴露给浏览器或外部客户。

- 唯一入口为 `GET /internal/isolated/api/turns/ws`，WebSocket 13。只接受已有的内部数据凭据、命名空间和会话所有者。请求头由平台生成，凭据不得放入 URL。
- 提交首帧示例为 `{"op":"submit","chatId":"chat_abc","turn":{"message":"你好"}}`，握手同时校验控制面授权，执行原有版本锁定及文件、脚本限制。持久化成功后首个响应沿用[受理回执](../schemas/isolated-gateway.v1.schema.json#/$defs/accepted)，必须包含 inputEventSeq，随后自动从该序号前一位开始推送。
- 恢复首帧示例为 `{"op":"subscribe","sessionId":"exec_0123456789abcdef0123456789abcdef","after":"27"}`，只需内部读取权限。
- 服务端从严格大于 after 的已提交事件开始回放，然后依序推送实时事件。每个文本消息是一条运行时事件，例如 `{"seq":28,"id":"e28","type":"session.run_started","payload":{"run_id":"0fe5d011-cbf4-4c96-9e45-573e868c69c6"}}`。客户端按 seq 去重，掉线只按最后已消费的序号重订阅。禁止重新提交或切换到 HTTP 轮询。
- 拒绝负数或重复的 after、缺失或重复身份、浏览器来源、跨所有者订阅。客户端不得在该连接重复发送命令。慢消费者断开后按游标恢复。
- 对外 `POST /agent/chat_stream/{spaceId}/{applicationId}` 继续支持 SSE 和非流式 JSON。工作台通过已登录的 `GET /api/agent-runs/{runId}/stream?sessionId={sessionId}&inputEventSeq={inputEventSeq}&after=0` 接收 SSE。平台只发送各渠道允许的投影，网关原始帧不会直接透传。历史和显式恢复继续支持单次查询。

## 接入约定

平台业务使用 `ExecutionLinks.send` 或工作台提交方法取得回执，随后调用 `ExecutionLinks.followTurn(principal, sessionId, runId, beforeSequence)`，用 try-with-resources 关闭 `TurnStream`。对外接口在同一请求内使用 `PublishedExecution.Delivery.open` 接管推送，复用已绑定会话的 `followTurn`，避免重新读取配置和会话。授权消费使用已绑定的消费会话。初始游标为回执的 inputEventSeq 减一。首帧回执丢失时保留原幂等键核对，禁止自动重发。订阅超时后可用相同序号恢复。

工作台的 `agent.turn` 事件以序号为 SSE id，数据含 `run` 或 `item`，也可两者都有。重连使用 Last-Event-ID，仍从已核验的输入重建本轮状态。对外 SSE 的 `message.delta` 只含主回复的 reply_id 与 delta，按序追加。收到 `message.completed` 时用最终正文校正，禁止重复拼接。非流式 JSON 在内部消费同一事件源，只返回最终状态或待处理状态。取消、审批、历史查询、发布和注册属于独立操作。

## 受理与拒绝

首页创建助手的追问允许在 turn 内携带 `builderContext` 和匹配的 `expectedAgentId`。前者包含符合 agent-builder 草稿合同的 draft 与 history。已绑定的对话沿用原 chat，history 为空，仅迁移旧会话时携带最多六组 input、reply。只能由平台在确认所有者和草稿版本后提供，不能与应用版本、脚本授权或调试采集一起提交。执行端仅将其作为不可信数据提供给本轮首页助手的模型，不写入用户消息、注册文件、日志或恢复点。其他助手和普通应用拒绝此字段。

首帧遵守[命令合同](../schemas/gateway-turn.v1.schema.json)及[正反例](../fixtures/gateway-turn-v1.json)。游标、标识和消息必须使用字符串。两端均校验命令，网关再核对身份、归属和绑定。每条连接只接受一条命令。

只有确定未受理的请求才返回拒绝帧，例如 `{"accepted":false,"code":"SANDBOX_SESSION_BUSY"}`。平台把非法输入映射为 400，范围或文件权限拒绝映射为 403，会话忙、关闭或绑定冲突映射为 409，容量不足映射为 503。拒绝帧仅包含白名单错误码。已投递但未收到合法回执、收件结果未知或出现重复运行号时保留待核对状态，禁止重发。收到回执后，断线只按已消费游标退避重订阅。

## 超时和资源回收

两端在启动时从各自的 application.yaml 读取 `STUDIO_AGENT_EVENT_WS_` 前缀配置。网关使用 `HANDSHAKE_SECONDS`、`IDLE_SECONDS` 和 `SHUTDOWN_SECONDS`。平台用 `CONNECT_SECONDS`、`SEND_SECONDS`、`ACK_SECONDS`、`PING_SECONDS` 控制连接、发送、回执和保活，心跳间隔应小于网关读空闲时间。连接建立前失败可确认未提交，发送开始后的超时需核对。

待接管的连接受 `PENDING_LIMIT` 和 `PENDING_SECONDS` 限制。接管时立即移交所有权，过期或超出容量时关闭连接，消费方凭已持久化的游标订阅。恢复上限由 `RECONNECTS` 指定，首轮等待 `BACKOFF_MS` 毫秒，随后每次加倍。

## 授权体验的会话创建

`GET /api/v1/agents/{id}?registrationOnly=true` 仅用于隔离控制面。请求沿用租户、命名空间及所有者鉴权，按固定发布标识读取已有注册的标识、运行时、状态、注册代次与引用。不返回配置正文、模型参数或提示词。未命中时不得在发送链路编译或注册。默认查询行为保持不变。

`POST /api/v1/chats` 只在跨命名空间的授权注册模式下可选传 `creationKey`，格式为 64 位小写十六进制摘要。平台按体验、当前访问身份与首发幂等键构造，不接受浏览器指定此字段。网关先验证注册授权和运行时，再按所有者及创建键派生内部 chat ID。Session ID 仍由网关随机生成。已创建的键拒绝重复建会话，返回 409。调用方必须以已落库的绑定核对结果，禁止据此自动重发消息。未传键的入口不变。该字段不进入消息帧、模型、日志或浏览器。
