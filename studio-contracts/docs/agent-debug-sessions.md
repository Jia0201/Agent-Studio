# Agent 操场与广场历史会话

## 个人调试

`GET /api/agent-applications/{applicationId}/sessions?page=1&pageSize=10` 按会话创建时间倒序分页，同一时间按会话 ID 倒序。每页 1 到 20 条。访问范围限当前租户、当前空间、本人和当前应用，必须有服务端记录的个人调试来源。发布渠道和无法确认来源的旧记录不参与分页。

`GET /api/agent-debug/sessions?page=1&pageSize=10` 沿用相同的分页及个人调试范围，覆盖当前空间内本人发起的会话。列表项另外返回 `agentId`。工作台可在当前页按会话标题或标识筛选，按 Trace ID 或 Session ID 直接定位时使用[观测与 Debug 定位接口](observability-access.md)。

## Agent 广场

广场使用同一组应用接口，列表、详情和删除都要传入服务端返回的 `deploymentId`。

| 操作 | 请求 |
|---|---|
| 分页 | `GET /api/agent-applications/{applicationId}/sessions?page=1&pageSize=10&deploymentId={deploymentId}` |
| 详情 | `GET /api/agent-applications/{applicationId}/runs?sessionId={sessionId}&deploymentId={deploymentId}` |
| 删除 | `DELETE /api/agent-applications/{applicationId}/sessions/{sessionId}?deploymentId={deploymentId}` |
| 当前正式版文件能力 | `GET /api/agent-deployments/{deploymentId}/agent-session-files` |
| 发送 | `POST /api/agent-deployments/{deploymentId}/runs` |

发布渠道按当前用户、租户、空间、应用、部署对应的正式版本及配置修订校验。切换版本后该部署只显示新版本的会话，旧会话保留。H5、开放接口、个人调试和没有明确广场来源的历史会话不进入该列表。广场发送需要工作台登录、写请求的来源校验和 `Idempotency-Key`。请求体包含 `input`，可选 `sessionId`、`attachments`、`fileAccess`，不接受 `scriptMode`。

文件能力接口按实际正式版配置判断，返回 `{"enabled":true,"scriptFiles":false}` 等结果。只有 `enabled` 为真才可发送附件，`scriptFiles` 表示文件通道是否支持脚本格式。未登录返回 401，部署不存在或不可见返回 404。当前部署走仅限个人调试授权文件的原生服务时，两项均为假。此时带非空附件的请求在创建会话前返回 422 `AGENTSCOPE_NATIVE_FILES_UNSUPPORTED`，没有文件的普通文本请求仍可用。工作台的全局文件能力无法代替本接口。

## 通用返回与删除

响应格式见 [agent-debug-sessions.v1](../schemas/agent-debug-sessions.v1.schema.json)。标题取首轮可用的输入摘要，时间为 UTC。最后一次根运行提供 `lastRunId`。对应的 `traceId` 与观测导出使用同一标识，不代表观测服务已经完成写入。未采集到可靠证据时返回 `null`。个人调试详情使用 `GET /api/agent-applications/{applicationId}/runs?sessionId={sessionId}`，不受最近十条限制。

`DELETE /api/agent-applications/{applicationId}/sessions/{sessionId}` 成功返回 `{"deleted":true,"sessionId":"…"}`。软删除后无法查看或继续该调试会话。保留运行证据、文件和审计记录，不终止执行环境。会话不存在、已删除或不属于当前范围时返回 404。运行中返回 409 `SESSION_ACTIVE`，无法确定执行结果或删除前发生并发变更时返回 409 `SESSION_STATE_UNKNOWN`。服务端在删除时重新检查状态。

## 对话正文与步骤

工作台按当前运行读取 `GET /api/agent-runs/{runId}/events?sessionId={sessionId}&after={cursor}`。有持久序号的公开正文和工具操作依 `eventSequence` 排序。若模型调用工具前有可核实的正文，平台可将其投影为 `model.call.completed` 的 `payload.studioReply`。执行记录只在收到实际事件后展示。底座直接执行工具时，页面不生成开场回复。

原生服务可为正在运行的主回复返回可选的 `replyPreview` 对象，字段为 `runId`、`replyId`、`eventId` 和 `text`。每次返回当前文本快照，覆盖前一快照。它不参与游标推进，终态以后使用持久消息。不得把思考内容、子任务输出或工具参数拼成回复。无预览能力的底座仍可通过持久事件和最终回复完成展示。
