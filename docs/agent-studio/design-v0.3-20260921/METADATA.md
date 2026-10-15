# Agent Studio 元数据设计 · 现有MySQL/Redis/MinIO并入版

补充版本：v0.4 · 2026-09-22 · 逻辑设计与字段提案，非已执行DDL

**实施前必读：[IMPLEMENTATION-CORRECTIONS.md](IMPLEMENTATION-CORRECTIONS.md)。** 本文草稿/发布绑定、事件游标和资产等规则存在已识别的施工缺口；以该修正为准，由WP-00同步修订后再生成物理schema。全项目任务入口见 [IMPLEMENTATION-ENTRY.md](IMPLEMENTATION-ENTRY.md)。不能直接照本文表格执行迁移。

配套：[底座设计](FOUNDATION.md)。数据库事实来源是本地 `studio/packages/database/schema.ts`；部署环境字段/索引是否已迁移须另行核验。

## 1. 元数据范围与数据所有权

元数据包括：应用定义、成员与模型角色绑定、资源版本、运行身份、调用关系、上下文来源、记忆版本、部署状态、数据归属与保留策略。它不仅是“文件名和大小”。大文本/文件可以在MinIO；可查询身份、关系、状态和版本在MySQL；Redis只存可重建的任务/缓存/短期协调数据。

唯一写入控制面为Fastify领域服务及受控Node Worker。Python通过内部接口更新状态/上报事件，不直接另建表。所有新增领域记录带workspace_id；有私有归属的对象带owner_user_id。跨表关联必须核对相同workspace及授权身份，不能只按UUID查询。

## 2. 现有表如何复用

| 现有表/组 | 本次处理 | 原因与约束 |
|---|---|---|
| users / memberships / sessions | 复用 | 账号、空间成员、认证，不新增第二套身份 |
| workspaces | 复用为产品项目空间 | 不重复建立projects |
| public_catalog_revisions / public_providers / public_models / public_model_versions | 复用 | 公共厂商与参数能力合同已经有版本 |
| providers / credentials | 复用模型连接与密钥 | 尊重owner_user_id，不默认共享 |
| deployments / deployment_versions | 复用作为模型配置与模型配置版本 | **不是Agent部署表** |
| user_model_parameter_defaults | 复用模型操场默认值语义 | Agent发布必须冻结有效参数，不动态读最新个人默认值 |
| prompt_templates / prompt_template_versions | 留给模型操场 | Agent提示词保存到成员版本，不隐式绑定模板 |
| conversations / conversation_branches / comparison_turns / experiments | 保留 | 旧模型操场会话和实验，不强改成Agent语义 |
| runs / attempts / run_events / usage_events | 保留模型执行语义 | 旧runs要求turn_id/side，events和usage要求attempt_id，不适合直接容纳整个多Agent运行 |
| outbox_events | 保留 | 当前attempt_id非空，不能直接塞agent_run_id |
| business_sessions | 扩展kind并复用归属 | 增加agent/resource类型，不能使用认证session替代 |
| artifacts | 复用统一资产登记、校验与恢复 | 加Agent归属关系，禁止伪造旧runId/attemptId |
| audit_events | 复用审计通道 | 新增agent.*动作、版本和workspace校验 |

“复用数据库”不等于所有对象都挤进旧runs、deployments、outbox表。新增agent_*表是同一数据库内的业务扩展，不是另起一套基础设施。

## 3. 通用字段与约束

ID沿用36字符UUID；时间按UTC保存、展示时转换时区；objectKey中的storageDate继续按既有Asia/Shanghai规则固定。新增事件游标建议BIGINT，在JSON输出为字符串，避免JavaScript整数精度问题。

配置表通用字段：id、workspace_id、owner_user_id、created_at、updated_at、revision、deleted_at（按需要）。发布版本只有创建时间、内容hash和生命周期字段，不允许原地改配置正文。

