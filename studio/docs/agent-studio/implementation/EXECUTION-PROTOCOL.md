# G0 执行协议

## 创建与分发

1. API 校验 caller、workspace、owner、当前 grant，并 compile/复用不可变 application version。
2. 锁 agent_session；若 active_run_id 非空返回 409。
3. 同一事务写 run（queued、dispatch_revision=1、lease_epoch=0）、active_run_id 与 agent_outbox。
4. Outbox consumer 投递 `agent-runs`，队列只含 runId/dispatchRevision，不含密钥和正文。
5. Worker 条件 claim：匹配 queued/可接管状态和 revision，递增 lease_epoch，记录 holder/lease_until。
6. Runtime 用稳定 `runtimeExecutionKey=<run>:<dispatchRevision>` 登记；重复启动返回原 execution identity。

## 心跳、事件与终态

所有心跳、状态、记忆提交、检查点和新操作携带 lease epoch。旧 epoch 写入返回 409；迟到结果进入 reconciliation evidence。心跳只由实际 Runtime 发出，Worker 不因自身存活续租。

事件按 EVENT-CONTRACTS 提交。结束使用 terminal CAS，并仅在 `active_run_id` 仍匹配当前 run 时释放会话占位。

## 取消与接管

`cancel_requested` 仅表示控制面已记录意图。Runtime 停止本地循环后报告 cancelled；已提交上游请求若无取消能力，记录“本地停止等待/上游状态未知”，不能宣称远端取消。

租约过期先核对 runtime execution、operation ledger 和上游 request/task ID。只有安全边界才接管；同操作沿用 operation_id 和上游幂等键。`unknown` 写操作停止自动推进。

## 工具与业务副作用

执行前写 `prepared`，网络提交后写 `submitted` 与上游 ID，结果写 succeeded/failed/unknown。数据库事务不包围第三方网络调用。无上游幂等/查询能力的写工具不得自动重试。

## 检查点

检查点只能包含受控 JSON/JSONL 与资产引用，禁止 pickle/任意对象反序列化。`safe_boundary` 可恢复；`diagnostic_only` 仅排查。恢复必须核对 runtime/framework/schema/resource hash 和当前授权。

