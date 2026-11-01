# G0 迁移计划

状态更新（2026-09-22）：总集成人已将获准开发/测试库升级至0015；测试库重复执行迁移 PASS。应用真实MySQL集成3/3通过。生产未修改，完整空库安装与恢复演练另行记录。

## 已生成批次

- `0014_pale_thundra.sql`：新增 16 张 `agent_*` 表，覆盖 C1/C3/C4/C5 的第一纵向切片。
- `0015`：新增应用创建幂等记录 `agent_application_creation_keys`，workspace+owner+key 唯一；同键异请求摘要返回冲突。
- `packages/database/migrations/meta/0014_snapshot.json` 与 journal entry 14 由 Drizzle Kit 生成，migration journal 仍由 WP-01 单一负责人维护。
- 该批次只包含 `CREATE TABLE/INDEX`，未 ALTER/DROP/迁移旧 `runs`、`attempts`、`deployments`、`artifacts` 或 `outbox_events` 数据。
- SQL 静态合同测试已覆盖不可变版本、事件双去重、执行代次/epoch、操作账本与资产意图唯一键；这不等于数据库执行通过。

## 执行前检查

1. 确认目标环境、数据库名、备份、MySQL 版本与迁移锁；开发、测试、生产分别核验。
2. 对比 `information_schema` 与 Drizzle journal，确认现有 public catalog/owner/asset/storage migrations 已部署。
3. 统计旧 NULL、重复键、孤儿引用；不可静默删除冲突数据。

## 增量批次

1. 应用/草稿/不可变版本/成员/模型绑定。
2. 资源/连接/secret/执行身份/grant/asset link 与 artifact intent。
3. session/message/run/runtime execution/operation ledger/outbox/event sequence。
4. span/model call/usage/context/memory/checkpoint。
5. release/deployment/external/test/evaluation。

`business_sessions.kind` 扩展 agent/resource 前先验证列类型；旧 artifacts/runs/deployments/outbox 不改语义、不搬历史。迁移由 WP-01 单一负责人生成 journal。

## 兼容与回滚

- 先新增表/列 → 双读或受控新入口 → 验证 → 切换写入。旧模型操场继续走旧路径。
- DDL 可能隐式提交/锁表，不宣称整个迁移可事务回滚。
- 失败回滚先关闭 Agent 新写入口和消费者，保留新增表/对象核对；禁止 DROP/清库/清桶作为默认回滚。
- 每次迁移记录 schema 版本、前置 hash、执行者、开始/结束、备份与恢复证据；重复运行安全。
- 首批回退采用关闭 Agent 新写入口/消费者并保留新增表核对的前向修复策略；在确认无引用和满足变更窗口前不生成默认 `DROP TABLE` 回滚。
- MySQL DDL 隐式提交、索引长度、`timestamp(3)`、`bigint unsigned` 以及升级锁时长必须在获准隔离库实测后才能进入部署门槛。

## BLOCKED

测试库从0013升级至0015、开发库通过现有迁移链升级至0015均由总集成人完成；测试库重复迁移已通过。该状态不涵盖空库安装、锁时长或恢复演练，这些仍为 NOT RUN。生产迁移仍须明确环境、备份与变更授权。