JSON均带schema_version并由服务端合同校验，不是无约束metadata大口袋。经常筛选/关联/唯一约束的字段用普通列；大payload与敏感正文用artifact引用。运行预算和用量值应标注单位与来源，未知为null/unknown而非0。

以下表名为推荐实施名，可按现有命名习惯微调；改名必须同步迁移、接口与本文。框架内部结构不直接成为永久数据库合同。

## 4. 应用、版本与资源绑定

| 新表 | 核心字段 | 键与规则 |
|---|---|---|
| agent_applications | id, workspace_id, owner_user_id, name, source(platform/external), goal, current_draft_revision, archived_at | 索引workspace+owner+updated；归档不删历史 |
| agent_application_drafts | application_id, workspace_id, revision, schema_version, definition_json, updated_by | 唯一application_id；If-Match/CAS防覆盖 |
| agent_application_versions | id, application_id, workspace_id, version, definition_json, schema_version, content_hash, status, created_by | 唯一application+version；冻结完整配置与资源引用 |
| agent_member_versions | id, application_version_id, workspace_id, member_key, role, system_prompt, context_policy_json, memory_policy_json, execution_policy_json | 唯一version+member_key；成员提示词在这里版本化 |
| agent_model_bindings | id, member_version_id, workspace_id, role, model_deployment_id, model_deployment_version, parameter_definition_version, settings_json, resolved_parameters_json | 引用旧deployments及deployment_versions；角色主执行/汇总/决策/备用；按合同校验 |
| agent_resources | id, workspace_id, owner_user_id, type(skill/mcp), name, current_version_id, disabled_at | Skill/MCP稳定身份；停用阻止新授权使用 |
| agent_resource_versions | id, resource_id, workspace_id, revision, schema_version, manifest_json, content_hash, content_asset_id, connection_version_id | 唯一resource+revision；Skill文件清单、MCP工具schema固定版本 |
| agent_member_resources | member_version_id, resource_version_id, workspace_id, settings_json | 唯一成员版本+资源版本；MCP允许工具列表独立配置 |
| agent_connections / agent_connection_versions | 稳定连接id/版本id, workspace_id, owner_user_id, kind, endpoint, transport, config_json, credential_ciphertext或secret_ref, disabled_at | MCP/外部Agent认证与模型credentials分开；复用加密组件，不创建虚假模型provider来存工具密钥 |

定义JSON是完整发布快照；member/binding行是同一事务生成的关系投影，只能从版本生成，不允许独立编辑后与JSON漂移。草稿只编辑draft；发布编译时产生版本与投影。

模型路由绑定须固定具体操作和目录版本，额外保存解析后的端点策略/合同hash。**不保存明文API Key**。凭据撤销是即时安全策略，优先于历史冻结；冻结不能授权继续使用已撤销密钥。

Skill内容小文件可作为一个带manifest的归档包存MinIO，大资源逐文件登记artifact。MCP schema存JSON，连接地址按版本引用，机密内容不进入definition_json。

## 5. 会话、运行与调用链路

