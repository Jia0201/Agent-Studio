# 工作台工具确认

当运行状态为 `waiting_tool_confirmation` 时，运行详情、列表及事件响应的 run 可携带 toolConfirmations 列表。每张票的 id 为官方 approvalId，toolName 为实际调用名，expiresAt 为 UTC ISO 时间，canDecide 为当前可提交标记，可选 inputSha256 为输入摘要。当实际委派目标与固定修订成员匹配时，targetMemberName 是该成员名称。页面不得自行推导审批对象，不展示原始工具入参。缺少可核实的票据时只读刷新。

`POST /api/agent-runs/{runId}/tool-confirmations/{id}?sessionId={sessionId}` 使用原登录身份及写操作防护。请求仅允许 [单次同意或拒绝](../schemas/tool-decision.v1.schema.json)。幂等范围是当前身份、会话、运行和审批 ID。同一决定返回 202 和 accepted=true、confirmationId。不同决定、失效或过期返回 409。无权访问或找不到对应票据返回 403 或 404。超时、断线、投递中或投递结果未知时只查询官方事件，禁止自动补发。

受理表示决定已提交。执行状态和结果以同一运行的官方事件为准。拒绝工具不会自动取消整轮对话。此接口不授予新工具权限，不变更固定策略，不恢复已终止的进程。
