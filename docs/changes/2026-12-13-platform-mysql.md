# 2026-12-13 Java 平台 MySQL V3

> 这是当时的实施记录。旧库、双版本脚本和切换开关已退役。当前环境参见[正式结构切换](2026-12-15-platform-cutover.md)和[运行说明](../../studio-deploy/TEST-DATABASES.md)。

[迁移决策、备份与回退](../decisions/0002-platform-mysql.md) · [建表与兼容视图（现行文件）](../../studio-platform-java/src/main/resources/db/platform/schema.sql) · [组织历史（现行文件）](../../studio-platform-java/src/main/resources/db/platform/organization.sql) · [模型尝试（现行文件）](../../studio-platform-java/src/main/resources/db/platform/model-attempt.sql) · `copy.map`（已退役） · [关联检查（现行文件）](../../studio-platform-java/src/main/resources/db/platform/verify.sql)

## 从物理表追到业务事实

旧版的 26 张表是迁移输入。目标主库有 64 张物理表和 25 个兼容视图，另有两个分片库共 16 张物理表。原库 V001–V005 和登录过程未修改。没有对官方 PostgreSQL、评测和观测的 SQLite、对象存储或真实业务库执行操作。

下表省略统一前缀 `studio_`。物理雪花键不代替历史业务 ID。配置的动态值以有序类型节点保存。兼容视图中原先以 _json 结尾的别名返回根 ID，平台读取后还原原始内容。旧代码不可直接连接 V3。

| 域 | 数量 | 实际落库对象与关系 |
|---|---:|---|
| 账号与权限 | 9 | iam_user、iam_identity、iam_role、iam_permission、iam_role_permission、iam_user_role、iam_resource_grant、iam_grant_log、iam_audit。角色范围与成员资格分别检查，停用留痕 |
| 登录 | 7 | auth_credential、auth_device、auth_session、auth_challenge、auth_rate、auth_lock、auth_login_log。账号连接到凭据和设备，设备关联有效会话，撤销记录包括人、时间和原因 |
| 组织 | 6 | org_tenant、org_space、org_tenant_member、org_space_member、org_change_log、org_member_log。operation_id 串起同次创建和默认成员授权，角色变更记录前后值 |
| 资源 | 4 | res_item、res_version、res_dependency、res_change。记录模型配置、厂商、凭据、Skill、MCP、体验应用和首页等已知引用，只有明确固定时才保存目标修订号 |
| Agent | 12 | agent_app、agent_config、agent_request、agent_member、agent_delegation、agent_binding、agent_release、agent_deployment、agent_publish_request、agent_deploy_log、agent_session、agent_delivery。配置、发布、部署各有标识和幂等边界 |
| 模型广场 | 8 | model_conversation、model_submission、model_turn_run、model_run、model_attempt、model_binding、model_experiment、model_asset_session。一次提交可以关联多侧运行，一个运行有多次尝试，事件关联到实际尝试 |
| 通用 | 2 | biz_request 保持写入幂等，schema_check 仅在复制与校验成功后写入 |
| 细分资源 | 12 | skill_detail、skill_file、mcp_detail、mcp_tool、mcp_mapping、mcp_operation、mobile_home、home_question、home_publication、experience_app、experience_origin、design_document |
| 参数与编译 | 4 | value_node、agent_parameter、model_pin、compiled_snapshot |
| 主库以外的模型事件 | 16 | 每个分片库含四张事件表和四张事件扩展字段表。按 runId 的 SHA-256 首字节低三位定位 |

### 追踪一次发布

给定当前租户、空间和应用标识，先查询部署历史，再按返回的固定配置修订号查资源。下列占位符由授权调用方绑定。baseline 仅表示迁移时的已知状态。原部署行中的 user_id 为原归属用户，旧数据未记录的切换人无法追溯。

