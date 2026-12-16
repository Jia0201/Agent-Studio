# MySQL 8.0 并行演练和回退

> 这是当时的实施记录。旧库、双版本脚本和切换开关已退役。当前环境参见[正式结构切换](2026-12-15-platform-cutover.md)和[运行说明](../../studio-deploy/TEST-DATABASES.md)。

本轮仅允许合成数据演练。现有云端平台库只核对版本、元数据和待恢复任务数。原库不执行建表、改表、改写、停写、清理或指针切换。独立演练使用四个全新的 studio_fixture_ 随机命名库，分别保存合成旧表、目标主表、两个事件分片。每次新建的目标禁止复用。严禁将旧库 URL 作为演练写入目标。测试失败保留演练库供核对，未授权不删除。

1. 检查连接要求 TLS、MySQL 8.0、严格模式。新建四个独立目录，按 V001–V005 造合成旧库，目标按 v3/schema.sql、organization.sql、model-attempt.sql、values.sql、resource-details.sql、compiled.sql、grants.sql 和分片 DDL 建立。对照原始记录保留业务键。
2. 在同一 MySQL 事务复制并验证所有表的行数、字段、配置散列、历史版本、关系、事件序号与尝试归属。失配应回滚，不写完成标记。目标 DDL 不在数据事务中。提交状态不明时先查标记，不重放。
3. 演练无需切换，停止演练进程即可。正式迁移另行批准后，先暂停旧写者，全量备份并在独立环境试恢复，对照执行前后的行数和散列，检查分片权限与磁盘。验收合格后才切换。首次启动前可退回原连接，首次写入后须先停写、备份所有新库并对账增量、撤销记录和授权，不能直接退回旧库。

## 重现隔离演练

在 project 根目录运行。通过安全进程环境提供 STUDIO_FIXTURE_MYSQL_HOST、STUDIO_FIXTURE_MYSQL_PORT、STUDIO_FIXTURE_MYSQL_USER 和 STUDIO_FIXTURE_MYSQL_PASSWORD。仅对允许创建合成测试库的 MySQL 8.0 实例执行。主机需要 IPv4 字面量。连接要求 TLS，生产另需 CA 与主机身份校验。未注入端口时，数据库用例会跳过。

```sh
./mvnw -B -ntp -pl studio-platform-java -am -Dtest=PlatformMigrationTest -Dsurefire.failIfNoSpecifiedTests=false test
```

实际使用云端 MySQL 8.0.46 的独立合成库，最后一轮两项通过、零跳过，耗时 74.34 秒。只在合成数据中故意设置孤立事件和错误游标，验证整笔回滚及无标记。修正合成输入后逐列核对，验证旧会话、账号锁定及撤销、权限拒绝、固定 Agent 与资源修订、Skills、MCP 搜索分页、体验应用关联和旧事件恢复。另用两个连接验证事务中读取刚提交的编译版本及其字段树，重复写入未新增节点。结果不证明厂商、MinIO 或生产联调。三个演练批次各占四个隔离库，均保留未清理。批次可按以下前缀核对，只有末批使用当前版本标记。

- `studio_fixture_ef2330ab9b2a47d18ff9439bc3595472`
- `studio_fixture_04468b8781b1409bbfc78011b95de599`
- `studio_fixture_fb58ec67405b419abf8a592b3f20ce77`

## 经批准后的独立目标迁移

尚未在现有业务库执行。先按[迁移决策](../decisions/0002-platform-mysql.md)完成停写、备份和独立试恢复。保留原有账户加密材料、历史模型引用目录和存储对象。单事务必须在副本上验证容量和时长。使用与同批 JAR 匹配的 DDL，不要指向任何已有数据的目标库。

1. DBA 准备独立空目标主库。库名只用小写字母、数字和下划线，以字母开头，最多 59 位。按上文顺序安装六份表结构和 grants.sql。核对 64 张表、25 个视图和 32 个权限定义。旧版本不兼容的结构不得复用。
2. 以下只生成待审 SQL。核对生成的两个新库及 16 张表，再由 DBA 在同一实例执行。主库和两个分片使用 InnoDB，主库与分片必须同一连接可见。

```sh
JAR=studio-platform-java/target/studio-platform-java-0.1.0.jar
: "${TARGET:?}"
SHARD_SQL="$(mktemp -t studio-shards.XXXXXXXX)"
java -Djava.awt.headless=true -jar "$JAR" shard-ddl "$TARGET" > "$SHARD_SQL"
printf '%s\n' "$SHARD_SQL"
```

3. 确认源库只读，目标和分片无业务数据。迁移账号只需读取源表并对目标和分片执行数据写入、读取及验证。STUDIO_MYSQL_URL 必须指向目标主库。通过独立密钥配置注入用户名和口令，指定本次迁移占用的独立节点号。下列命令会写入目标，仅在获批窗口使用。

```sh
: "${SOURCE:?}" "${TARGET:?}" "${STUDIO_SNOWFLAKE_NODE:?}" "${STUDIO_MYSQL_URL:?}"
STUDIO_MYSQL_SCHEMA=v3 java -Djava.awt.headless=true -jar "$JAR" copy-frozen "$SOURCE" "$TARGET"
```

4. 核对 studio_schema_check 唯一记录的 schema_code 为 platform-v3-relational-3，source_count 与冻结的 26 张源表总行数一致。目标执行 verify.sql 预期均无错误行。复核历史配置哈希、授权、分片事件序号和读回抽样。重复键、字段无法逐字还原、缺失关系或事件断点都要停下核查，不自动纠正历史数据。
5. 通过后先关闭旧写入方。目标注入 STUDIO_MYSQL_SCHEMA=v3、STUDIO_MYSQL_LOGIN_V1=false、STUDIO_MYSQL_LOGIN_ENTRY_V1=false 和各实例独立的 STUDIO_SNOWFLAKE_NODE。用新版本启动平台和匹配的 Agent 扩展。首个启动就可能写入，回退按上文执行。禁止同时启用两套写入方。

节点号可用范围为 1 到 1023。第 0 号仅供独立合成测试。时间以 2024-01-01 UTC 为纪元，毫秒时间 41 位、节点 10 位、序列 12 位。节点号由部署方分配，运行时没有跨进程租约。时钟回拨或持续停滞时拒绝发号。节点重启或复用前须保证时间超过上次发号时刻。
