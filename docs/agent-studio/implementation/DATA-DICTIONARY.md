# G0 物理数据字典

合同版本：`agent-contract/0.1.0`。WP-01 首批物理映射已生成到 `packages/database/agent-schema.ts` 与 `0014_pale_thundra.sql`。2026-09-22 总集成人已将获准开发/测试库升级至0015，测试库重复迁移通过；应用真实MySQL集成3/3通过，生产未改。完整运行业务验收与首批迁移执行分开记录。

## 首批物理映射（WP-01）

| 合同 | Drizzle / SQL | 强制边界 |
|---|---|---|
| C1 不可变执行版本 | `agent_applications`、`agent_application_drafts`、`agent_application_versions`、`agent_member_versions`、`agent_model_bindings` | 应用版本号、内容 hash/编译器、成员 key、成员绑定 role 均有唯一约束；草稿与版本正文分表 |
| C3 产物幂等 | `agent_artifact_intents`、`agent_asset_links` | `workspace + owner + scope + producer operation + output key` 唯一；request hash 冲突由事务服务返回 409 |
| C4 可重放事件 | `agent_runs.next_event_sequence`、`agent_events.event_sequence/source_*` | `(run,event_sequence)` 与 `(source,run,source_event)` 双唯一；payload hash 用于重复内容一致性校验 |
| C5 接管与副作用 | `agent_runs`、`agent_runtime_executions`、`agent_operation_ledger`、`agent_outbox`、`agent_execution_identities` | dispatch revision、lease epoch、稳定 runtime execution key 与 `(run,operation)` 唯一 |
| 资源/归属基础 | `agent_resources`、`agent_resource_versions`、`agent_sessions` | 所有首批私有表显式保存 workspace/owner；跨 scope 关联由服务事务核对，不能信任请求体 owner |
| 应用创建幂等（0015） | `agent_application_creation_keys` | workspace+owner+key 唯一，存请求摘要与应用关联；创建、草稿和幂等记录同一事务 |

首批没有增加多态伪外键。`agent_asset_links.owner_type/owner_id`、`agent_artifact_intents.scope_type/scope_key` 必须由事务服务在同一锁顺序下校验；后续孤儿巡检不得把它们当作数据库已经自动保证。平台 Run 的 `application_version_id` 非空规则因外部 Run 例外而由创建事务按 `trigger_type` 强制。

首批尚未物理化 `agent_messages/instances/spans/model_calls/usage/context/memory/checkpoints/releases/deployments/external/test/evaluation` 等后续批次，状态为 NOT RUN；不得因数据字典已列名就宣称这些表已经存在。

## 通用规则

- UUID 为 `varchar(36)`；时间 UTC `timestamp(3)`；事件序列 `bigint unsigned`，JSON 中用十进制字符串。
- 每个 JSON 合同含 `schema_version`；频繁过滤、关联和唯一约束字段必须为普通列。
- 所有私有对象含 `workspace_id`；有个人归属的对象含 `owner_user_id`。服务端从认证上下文解析，不信任请求体 userId。
- 不修改旧 `runs/attempts/outbox_events/deployments` 语义；Agent 使用独立表。

## 应用与资源

| 表 | 必需字段 | 关键约束 |
|---|---|---|
| agent_applications | id, workspace_id, owner_user_id, name, source, goal, current_draft_revision, archived_at | idx(workspace,owner,updated) |
| agent_application_drafts | application_id, workspace_id, revision, schema_version, definition_json, updated_by | PK/unique(application_id)，CAS revision |
| agent_application_versions | id, application_id, workspace_id, version, definition_json, schema_version, content_hash, compiler_version, created_by | unique(application_id,version)，正文不可更新 |
| agent_member_versions | id, application_version_id, workspace_id, member_key, role, system_prompt, context_policy_json, memory_policy_json, execution_policy_json | unique(version,member_key) |
| agent_model_bindings | id, member_version_id, workspace_id, role, model_deployment_id, model_deployment_version, parameter_definition_version, settings_json, resolved_parameters_json, endpoint_contract_hash | 验证 run→version→member→binding |
| agent_resources / agent_resource_versions | 稳定资源、owner、type；版本 revision/hash/manifest/content_asset_id | unique(resource,revision)，只引用 ready asset |
| agent_member_resources | member_version_id, resource_version_id, workspace_id, settings_json | unique(member_version,resource_version) |
| agent_connections / versions / secrets | owner、kind、endpoint/config；版本；加密 secret | 明文不进版本 JSON；密钥轮换新 secret revision |

