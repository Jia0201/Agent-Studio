# G0 API 合同

合同版本：`agent-contract/0.1.0`。所有响应含 `requestId`；错误结构为 `{code,stage,retryable,safeMessage,details?}`，不得含密钥/完整授权头。

## Web 控制面

应用列表、创建、详情和草稿的完整首批字段见 [APPLICATION-API-CONTRACT.md](APPLICATION-API-CONTRACT.md)，机器 schema 统一位于 `packages/contracts/agent/applications.ts`。后续执行/资源/发布内部合同仍需补齐机器 schema，不能仅以路径表认定 G0 全量通过。

| 方法/路径 | 语义 |
|---|---|
| GET `/api/agent-applications` | 当前账户/空间列表，search/source/cursor/limit；不读取静态演示应用 |
| POST `/api/agent-applications` | 幂等创建草稿，不发起模型调用 |
| GET `/api/agent-applications/:id` | 读取 application 与 draft；跨所有者统一 404 |
| PATCH `/api/agent-applications/:id/draft` | `If-Match` revision，冲突 409 |
| POST `/api/agent-applications/:id/compile` | 校验权限/资源/模型后事务生成不可变 version 与投影 |
| POST `/api/agent-sessions/:id/runs` | `Idempotency-Key` 必填；事务占用会话、写 run+outbox，返回 202 |
| POST `/api/agent-runs/:id/cancel` | 仅请求取消；不能直接返回 cancelled |
| GET `/api/agent-runs/:id` | 真实投影、完整性和错误阶段 |
| GET `/api/agent-runs/:id/events?after=<sequence>` | 按 event_sequence 补读；sequence 为字符串 |
| GET `/api/agent-runs/:id/stream` | SSE `id=event_sequence`；支持 Last-Event-ID |
| GET `/api/agent-model-calls/:id/context` | 分层读取脱敏快照，需资源授权 |
| POST `/api/agent-resources` | 用途限定意图，不接受任意 MIME/category |
| POST `/api/agent-releases` / `/api/agent-deployments` | 固定版本/镜像/身份；发布与部署状态分开 |

## Runtime 内部 API

统一要求 mTLS 或轮换的内部 bearer 身份；令牌绑定 runtime、run、workspace、allowed actions、过期时间。

| 方法/路径 | 语义 |
|---|---|
| POST `/internal/agent-runs/:id/claim` | 条件领取并递增 epoch，返回冻结执行描述 |
| POST `/internal/agent-runs/:id/executions` | 原子登记 `runtimeExecutionKey`；同 dispatch revision 幂等 |
| GET `/internal/agent-runs/:id/snapshot` | 仅当前 epoch/身份获取冻结定义 |
| POST `/internal/agent-runs/:id/heartbeat` | 携带 epoch 续租；旧 epoch 返回 409 |
| POST `/internal/agent-runs/:id/events:batch` | 先校验 scope/epoch/schema，再事务分配连续 sequence，提交后 ACK |
| POST `/internal/agent-runs/:id/finish` | terminal CAS；迟到观测不反转终态 |
| GET `/internal/agent-runs/:id/cancellation` | 查询 cancel_requested；是否能取消上游另报 |
| POST `/internal/agent-runs/:id/operations` | 登记副作用意图/提交/结果；同键异摘要 409 |
| GET `/internal/agent-resources/:id/content` | grant 限定读取；服务端解析真实 owner/session |
| POST `/internal/agent-assets/intents` / `:commit` | Agent 产物幂等归档，不能伪造旧 attempt |
| POST `/internal/agent-memory:query` / `:cas` | scope 权限过滤与 revision CAS |
| POST `/internal/agent-checkpoints` | 仅受控格式；声明 resumability |

## 幂等/CAS/分页

- 同幂等键同 request hash 返回原资源；不同 hash 返回 `409 IDEMPOTENCY_CONFLICT`。
- revision 不匹配返回 `409 REVISION_CONFLICT`，响应带当前 revision，不返回秘密正文。
- 列表使用稳定 cursor；事件 cursor 只用 `(runId,eventSequence)`。
- 内部网络超时不等于请求未执行；创建/操作先按幂等键查询，不盲重发。

## 外部 Agent 域

基础调用与增强上报分开。增强接口 `POST /api/external-agent-runs/:id/events:batch` 使用连接身份绑定 workspace/application；payload 的 owner/workspace 字段一律忽略或拒绝。claimed/verified 能力分别存储，未上报字段显示未提供。