| 新表 | 核心字段 | 规则与索引 |
|---|---|---|
| agent_sessions | id, workspace_id, owner_user_id, application_id, business_session_id, title, revision, status | 复用business_sessions作为持久资产归属；同一会话可有多个Run |
| agent_messages | id, workspace_id, session_id, sequence, run_id, role, content_json或content_asset_id, created_at | 唯一session+sequence；对话历史不从临时token增量重建 |
| agent_runs | id, workspace_id, owner_user_id, session_id, application_version_id可空, source_draft_revision可空, snapshot_json/ref, snapshot_hash, idempotency_key, request_hash, status, dispatch_revision, lease_epoch, lease_until, started_at, completed_at | 草稿Run必须有独立冻结快照；唯一workspace+owner+session+幂等键；索引workspace+owner+created/status |
| agent_instances | id, workspace_id, run_id, member_key, parent_instance_id, state, checkpoint_asset_id | member_key是定义身份，instance_id是本次实例，不能混用 |
| agent_spans | id, workspace_id, run_id, instance_id, parent_span_id可空, kind, name, status, start/end, input/output_asset_id | 索引run+parent、run+start；可容纳工具、模型、记忆与编排span |
| agent_span_links | workspace_id, run_id, from_span_id, to_span_id, relation | 并行汇总和委派因果链接，不强压成单一父树 |
| agent_model_calls | id, workspace_id, run_id, span_id, model_binding_ref, actual_model, operation, mode, attempt_number, provider_request_id, request_asset_id, response_asset_id, status | 每次实际网络尝试单独记录；原始请求在适配边界捕获 |
| agent_events | id(BIGINT), workspace_id, run_id, source_id, source_event_id, source_seq, instance_id/span_id可空, type, occurred_at, received_at, payload_json/ref, completeness | 唯一source+run+source_event_id；索引run+id；幂等去重冲突不能静默覆写 |
| agent_usage_events | id, workspace_id, model_call_id, source, event_id, revision, correction_of, usage_json | 唯一call+source+event；沿用旧用量规范，不伪造attempt_id |
| agent_outbox | id, workspace_id, run_id, kind, payload_json, available_at, delivered_at, retry_count, last_error | Run创建事务内写入；索引delivered+available；独立于旧outbox消费者 |

如果某次Agent模型调用确实委托旧模型执行服务，增加可空legacy_attempt_id关联。统计必须规定该调用的权威计量来源：来自旧attempt时新记录仅引用，不再相加一次。首版不为每次Agent调用捏造对比turn/side。

消息sequence通过会话事务递增，初版同一会话只接受一个活跃根Run；忙时排队或返回明确冲突，不静默并行修改历史。同一Run内部多个Agent仍可并行。后续若允许会话分支，需要显式分支数据模型。

### 5.1 每次Run的执行来源必须冻结

在agent_runs增加可索引的 `release_id`、`deployment_id`、`execution_identity_id`、`trigger_type`、`caller_user_id`或`caller_token_id`；发布调用时release/deployment/执行身份必填，草稿调试时release/deployment为空但操作者身份必填。快照还必须保存预期runtime_image_digest、框架版本、资源授权引用及revision。Runtime启动确认另记录实际镜像digest/框架版本/adapter版本；与预期不符时拒绝执行或明确失败，不能覆盖预期值假装一致。

owner_user_id代表Run数据归属；caller表示谁发起；execution_identity表示谁获得本次执行权限；Runtime服务身份代表哪个后端发来事件，三者不能合并。发布回滚后，旧Run仍指原release/deployment和实际镜像，不能只根据应用当前发布指针展示历史。

## 6. 上下文、记忆和检查点

| 新表 | 核心字段 | 语义 |
|---|---|---|
| agent_context_snapshots | id, workspace_id, run_id, model_call_id, stage, asset_id, hash, token_count可空, count_source, completeness, redaction_policy_version | stage=assembled/before_compaction/after_compaction/final_request；大正文在MinIO |
| agent_context_sources | snapshot_id, ordinal, source_type, source_id, source_revision, disposition, token_estimate可空 | 区分候选、选中、注入、裁剪、卸载；逻辑memory来源不伪装成厂商API消息role |
| agent_memory_items | id, workspace_id, owner_user_id, scope_type, scope_id, member_key可选, key, current_revision, status, expires_at | scope=session/application/workspace；scope_id必须与对应workspace关联 |
| agent_memory_versions | id, item_id, workspace_id, revision, content_text或asset_id, content_hash, tags_json, source_run_id, created_by | 唯一item+revision；正文小文本可存MySQL；大正文存MinIO，禁止双主版本 |
| agent_memory_operations | id, workspace_id, run_id, span_id, operation, item_version_id可空, query_json/ref, retrieval_score可空, disposition, created_at | 检索、注入、写入、拒绝、修订分别记录；未提供score不编造 |
| agent_checkpoints | id, workspace_id, run_id, instance_id可空, sequence, runtime_version, schema_version, state_asset_id, resumability, created_at | 固定框架版本与资源hash；恢复能力必须验证，不能保证任意token恢复 |

