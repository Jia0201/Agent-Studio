# Agent Studio Observability (`studio-observability`)

独立的 **Java 17 + Spring Boot 4.0.4 + MyBatis-Plus 3.5.12** 智能体可观测服务（默认端口 `18116`）。采用结构化 OTLP/HTTP 推送与直连 Span 上报（零脆弱文本日志抓取），完整对接后端既有 MySQL 8.0 观测数据库表结构。

## 核心能力

- **后端观测表 1:1 ORM 映射**：直接对齐 `src/main/resources/db/obs/` 中的 `core.sql`、`detail.sql` 与 `alerts.sql`：
  - 核心投影表：`obs_trace_key`、`obs_trace`、`obs_trace_tool`、`obs_span_stat`、`obs_evaluation`、`obs_anomaly`
  - 100 分片明细表：`obs_detail_00` .. `obs_detail_99`（通过 MyBatis-Plus `DynamicTableNameInnerInterceptor` 按不可变 `obs-v1` SHA-256 路由，结合 `FieldTreeCodec` 无损存储结构化属性树）
  - 工作空间告警与审计表：`obs_alert_rule`、`obs_alert`、`obs_alert_notification`、`obs_alert_audit`
  - 64 位雪花主键：`SnowflakeIdGenerator`（`EPOCH=1704067200000`，`STUDIO_OBS_NODE_ID` 范围 `[1, 1023]`）
- **结构化多协议接入（零日志解析）**：
  - `POST /v1/traces`、`POST /v1/logs`、`POST /v1/metrics`（OpenTelemetry OTLP/HTTP JSON）
  - `POST /v1/spans`（进程内 SDK / `studio-platform-java` `OfficialRunExport` 结构化批量推送）
  - `POST /v1/ingest/studio-events`（Agent Studio 原生运行事件标准化）
  - `POST /v1/evaluations`（`gen_ai.evaluation.result` 评测反馈闭环）
- **防御性编程与凭据保护（遵循 `spce/16` 与 `spce/17`）**：
  - 全链路强制脱敏（`RedactionService` + Logback 脱敏输出过滤 + MyBatis `NoLoggingImpl`），不向本地日志文件、异常堆栈或未脱敏列写入任何 API Key、密码、令牌或 Cookie。
  - 完整兼容 `studio-platform-java` `ObservabilityClient` 的 HMAC-SHA256 签名只读校验（±60s 防重放窗口、有界 Nonce 缓存、`X-Studio-Tenant` / `X-Studio-Workspace` / `X-Studio-Read-Only: 1` 响应头）。
  - 生产环境强制开启凭据与 MySQL 校验（Fail-Closed），未授权或跨空间请求一律拒绝。

## 调试对话正文

工作台平台与观测服务配置相同的独立 `STUDIO_OBS_TURN_SECRET`，并沿用空间采集绑定和只读代理签名。当前空间有效成员可检索本空间调试轮次的脱敏提问和最终回复。未配置专用密钥时不采集、不检索、不展示此类正文。评测回溯、普通采集凭据和外部读取凭据没有正文权限。

