# 平台 MySQL 与官方服务测试库

开发、测试和生产只使用一套[平台表结构](../studio-platform-java/src/main/resources/db/platform/)。本机测试主库为 `agent_studio_test`。模型事件落在同实例的 `agent_studio_test_evt0` 和 `agent_studio_test_evt1`。官方 AgentScope 的 PostgreSQL 独立管理，库名和表结构均不随平台切换。评测、观测、对象存储也独立管理。

## 已有环境

`connections.json` 提供端点，连接身份从私有配置或 `STUDIO_TEST_MYSQL_USER`、`STUDIO_TEST_MYSQL_PASSWORD`、`STUDIO_TEST_POSTGRES_USER`、`STUDIO_TEST_POSTGRES_PASSWORD` 注入。不要把凭据放进命令或仓库。平台运行账号仅需访问主库和两个事件库。测试默认使用节点 815，多实例须显式分配不同的 `STUDIO_SNOWFLAKE_NODE`。

在仓库根目录按需启动。先确保目标组件已停止。

```sh
./mvnw -pl studio-platform-java -am clean verify
python3 studio-deploy/local_stack.py start --components platform
```

服务启动只校验结构。工作台会话和控制面身份独立。若启动校验失败，核对端点、DDL 和迁移记录，禁止在同一库重复初始化。

升级已有平台库时，先核对 `studio_res_item` 及 `studio_res_item_view` 是否已有 `api_key_requests_per_second`。缺列时按[每把 Key 的秒级限额迁移脚本](../studio-platform-java/src/main/resources/db/platform/upgrade-agent-key-limit.sql)补列，回填已有 Key 并更新视图。已加列时跳过 ALTER。重新启动前确认所有 API Key 的限额均为正整数。新建库的基线已包含该列。

## 新建空环境

用同一平台包生成 SQL，生成过程不连接数据库。以下命令仅输出脚本。

```sh
java -jar studio-platform-java/target/studio-platform-java-0.1.0.jar schema-ddl agent_studio_test > /tmp/agent-studio-schema.sql
```

确认 MySQL 8.0、严格模式及三个目标库全部不存在后，使用已授权的初始化身份审核并执行。任何 SQL 错误立即停止。禁止忽略错误继续写入最后的校验标记。测试工具 `tools/InitializeTestDatabases.java` 仅限同时新建全空平台和官方数据库的环境，由平台包提供 SQL，已有任一目标时拒绝执行。普通升级、重启和仅更换平台 MySQL 均不使用此工具。

主库应有 72 张实体表和 29 个视图，两个事件库各 8 张表。校验 32 个权限、结构标记、账户登录、空间隔离和版本读取。已有库迁移及回退见[切换记录](../docs/changes/2026-12-15-platform-cutover.md)。其他环境先单独备份和试恢复，本次测试库清理授权不能复用。
