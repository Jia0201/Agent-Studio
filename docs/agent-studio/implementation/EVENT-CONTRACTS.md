# G0 事件合同

Schema：`agent-event/0.1.0`，机器定义见 `packages/contracts/agent/schemas/agent-event.schema.json`。

## 信封

必需字段：`schemaVersion,eventId,eventType,runId,sourceId,sourceEventId,sourceSeq,occurredAt,payload,completeness`。平台提交后补 `eventSequence,receivedAt`。可选 `instanceId,spanId,parentSpanId,causalLinks,payloadAssetId`。

- `eventSequence` 是每 Run 连续提交序列，JSON 字符串；不得用事件主键、时间戳或 sourceSeq 替代。
- 去重键 `(sourceId,runId,sourceEventId)`；重复事件必须比较规范化 payload hash，不一致返回 409。
- payload 最大 64 KiB；大正文先归档资产并用引用。单批最多 100 条/1 MiB，二者先到为准。
- 接收事务内：锁 run → 去重 → 给新事件分配连续 sequence → 写事件/状态投影 → 推进游标 → 提交。提交后才 Redis notify。

## 事件族

`run.queued|started|cancel_requested|succeeded|failed|cancelled|timed_out|unknown`；`agent.instance.*`；`model.call.*`；`tool.operation.*`；`skill.loaded|executed`；`memory.queried|injected|written|rejected`；`context.snapshot.created|archive_failed`；`asset.archive.*`；`checkpoint.created`。

文本增量可在 SSE 通知层合并，但 `model.call.completed` 的最终正文/响应引用必须持久化。终态后的迟到非终态事件只作为观测证据，不能反转 Run；迟到 usage correction 可追加并带 correction 关系。

## ACK 与恢复

ACK 返回 `{accepted,duplicates,lastCommittedSequence}`。ACK 表示 MySQL 已提交，不只是进入内存。Runtime 可安全重发未 ACK 批次；SSE 从 `after`/Last-Event-ID 回查 MySQL。Redis 通知丢失不影响恢复。

`completeness`：`complete|partial|redacted|not_captured`。缺失数据不使用空对象伪装完整。