每轮使用所在链路的明细分表和既有预览列。列表每个字段最多返回 512 字符，详情和检索使用 `STUDIO_OBS_MAX_PAYLOAD_CHARS` 限制内的脱敏内容，默认每个字段 16,000 字符。通用采集开关保持关闭。详见[签名和读写契约](../studio-contracts/docs/observability-access.md#工作台调试对话正文)。

## 链路分层读取

`GET /v1/agents` 只分组读取 `obs_trace`，`GET /v1/calls` 按页读取对话摘要，只有详情访问 `GET /v1/traces/{trace_id}`。过滤、排序、授权与示例见[观测访问合同](../studio-contracts/docs/observability-access.md#智能体与执行链路)。

新库已包括 `idx_agent_time`。已有库可由迁移账号在备份后确认 `SHOW INDEX FROM obs_trace` 中没有等价索引，再按既有发布流程执行以下语句。服务启动不会改表。

```sql
ALTER TABLE obs_trace ADD INDEX idx_agent_time
    (tenant_id, workspace_id, agent_id, start_time_ms, trace_id),
    ALGORITHM=INPLACE, LOCK=NONE;
```

用 `SHOW INDEX` 检查列序，用 `EXPLAIN` 核对限定租户、工作空间和智能体并按开始时间和 Trace ID 降序的分页查询。回退时仅移除本次新增的索引 `ALTER TABLE obs_trace DROP INDEX idx_agent_time`。旧版查询与新接口均可在无此索引时运行。

## 构建与运行

开发、共享预览和生产的可执行包都要求独立的 MySQL 8.0 观测库。H2 仅由 Maven 测试在隔离的 Spring 测试上下文中使用，未打入运行包。缺少 MySQL 配置、数据库连接失败或结构不完整都会阻止启动。

```sh
# 在仓库根目录 project/ 下执行
./mvnw -f studio-observability/pom.xml clean verify

# 预先注入数据库配置后启动，默认监听 127.0.0.1:18116
python3 studio-deploy/run_backend.py observability --profile development -- \
  java -Djava.awt.headless=true -jar studio-observability/target/studio-observability-0.1.0.jar
```

- 通过密钥管理或私有环境注入 `STUDIO_OBS_DB_URL`、`STUDIO_OBS_DB_USER`、`STUDIO_OBS_DB_PASSWORD`，为每个并行实例分配唯一的 `STUDIO_OBS_NODE_ID`。使用独立的 `studio_obs_*` 库和只具备本库业务读写权限的账号。拒绝 root 和 sa。
- JDBC 地址示例为 `jdbc:mysql://db.example:3306/studio_obs_test?sslMode=VERIFY_IDENTITY`。生产须校验主机身份并配置 `STUDIO_OBS_PRINCIPALS_FILE` 或 `STUDIO_OBS_PROXY_SECRET`。测试可显式使用 `sslMode=REQUIRED`，此模式不校验主机身份。
- 常规启动必须保持 `STUDIO_OBS_AUTO_INIT_SCHEMA=false`、`STUDIO_OBS_VERIFY_SCHEMA=true` 和 `STUDIO_OBS_REDACT_PII=true`。启动时检查实际连接的库名、MySQL 版本、110 张 InnoDB 表及必需列。健康检查 `/readyz` 只确认当前可查询，持久化验收还需在隔离空间写入合成链路，按同一 trace ID 在重启后再次读取。

### 一次性初始化预览空库

仅在获准建表、确认现有数据已妥善保留、管理员已单独创建空库 `studio_obs_test` 后执行。为这一步单独注入具备该库建表权限的专用账号。命令不会创建库、覆盖已有表或启动 HTTP 服务。

```sh
STUDIO_ENV=test java -jar studio-observability/target/studio-observability-0.1.0.jar --init-schema
```

初始化完成后撤销临时建表权限，恢复受限运行账号，再启动服务。MySQL DDL 会隐式提交，部分失败时保留现场并核对已建表，禁止自动重放或清空库。历史数据迁移与空库初始化分开处理。

## 开源项目与致谢

| 项目 | 许可证 | 在本模块中的用途与借鉴 |
|---|---|---|
| [Spring Boot](https://github.com/spring-projects/spring-boot) | Apache-2.0 | 独立 Web 服务启动、配置管理、事务与可执行 JAR 打包 |
| [MyBatis-Plus](https://github.com/baomidou/mybatis-plus) | Apache-2.0 | ORM 实体映射、Lambda 条件构造、动态分表插件与分页 |
| [HikariCP](https://github.com/brettwooldridge/HikariCP) | Apache-2.0 | 高性能 JDBC 连接池 |
| [OpenTelemetry GenAI Semantic Conventions](https://github.com/open-telemetry/semantic-conventions) | Apache-2.0 | 标准化 `gen_ai.*` Span、Token 用量与 `gen_ai.evaluation.result` 语义规范 |
| [Arize OpenInference / Phoenix](https://github.com/Arize-ai/openinference) | Apache-2.0 | 借鉴 `openinference.span.kind` 分类体系与 LLM/Tool 追踪视图建模 |
| [Langfuse](https://github.com/langfuse/langfuse) | MIT | 借鉴 Trace/Span 瀑布流、成本估算与 Evaluation Score 反馈闭环设计 |
| [OpenAI Agents SDK](https://github.com/openai/openai-agents-python) & [Google ADK](https://github.com/google/adk-java) | MIT / Apache-2.0 | 借鉴多步 Agent 工具调用链路与 OTLP 上报集成模式 |
