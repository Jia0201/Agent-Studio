# 观测服务首次建库

[mysql8-init.sql](mysql8-init.sql) 在**已选定的独立空库**创建 6 张核心表、4 张告警表和 100 张明细表。仅用于首次安装。已部署的库请先备份并按版本迁移，参考[链路索引说明](../README.md#链路分层读取)。服务的 `--init-schema` 命令仍限专用测试库。

## 1. 核对目标库

由数据库管理员创建独立的 `studio_obs_*` 空库。脚本使用 [MySQL 8.0.17 起支持的 utf8mb4_0900_bin](https://dev.mysql.com/doc/refman/8.0/en/charset-unicode-sets.html) 和 InnoDB。为临时初始化账号仅授予目标库的 `CREATE`、`SELECT` 权限。明细表 `01` 至 `99` 用 [CREATE TABLE … LIKE](https://dev.mysql.com/doc/refman/8.0/en/create-table-like.html) 复制 `obs_detail_00` 的列及索引，需要读取该表。

在 MySQL 客户端使用上述账号选中目标库，先执行下列只读检查。确认实例、库名、版本正确且 `object_count` 为 0 后再执行脚本。不要使用平台库、评测库或已运行的观测库。

```sql
SELECT @@hostname, DATABASE(), VERSION(),
       (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE()) AS object_count;
```

## 2. 执行一次

从仓库根目录执行。以下示例使用 MySQL 客户端预先配置的登录路径 `studio-obs-init`，请替换为实际登录路径、CA 证书路径和已核对的库名。不要在命令中填写密码，也不要启用 `--force`。

macOS 或 Linux

```sh
mysql --login-path=studio-obs-init --ssl-mode=VERIFY_IDENTITY --ssl-ca=/path/to/ca.pem --default-character-set=utf8mb4 --database=studio_obs_prod < studio-observability/sql/mysql8-init.sql
```

Windows PowerShell

```powershell
cmd.exe /c "mysql --login-path=studio-obs-init --ssl-mode=VERIFY_IDENTITY --ssl-ca=C:\certs\ca.pem --default-character-set=utf8mb4 --database=studio_obs_prod < studio-observability\sql\mysql8-init.sql"
```

脚本不创建数据库、不切库、不覆盖已有表。DDL 可能已部分提交。若报错，停止部署并保留现场，核对已建对象，排除原因后换用新的独立空库。不要直接重放或清空原库。

## 3. 验收与切换

第一条查询应返回 110 和 100，第二、三条分别核对 `idx_agent_time` 与 `idx_trace_kind_id` 等索引。

```sql
SELECT COUNT(*) AS table_count,
       SUM(table_name REGEXP '^obs_detail_[0-9]{2}$') AS detail_count
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE' AND engine = 'InnoDB';
SHOW INDEX FROM obs_trace;
SHOW INDEX FROM obs_detail_99;
```

撤销临时授权。运行账号只需目标库的 `SELECT`、`INSERT`、`UPDATE`、`DELETE`。按[服务运行说明](../README.md)配置同一数据库，保持 `STUDIO_OBS_AUTO_INIT_SCHEMA=false` 和 `STUDIO_OBS_VERIFY_SCHEMA=true`。启动会校验表和列。先在隔离空间用合成数据验证采集和查询，再开放流量。切换失败时暂停写入，保留新增数据并恢复原服务配置。

## 维护脚本

以 `ObservationSchema.mysqlStatements()` 加载的 SQL 模板和分表列表为准。修改它们后从仓库根目录重新生成，审阅差异并单独准备存量库迁移。Windows 使用 `.\mvnw.cmd` 替换 `./mvnw`。

```sh
./mvnw -f studio-observability/pom.xml -Dtest=ObservationSchemaTest -Dstudio.obs.generateDdl=true test
./mvnw -f studio-observability/pom.xml -Dtest=ObservationSchemaTest test
```

第二条命令只校验脚本与服务定义是否同步。两条命令均无需连接 MySQL。
