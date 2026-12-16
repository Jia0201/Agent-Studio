# 个人默认聊天模型的数据库增量

> 这是当时的实施记录。旧库、双版本脚本和切换开关已退役。当前环境参见[正式结构切换](2026-12-15-platform-cutover.md)和[运行说明](../../studio-deploy/TEST-DATABASES.md)。

## 数据归属

[UserModelDefaults](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/UserModelDefaults.java) 使用当前登录身份的租户、空间和用户三列作为唯一业务键。每个成员在每个空间最多保存一个部署 UUID。再次选择覆盖本人的记录，显式提交 `deploymentId: null` 清除本人的偏好。偏好表不保存模型名称、地址、密钥或会话内容。

选择时与使用时均需按当前权限和聊天能力核查部署。部署被禁用、删除或失去访问权限时，调用方应按[个人模型合同](../../studio-contracts/docs/agent-builder.md)返回未设置，避免向页面披露不可用的资源。修改个人默认模型不会改写已有会话的运行模型、权限模式或已保存的 Agent。

## 升级

核对目标库、版本与备份，保留既有回退连接。仅在获准的目标库执行对应的一个增量，平台启动时不会执行 DDL。脚本只创建新对象，不导入已有模型或批量指定默认值。

| 目标 | 执行一次的增量 | 对象 |
| --- | --- | --- |
| V2 | `V007__user_model_defaults.sql`（已退役） | `studio_v2_user_model_default` 表 |
| V3 | [user-model-defaults.sql（现行文件）](../../studio-platform-java/src/main/resources/db/platform/user-model-defaults.sql) | `studio_user_model_default` 表与 `studio_v2_user_model_default` 可写视图 |

V3 使用雪花主键，兼容视图以调用者身份执行。运行账号需具备目标对象相应的查询、插入、更新和删除权限。清除操作仅删除对应偏好行。若应用期间中断，先核对两个对象的定义，只补缺少的步骤。

从旧 V2 向全新 V3 离线迁移时，先按 [MySQL 8.0 演练步骤](2026-12-13-mysql8-exercise.md)准备目标，在 `copy-frozen` 前执行 V3 增量。`PlatformMigration.java`（已退役）按`user-model-defaults.map`（已退役）复制偏好。没有该表的老源库可迁入已安装增量的空目标。源库已有该表且目标缺少配套表或视图时，迁移会拒绝继续。个人模型增量可以独立于创建助手增量安装。

## 验证和回退

1. 未安装偏好表时，读取返回未设置，保存和清除均明确返回 HTTP 503 与 `MODEL_DEFAULT_SCHEMA_REQUIRED`。字段不匹配、权限问题和连接错误仍报告失败。
2. 在测试空间用两个账号分别选择部署，刷新确认选择保留。切换同账号的空间后独立选择，返回原空间清除，核实其他空间和账号未受影响。
3. 在已安装创建助手增量的完整 V3 上，新增此增量后主库应有 68 张表和 29 个视图。可核对视图的列名、唯一业务键与原始部署 UUID。测试版 H2 不支持 MySQL 的可写合并视图，单测用等价列别名验证读写。
4. 回退应用时保留扩展表和视图，旧代码可以忽略。若迁移后已有新写入，先停止写入并核对增量，避免切回旧库丢失新设置。

2026-12-14 定向运行 [UserModelDefaultsTest](../../studio-platform-java/src/test/java/io/agentstudio/platform/persistence/UserModelDefaultsTest.java) 的 7 个用例和既有迁移列映射检查，共 8 项通过。该组检查使用内存 H2 与静态 SQL 校验，不连接实际 MySQL。