## 会话、运行与可靠执行

| 表 | 必需字段 | 关键约束 |
|---|---|---|
| agent_sessions | id, workspace_id, owner_user_id, application_id, business_session_id, active_run_id, revision, status | 锁行占用 active_run_id；结束时条件清除 |
| agent_messages | id, workspace_id, session_id, sequence, run_id, role, content_json/content_asset_id | unique(session_id,sequence) |
| agent_runs | id, workspace_id, owner_user_id, session_id, application_version_id, source_draft_revision, release_id, deployment_id, execution_identity_id, trigger_type, caller_user_id/token_id, snapshot_json/ref, snapshot_hash, idempotency_key, request_hash, status, next_event_sequence, dispatch_revision, lease_epoch, lease_holder, lease_until, expected_runtime_digest, actual_runtime_digest, timestamps | unique(workspace,owner,session,idempotency_key)；平台 Run 的 application_version_id 非空 |
| agent_runtime_executions | id, run_id, dispatch_revision, runtime_execution_key, lease_epoch, runtime_id, status, started_at, ended_at | unique(run_id,dispatch_revision)；同代次重发同身份 |
| agent_operation_ledger | id, run_id, span_id, operation_id, request_hash, upstream_idempotency_key/request_id, status, result_ref, last_error | unique(run_id,operation_id)；同键异摘要冲突 |
| agent_outbox | id, workspace_id, run_id, kind, payload_json, available_at, delivered_at, retry_count, last_error | idx(delivered_at,available_at) |

Run 状态：`queued → dispatching → running → waiting_input|waiting_tool_confirmation → succeeded|failed|cancelled|timed_out|unknown`；`cancel_requested` 不是终态。终态不可被迟到非终态覆盖。

操作账本状态：`prepared → submitted → succeeded|failed|unknown`。`unknown` 未核对前不得自动重做。

## 调用、事件、上下文与记忆

| 表 | 关键约束 |
|---|---|
| agent_instances | run_id + instance_id；member_key 是定义身份，不替代实例 ID |
| agent_spans / agent_span_links | span 树加因果链接；并行不按时间戳伪造父子 |
| agent_model_calls | 每次网络尝试一行；固定 binding、actual_model、operation、adapter；可选 legacy_attempt_id |
| agent_events | unique(source_id,run_id,source_event_id)；unique(run_id,event_sequence)；重复 payload 不一致返回冲突 |
| agent_usage_events | unique(model_call_id,source,event_id)；修正事件引用 correction_of，不重复累计 |
| agent_context_snapshots / sources | 大正文 asset；记录 stage、hash、completeness、redaction policy 与来源 disposition |
| agent_memory_items / versions / operations | scope+规范化 member_scope_key；CAS revision；历史快照不跟随当前记忆变化 |
| agent_checkpoints | run、instance、sequence、runtime/schema version、state_asset_id、resumability |

## 资产、授权、发布

- `agent_asset_links`：unique(asset_id,owner_type,owner_id,purpose)。挂引用与删除使用同一锁顺序。
- `agent_artifact_intents`：workspace、owner、run/resource_version、producer_operation_id、output_key、request_hash、asset_id；唯一范围覆盖前述身份。
- `agent_execution_identities`、`agent_resource_grants`、`agent_invocation_tokens` 分开；冻结 grant revision 不绕过当前撤销。
- `agent_releases` 固定 application_version、manifest、runtime digest；`agent_deployments` 保存 desired/observed；与旧 deployments 分表。

## 保留与删除

软删应用/资源不物理删除历史 Run 或对象。资产仅在无活动引用且满足保留策略后进入 deleting，再执行对象删除；失败可对账。默认回滚不 DROP 表、不 FLUSHDB、不清桶。

用途合同骨架位于 `packages/domain/agent-assets.ts`：固定 purpose→MIME/category/大小/读取策略，稳定 scope key，异摘要冲突，以及 ready/同 owner 引用和保留期删除前置条件。它不改变旧 `AssetStore` 媒体入口；WP-02 需在数据库事务内锁定 `artifacts` 后调用这些边界，并补 ZIP 解包与 JSON/JSONL 内容级校验。