记忆条目唯一键需规范化scope和可空member_key，例如用非空member_scope_key列，避免MySQL唯一索引遇NULL允许重复。CAS更新current_revision；并发写冲突返回冲突或显式合并，不做最后写入者无声覆盖。

模型请求快照按调用固定。记忆库中的当前内容改变，不改变历史snapshot；撤销敏感数据时按明确保留/删除规则联动清理，不能承诺无限回溯与彻底删除同时成立。

## 7. 统一资产元数据扩展

保留artifacts当前bucket/object_key、SHA-256、size、etag、status、account_id、session_id、workspace_id、parent_asset_id等字段及恢复逻辑。旧run_id和attempt_id继续只指旧模型运行。

新增 `agent_asset_links`：id、workspace_id、asset_id、owner_type、owner_id、purpose、created_at。owner_type取application_version/resource_version/run/span/context_snapshot/memory_version/checkpoint/test_report等受控枚举；服务端按类型验证目标和权限。唯一asset+owner_type+owner_id+purpose，另建owner_type+owner_id查询索引。

同一资产可有多引用，删除前检查引用与保留策略。软删业务对象不直接物理删MinIO。外部调用方提供asset_id仍必须验证归属，不能因为UUID存在就允许挂载。

业务会话kind扩展agent/resource；资源会话不作为用户对话显示。category扩展见FOUNDATION.md。所有对象继续使用现有路径和私有代理读取。AssetStore当前归属和枚举校验需要增量扩展，**并非现有接口无需修改就能接收Agent对象**。

## 8. 发布、外部接入和测试

| 新表 | 核心字段/规则 |
|---|---|
| agent_releases | id, workspace_id, application_id, application_version_id, manifest_asset_id, runtime_image_digest, created_by；不可变发布清单 |
| agent_deployments | id, workspace_id, release_id, environment, endpoint_ref, execution_identity_ref, desired_status, observed_status, health_checked_at；与旧deployments完全分名 |
| agent_external_connections | id, workspace_id, application_id, connection_version_id, protocol_version, declared_capabilities, verified_capabilities, last_verified_at；未验证不能当支持 |
| agent_test_suites / agent_test_suite_versions | 测试集身份和版本，样本/规则/评估模型绑定固定；大样本文件走artifact |
| agent_evaluations / agent_evaluation_cases | workspace_id、测试集版本、候选/基线版本、Run引用、断言与结果；失败用例可追溯真实调用 |

平台内部运行和外部运行都可用agent_runs，但来源字段与监控完整性不同。外部连接令牌绑定workspace和application，不能自主选择任意归属。只提供输入输出的外部Agent，不自动填充model_calls/context/memory等表。

### 8.1 最小执行身份与资源授权

新增三类记录，不扩展为组织审批或商业多租户体系：

- `agent_execution_identities`：id、workspace_id、owner_user_id、application_id、status、revision。发布服务使用此身份而非用户登录session。首版由应用所有者创建，不能指向另一个用户。
- `agent_resource_grants`：id、workspace_id、execution_identity_id、resource_type、resource_id、resource_revision约束、allowed_actions、granted_by_user_id、revision、expires_at、revoked_at。资源包括模型配置/凭据、Skill版本、MCP工具允许列表、记忆scope和业务会话资产范围；只允许资源所有者授予同workspace应用使用。首版不开放跨所有者资源共享，若需要必须另行设计授权界面与规则。
- `agent_invocation_tokens`：id、workspace_id、deployment_id、token_hash、allowed_actions、expires_at、revoked_at、created_by_user_id。令牌只允许调用指定部署，不直接授予资产读取或密钥导出；明文令牌不落库，Runtime内部服务令牌与业务调用令牌分开。