```sql
SELECT h.revision, h.action_code, h.user_id, h.occurred_at,
       h.previous_release_id, h.release_id, p.configuration_revision
FROM studio_agent_deploy_log h
JOIN studio_v2_agent_publication p
  ON p.tenant_id=h.tenant_id AND p.space_id=h.space_id
 AND p.agent_id=h.agent_id AND p.id=h.release_id
WHERE h.tenant_id=? AND h.space_id=? AND h.agent_id=?
ORDER BY h.revision;

SELECT member_key, binding_type, resource_id, resource_revision
FROM studio_agent_binding
WHERE tenant_id=? AND space_id=? AND agent_id=? AND revision=?
ORDER BY member_key, binding_type, ordinal_no;
```

委派表只记录允许关系。Agent 的真实调用、工具返回、运行状态由原执行域和网关提供。模型广场的当前尝试从 model_run 读状态，重试时才归档前一次结果，未采集的用量和结束时间保持空值。

## 代码与接口

- `PlatformMigration.java`（已退役） 负责显式离线迁移。[PlatformSchema](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/PlatformSchema.java) 防止版本与库错配，分开写入用户、手机号身份与口令摘要。[BusinessLinks](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/BusinessLinks.java) 供历史回填与新写入复用。部署变化仅在指针改变时记一条。
- [Accounts 与 RoleAccess](../../studio-platform-java/src/main/java/io/agentstudio/platform/identity/) 处理登录、设备、角色与组织。V3 保留一次性图形验证码、Argon2 和原双限流。初始策略为 15 分钟窗口内连续 5 次口令验证失败锁定 15 分钟。验证码无效不扣口令次数。失败记录先提交再返回统一认证失败。设备指浏览器随机标记的摘要，不作为认证凭据。已存在的无设备会话保留空关联。
- [角色与会话接口](../../studio-contracts/README.md#java-平台自定义权限) 支持三级附加授权。17 个菜单地址来自当前路由，包含菜单不授予对应 API。除列表和指定提示词编辑，新增平台、租户、空间角色审阅和指定 Agent、Skill、MCP、体验应用的摘要查看授权。服务端同时核验身份、成员、接口和资源。未将其他敏感写操作开放给自定义角色。原管理员和最后一名管理员保护均保留。未修改页面，前端尚未消费新增菜单与管理接口。
- [ModelAttempts](../../studio-platform-java/src/main/java/io/agentstudio/platform/models/ModelAttempts.java) 将模型资源与尝试关联写入模型事务。V3 用量查询只取所需字段。新旧 SQL 明确插入列。新增异步轮询计数和时间字段，连续观察同一任务不重复存储整份结果。
- [阿里巴巴 Java 开发手册](https://github.com/alibaba/p3c) 用于核对字段、主键、时间、命名和索引约定。兼容层按 [MySQL 可更新视图规则](https://dev.mysql.com/doc/refman/8.0/en/view-updatability.html) 设计，账号跨表新增不通过联接视图。旧手机号、ID、时间、快照保留原语义。新表的 create_time 和 update_time 表示物理写入时间。

## 兼容与验证

- V3 新 Skill 文件按顺序写入 MinIO 的不可变 .bin 对象，数据库保留路径、序号、长度和 SHA-256。旧 .json 归档仍可读取，首次发布新版本时转换。上传失败可能留下无引用对象，不自动删除。
- V3 的新模型配置与编译结果进入 MySQL。旧文件仅供历史回读。Agent 数据面通过[内部接口](../../studio-contracts/docs/internal-model-pin.md)取指定摘要，原始字节和所属范围不符即拒绝。未将外部服务密钥打包进编译快照。
- 数据库版本标记为 platform-v3-relational-3。旧的 49 表、MySQL 5.7 演练已淘汰。见 [MySQL 8.0 操作和备份说明](2026-12-13-mysql8-exercise.md)、[启动及验证记录](2026-12-13-platform-boot.md)。尚未对共享业务数据执行搬迁或切换。
