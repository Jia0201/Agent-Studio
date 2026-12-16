# Debug 证据与事件连接增量

平台只读取官方运行事实，没有另建 Run 状态机。页面仍由页面协作线程独占修改；此批不改变 UI，不宣称视觉验收。

## 接口

- `GET /api/agent-runs/{runId}`、`/{runId}/events?after=...`：`sessionId` 现在可选，另可用 `attemptId` 约束关联。
- `GET /api/agent-attempts/{attemptId}`、`/{attemptId}/events?after=...`：按真实 Attempt 定位，可带 `sessionId` 首次读取。
- 两类详情都返回 `{run: AgentRunView}`；两类事件接口都返回 `{items: AgentEvent[], nextCursor: string, run: AgentRunView}`。正式 TypeScript 类型为 `AgentRunDetailResponse`、`AgentRunEventsResponse`。现有 `/v2/sessions/{sessionId}/evidence` 继续返回 `{session, configuration, officialEvents, runtimeEvents}`，本批没有另建 Evidence 合同。
- 首次从已授权会话读取官方 `session.run_started` 后记录 run/attempt 到 session、开始事件 ID/序号的关联。保存于既有业务回执表，只存索引，不存或更新运行状态。
- 没有已采集关联的冷深链返回 `RUN_LOCATOR_NOT_CAPTURED`，不扫描所有会话猜测。关联歧义返回 `RUN_LOCATOR_AMBIGUOUS`。每次深链重新检查会话归属和官方事件，即使有人改写索引并重算摘要也不能伪造证据。
- 索引作用域包含租户、空间和用户；不借管理身份读取其他消费者的私有会话。体验预览另走原有受限预览证据接口，公开 H5 不能读取 Debug。

体验预览使用管理路径 `GET /api/studio/experiences/{experienceId}/preview/sessions/{sessionId}`，返回 `ExperiencePreviewSessionResponse={sessionId,presentation,runs:AgentRunView[]}`。仅管理路径的 runs 补齐上述 Debug 可选字段；消费令牌使用的 mobile 频道仍只返回原有精简 safeRun。完整事件继续读取同一管理路径下的 `/evidence`，没有新增管理预览 `/events` 投影。预览定位必须携带体验和会话，不用普通管理员的全局 Run 索引代替消费者身份。

重复读取已经确认的关联命中 4096 项缓存；未命中才读写索引。缓存与并发锁都有界，数据库事务不持有全局缓存锁。没有新增定时索引任务或全库后台轮询。

## 展示数据的语义

`AgentRunView` 可选增加 `attemptId`、`turnId`、`agentTaskId`、`dispatchGeneration`、`startSequence`、`startedAt`、`endedAt`、`durationMs`。`capture` 明确标记 Attempt、输入和实际起止时间是否采集。

新增官方补丁 0008 从当前轮次准入时捕获的 scope 记录 Attempt/Turn/派发代数，后续会话切换不能覆盖旧事件。没有 scope 时不生成替代 ID。当前尚未加载补丁的运行实例仍可能缺这些字段。

- 输入优先匹配真实 run/turn ID；老事件只使用明确相邻输入，不能沿用上轮输入或在多候选间猜测。
- 子 Agent 输出/终态不覆盖根运行结果。实际 member/call/parent 字段才进入投影，不用 replyId 伪造调用 ID。
- `agent.tool_use` 投影为 `tool.operation.arguments_ready`，表示参数已组装，不是假造工具开始时间。
- 实际 `occurred_at` 可采集时优先使用；只有落库 `createdAt` 时保留事件证据，但 `payload.capture.timing=recorded_only`，不得据此显示精确执行耗时。没有实际两端时间不生成 duration。
- 游标使用实际扫描序号，缺少展示时间的原始事件仍推进游标。原始证据保留，未发生的调用不补齐。

## SSE 权限

`/v2/sessions/{id}/events/stream` 接入 `Last-Event-ID`，与 `after` 取较大有效序号；格式错误返回 400。

登录账号打开的流在上游连接返回后再次鉴权，并在活动连接期间每 15 秒复核登录/空间身份。退出、撤销或鉴权失败时关闭上游及输出，包括上游空闲不发送事件的情况。普通页面无新增轮询；流结束后取消检查。内部配置令牌不查询账号表。

上游等待响应头限时 30 秒。连接断开不会取消官方执行、重新投递运行或透明重连。客户端可用实际游标重新连接。

## 验证与切换边界

实际 Cookie 登录、HTTP SSE、退出登录的受控测试证明空闲流约 15 秒关闭，整个过程只连接一次上游，没有取消或重放请求。Debug 使用 H2 与受控 HTTP 事件服务验证定位、权限、输入/子输出、时间/游标、缓存和并发。

官方 0008 隔离构建 25 项测试通过，证据位于 `studio-agent-java/verification/debug-correlation-build-20261102.json`。平台最终组合 85 项全部通过，其中 Debug 13 项、SSE 真实 HTTP 撤销 1 项；package 成功。报告位于 `studio-deploy/evidence/memory-media-debug-20261102/`。

随后管理预览补充只改变 2 个生产文件和 1 个测试文件；受影响的体验频道 12 项、授权执行 5 项、Debug 13 项共 30 项复验通过并再次 package。两批日志、源码指纹和 JAR 均独立保留，不把后改源码归到旧的 85 项日志。两个正式 TypeScript 响应合同的独立 `tsc --noEmit` 也已通过。

没有重启共享服务、修改真实历史运行或进行 Live/公网/浏览器验收。部署需先保留原制品并确认单实例切换；回退只换回原制品，保留已有配置、关联回执与官方证据，不删除数据，不启动旧平台。
