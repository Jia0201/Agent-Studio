# 隔离测试库初始化

本轮用户已授权在现有远程实例上新建独立 MySQL 和 PostgreSQL `agent_studio_v2_test`。此授权不适用于生产库迁移。

执行前：核对 Git diff 中 `studio-platform-java/src/main/resources/db/V001__configuration.sql`。它只创建三个新平台表，不包含旧业务数据迁移、UPDATE、DELETE、DROP。PostgreSQL 只新建数据库及 cp/rt/dp Schema，具体表由锁定的官方 Service 2.0.4 首次启动迁移。

备份边界：全新空测试库没有既有数据需要备份；初始化程序遇到已存在的目标库直接退出，不能据此覆盖已有测试成果。对已存在库进行升级前，需分别执行 mysqldump/pg_dump 并保存校验和，再单独审核迁移。禁止把管理员密码放入命令参数、Git 或证据。

验证：查询当前数据库名称、三个平台表是否存在，以及 PostgreSQL 三个 schema 是否存在；不得用启动成功替代业务验证。

回退：停止本轮新增的本地服务，保留测试库供排查；旧工程配置与数据库不变。不自动 DROP 数据库、Schema 或历史数据。重跑初始化不是升级方式。

`tools/InitializeTestDatabases.java` 只允许固定的测试库名，通过终端隐藏输入获取本轮用户提供的凭据；生成 `.local/v2-runtime/connections.json`（0600，仅运行时使用，Git 忽略）。该工具不读取旧工程的私密配置。

V002 仅新增 `studio_v2_session_link` 和 `studio_v2_delivery` 两张关联/回执表，不迁移或维护运行状态。执行前停止新平台进程，审核 V002 SQL。当前环境没有 mysqldump；`tools/UpgradeTestPlatform.java` 使用 JDBC 在可重复读事务中导出 V001 三表的建表语句和全部记录为私有 SQL 文件，校验 SHA-256，再执行新增表。遇到非测试库、已有新表或额外表直接拒绝执行。报告保存在 `.local/v2-runtime/platform-v002-migration.json`。

回退 V002：停用新平台执行入口，回到配置服务构建版本；保留新增表与回执。逻辑备份只允许恢复到另外创建的空恢复库进行验证，不覆盖现有库。不自动删除表。MySQL DDL 非事务，迁移中断后先检查报告和表结构，不直接重跑。
