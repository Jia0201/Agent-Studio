# 2026-12-14 观测采集分表与评测回溯

> 本页记录当时的 Python 实现。当前构建和启动请使用[观测与评测 MySQL 切换说明](2026-12-15-observation-evaluation-mysql.md)，[评测工程已统一](2026-12-16-eval-service.md)。

工作基线为 studio-v2 的 8b5e892 及当前工作树。采用 [0003 观测数据独立存储](../decisions/0003-observability-shards.md)。本次没有发布、推送、切换共享预览或修改平台数据库。

## 数据和调用关系

一个 MySQL 8.0 实例，一个独立观测库。采集写入、查询和告警由独立观测服务负责。业务数据库继续管理账号、权限、Agent、版本、Skills、MCP 等实体。官方运行事实由原执行服务负责，观测记录只用来回溯。评测的数据集、实验、评分任务归评测工程管理。

- 100 张采集明细表从 `obs_detail_00` 至 `obs_detail_99`。同租户、空间和 traceId 的 Span、事件、日志、指标、嵌套属性进入同一张。无 Trace 引用的信号分散到各表，不能伪关联。路由使用固定的带长度前缀 UTF-8 字节编码、SHA-256 前 8 字节按大端无符号整数取模 100。
- 6 张写入协调、链路列表、工具检索、统计、评分反馈与异常表，另有 4 张告警规则、告警、通知、审计表。共 110 张。新增雪花主键，保留源系统的运行、链路、调用和评分 ID。新表不存整份平台配置或 JSON 文档。运行时不自动建表。
- 每个链路的 Span 写入、指标投影、异常和告警在同一事务中提交。迟到的运行中 Span 不能覆盖终态，重复反馈不触发历史告警。列表和汇总查询读检索表，按运行定位后直接读对应分片。总体统计仍会聚合当前空间的索引数据，大规模下需压测。
- 评测 CLI 对固定空间执行只读 GET。只导出结构化证据，禁止将数据源凭据、原始输入输出和任意用户属性传给评测。官方窗口标记 `usage_captured=false` 时用量未知。没有自动建评测集、调用模型或执行打分。

## 工程改动

| 工程 | 主要文件和职责 |
| --- | --- |
| [studio-observability](../../studio-observability/README.md) | 新增 backend、database、schema、sharding、fields、mysql_store、mysql_queries、summary、restore、migrate、auth、alerts 模块及 sql 模板。调整 app、config、models、normalizer、anomalies、storage、sdk、integrations、环境配置及 Dockerfile。新增 PyMySQL 1.1.2 并锁定 uv.lock。 |
| [studio-platform-java](../../studio-platform-java/README.md) | ObservabilityApi / ObservabilityClient 只读代理，OfficialRunExport 和 ExecutionLinks 在已有读取路径旁路上报，WorkbenchModules、PlatformApplication、ServiceOrigins、StudioExecutors 负责装配、地址策略、线程隔离与关闭。开关默认关闭。没有新业务表。 |
| 旧 Python 评测客户端（[只读合同](../../studio-contracts/docs/observability-replay.md)） | 按 Run ID 或 Trace ID 获取当前空间证据，核验只读权限和响应归属。 |
| studio-contracts | [鉴权和信号](../../studio-contracts/docs/observability-access.md)、[告警](../../studio-contracts/docs/observability-alerts.md)、[只读回溯](../../studio-contracts/docs/observability-replay.md)及配套 Schema、样例、Node 测试。 |
| studio-deploy | run_backend 增加独立的 observability 配置，补环境测试和后端说明。 |

## 实测与证据

- 云端 MySQL **8.0.46** 使用独立随机名测试库 `studio_obs_fixture_aefcbbc97453`。只写合成数据，保留测试库。连接使用 TLS 加密、未校验证书身份，使用已授权的测试管理账号。生产要求专属非 root 身份及证书验证。本次没有验证生产授权、备份恢复容量或峰值吞吐。
- 实际展开 DDL 校验 100 张明细表与 10 张辅助表，SHA-256 为 `18ef94b55b14947b08bd15fc8a4fc2bd9bd58e88510a84bbe2e400aed970f417`。测试覆盖逐表 Span、日志、指标写入，逐表物理行数和嵌套数据回读，列表分页、子运行定位、跨租户和跨空间同 ID、连接重建、并发、事务回滚、告警生命周期及拒绝重复导入。
- SQLite 合成备份包含 1 条 Span、1 条评分、1 条异常、2 条内容相同的日志、2 条相同的指标。迁移后比对完整内容、计数和备份摘要。导入使用只读一致备份，需责任方确认单空间归属、目标离线独占并为空。未读取或迁移现有预览内存记录。
- 临时回环 HTTP 实测使用实际编译的 Java 签名客户端访问 Python 观测服务，读取运行详情和带查询条件的列表。随后以合成官方事件调用 Java OfficialRunExport，重复投递同一窗口并立即关闭。首次回读 404，定位到停机直接中断待发送任务。修复后 Java 先等待已接受任务，复测返回 200。评测进程只有独立只读令牌，读回 1 个 Span、218 毫秒、配置修订 7、用量未采集。未实际调用 AgentScope 厂商模型，未使用真实用户会话。
- Java 定向测试 29 项通过，观测本地测试 84 项通过，评测回溯 58 项通过，Node 观测合同 34 项通过，环境 3 项通过。外部 MySQL 测试按显式开关单独执行，8 项全部通过，耗时 60.80 秒。另有 Ruff 检查通过。Starlette 测试客户端有一条 AnyIO 弃用警告。

### 复现

从 project/ 开始，实际测试需要独立环境变量，见[启动、测试与迁移说明](../../studio-observability/README.md)。外部测试须先初始化空的专用随机名测试库，并安装 studio-eval 的锁定依赖。

```sh
(cd studio-eval && uv sync --frozen && uv run --frozen pytest -q tests/test_observability_replay.py)
(cd studio-observability && uv sync --frozen && STUDIO_OBS_DB_PATH=:memory: uv run --frozen pytest -p no:cacheprovider -q)
(cd studio-observability && STUDIO_OBS_DB_PATH=:memory: STUDIO_OBS_TEST_DATABASE="$STUDIO_OBS_MYSQL_DATABASE" uv run --frozen pytest -q tests/test_mysql.py tests/test_mysql_http.py)
(cd studio-contracts && node --test test/observability*.test.mjs)
(cd studio-deploy && python3 -B -m unittest test_backend_profiles)
./mvnw -B -ntp -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=WorkbenchModulesTest,ObservabilityApiTest,PlatformApplicationTest,OfficialRunExportTest,DebugProjectionApiTest,StudioExecutorsTest test
```

### 启用和停用

生产接入前提供独立账号、证书、各空间采集和评测凭据，完成备份与切流审核。两个 Java 开关分别控制代理读取与完成窗口上报。旁路依赖当前系统读取完整的官方事件窗口，只处理启用后 15 分钟内具有可确认起止时间的根运行。未读取、数据不完整、时间不明及结果未知的窗口不补造记录。逐轮模型、工具、子 Agent 仍需显式埋点。进程异常退出或队列满可能丢失遥测，正常停机有 6 秒排空窗口。签名防重放当前限单进程。现有评测 HTTP 路由没有可信空间身份，未向其注入回溯令牌。

停用时关闭 STUDIO_OBS_RUN_EXPORT_ENABLED、STUDIO_OBS_PROXY_ENABLED，撤销评测只读令牌并恢复原代理地址。先停止新写入再保存增量，保留原进程、旧备份和测试库。未在 Docker、浏览器或生产环境验收。本次没有修改 UI。