发布前核对应用、执行身份、资源所有者和grant范围。运行及每次工具/敏感资源读取重新核验撤销和过期；冻结grant revision用于审计，不绕过当前撤销。可以缓存非安全配置，不能无限缓存授权。

资产读取流程：调用令牌验证部署→解析冻结执行身份→核对grant与resource/asset关联→由后端取真实资源account_id和business_session_id→调用现有AssetStore鉴权读取。不得接受调用者自填account_id，也不得使用管理员身份跳过校验。新Run产物account_id固定为应用执行身份的owner_user_id，计入该账号配额，caller另行留痕；资源级资产保留原创建者归属。首版同所有者约束使这两者一致，但服务端仍需核对。

## 9. 数据关系图

```mermaid
flowchart LR
  W[已有workspaces] --> A[agent_applications]
  A --> D[草稿]
  A --> V[agent_application_versions]
  V --> M[成员版本 / 模型角色绑定]
  M --> OLD[已有deployments + deployment_versions]
  M --> RES[Skill / MCP资源版本]
  V --> REL[agent_releases]
  REL --> DEP[agent_deployments]
  BS[已有business_sessions] --> SES[agent_sessions]
  SES --> RUN[agent_runs / 冻结启动快照]
  V --> RUN
  RUN --> INS[agent_instances]
  INS --> SP[agent_spans / events / links]
  SP --> CALL[agent_model_calls]
  CALL --> CTX[context_snapshots / sources]
  SP --> MEM[记忆操作 / 条目版本]
  CTX --> LINK[agent_asset_links]
  RES --> LINK
  MEM --> LINK
  LINK --> ART[已有artifacts元数据]
  ART --> MINIO[(已有MinIO私有对象)]
  RUN --> OB[agent_outbox]
  OB --> REDIS[(已有Redis中的agent-runs队列)]
```

## 10. 迁移与一致性

迁移由现有Drizzle流程统一管理。首批新增agent_*表与business_sessions kind的应用合同；artifacts只扩展用途和关联机制，不搬旧数据。MySQL原表是否有真实FK必须核验，不能因为ORM字段像引用就假设数据库已强制约束。

同数据库内发布写事务包含版本、成员投影和绑定；MinIO资源须先ready。运行事务包含Run与outbox。资产ready与上下文引用更新必须校验hash与归属。消息增量可批量落库，但完成正文和终态不能只存在Redis。

需要后台对账：未投递outbox、过期租约、等待归档的引用、MinIO上传成功但未ready、重复外部事件。按精确ID修复，记录audit_events。不能将缺上下文伪装成空上下文。

回滚先关闭新增Agent写入口和消费者，保留新增表/对象供核对；恢复旧模型操场路由。不得以DROP TABLE、FLUSHDB或清桶作为默认回滚。删除迁移对象须另列精确清单并获得授权。

## 11. 实施检查清单

- [ ] 已部署schema与本地定义一致；测试环境与开发/生产隔离已核验。
- [ ] workspace沿用；没有新增重复projects、users或公共模型目录。
- [ ] Agent绑定旧模型版本，参数来源和0/false/清空语义正确。
- [ ] 新旧runs、deployments、outbox语义和消费者完全分开。
- [ ] Agent资源授权没有放宽旧账号资产/凭据权限。
- [ ] Redis使用旧前缀和新队列；仅数据库记录足以恢复尚未开始的任务。
- [ ] MinIO复用studio桶、代理、状态机；所有新类别通过校验，无本地静默回退。
- [ ] SSE断线可从agent_events恢复；实际模型用量只计一次。
- [ ] 草稿热更新不改变运行中/已发布快照；凭据撤销仍即时生效。
- [ ] 原模型操场、头像、图片/音视频资产、参数和提示词回归通过。

这些是实施验收要求，不是本轮已通过的测试。
