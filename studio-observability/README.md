# Agent Studio Observability (`studio-observability`)

独立的 **Java 17 + Spring Boot 4.0.11 + MyBatis-Plus 3.5.12** 观测服务。默认监听 `127.0.0.1:18116`，接收 OTLP/HTTP JSON 和结构化 Span，在独立 MySQL 库中按租户与工作空间组织链路、用量及告警。

首次部署先[初始化观测空库](sql/INSTALL.md)，再[配置采集与查询身份](../studio-contracts/docs/observability-access.md#身份和权限)，最后[构建与运行](#构建与运行)。已有数据库请先核对[链路索引](#链路分层读取)。

## 核心能力

- **后端观测表 1:1 ORM 映射**：直接对齐 `src/main/resources/db/obs/` 中的 `core.sql`、`detail.sql` 与 `alerts.sql`：
  - 核心投影表：`obs_trace_key`、`obs_trace`、`obs_trace_tool`、`obs_span_stat`、`obs_evaluation`、`obs_anomaly`
  - 100 分片明细表：`obs_detail_00` .. `obs_detail_99`（通过 MyBatis-Plus `DynamicTableNameInnerInterceptor` 按不可变 `obs-v1` SHA-256 路由，结合 `FieldTreeCodec` 无损存储结构化属性树）
  - 工作空间告警与审计表：`obs_alert_rule`、`obs_alert`、`obs_alert_notification`、`obs_alert_audit`
  - 64 位雪花主键：`SnowflakeIdGenerator`（`EPOCH=1704067200000`，`STUDIO_OBS_NODE_ID` 范围 `[1, 1023]`）
- **接入方式**
  - `POST /v1/traces`、`POST /v1/logs`、`POST /v1/metrics`（OpenTelemetry OTLP/HTTP JSON）
  - `POST /v1/spans`（进程内 SDK / `studio-platform-java` `OfficialRunExport` 结构化批量推送）
  - `POST /v1/ingest/studio-events`（Agent Studio 原生运行事件标准化）
  - `POST /v1/evaluations`（`gen_ai.evaluation.result` 评测反馈闭环）
- **访问与脱敏**
  - 采集器使用独立的空间凭据。简易采集令牌权限默认仅 `ingest`，读取和告警管理应使用单独的身份。升级时检查显式配置的 `STUDIO_OBS_INGEST_TOKEN_PERMISSIONS`，移除采集端不需要的权限。
  - 普通遥测正文采集默认关闭。上游仍须过滤敏感字段，避免将用户输入写入服务名、操作名等标识符。
  - 完整兼容 `studio-platform-java` `ObservabilityClient` 的 HMAC-SHA256 签名只读校验（±60s 防重放窗口、有界 Nonce 缓存、`X-Studio-Tenant` / `X-Studio-Workspace` / `X-Studio-Read-Only: 1` 响应头）。
  - 生产环境强制开启凭据与 MySQL 校验（Fail-Closed），未授权或跨空间请求一律拒绝。

## 接入 Java Agent

直接上报结构化 Span 可使用 [Java 发送器](integrations/java/OtlpSpanEmitter.java) 或 [Node.js 发送器](integrations/ts/otlpTracer.ts)，见[服务端推送合同](../studio-contracts/docs/observability-access.md#服务端推送)。这条路径无需 Collector。

采用 [OpenTelemetry Java Agent](https://opentelemetry.io/docs/languages/java/configuration/) 时，应用把 HTTP Protobuf 发到同机 `127.0.0.1:4318`。本机 [Collector](https://github.com/open-telemetry/opentelemetry-collector/blob/main/exporter/otlphttpexporter/README.md) 将其转为未压缩 JSON，带上所在空间的 Bearer 令牌再转发到 `18116`。观测服务不直接解析 Protobuf 或 gzip。

1. 每个空间使用独立的采集身份和 Collector。示例限单一可信工作负载的回环网络，避免让其他用户或空间共享未鉴权的接收端口。跨主机转发时将配置中导出端的 `endpoint` 改为经核实的 HTTPS 观测源站。
2. 仅向 Collector 进程注入 `STUDIO_OBS_INGEST_TOKEN` 原值。观测端登记对应的摘要和空间。使用支持 `otlp_http` 导出器的版本，示例在 Collector 0.167.0 验证。由仓库根目录执行以下命令。

   ```sh
   otelcol validate --config=studio-observability/integrations/java/otel-collector.yaml
   otelcol --config=studio-observability/integrations/java/otel-collector.yaml
   ```

3. 在应用进程单独加载 [Java Agent 环境变量](integrations/java/otel-javaagent.env)，将 `-javaagent:/path/to/opentelemetry-javaagent.jar` 放在 JVM 的 `-jar` 参数前。生成一条不含个人信息的测试请求，使用独立读取身份按 Trace ID 查询。若使用采集身份查询，默认应返回 403。

## 调试对话正文

工作台平台与观测服务配置相同的独立 `STUDIO_OBS_TURN_SECRET`，并沿用空间采集绑定和只读代理签名。当前空间有效成员可检索本空间调试轮次的脱敏提问和最终回复。未配置专用密钥时不采集、不检索、不展示此类正文。评测回溯、普通采集凭据和外部读取凭据没有正文权限。

每轮使用所在链路的明细分表和既有预览列。列表每个字段最多返回 512 字符，详情和检索使用 `STUDIO_OBS_MAX_PAYLOAD_CHARS` 限制内的脱敏内容，默认每个字段 16,000 字符。通用采集开关保持关闭。个人 Debug 的额外脱敏由运行时单独控制，默认关闭。详见[三种采集范围](../studio-deploy/BACKENDS.md#观测凭据和正文采集)和[签名与读写契约](../studio-contracts/docs/observability-access.md#工作台调试对话正文)。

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
./mvnw -pl studio-observability -am clean verify
python3 studio-deploy/check_backend_layout.py --module studio-observability

# 预先注入数据库配置后启动，默认监听 127.0.0.1:18116
python3 studio-deploy/run_backend.py observability --profile development -- \
  java -Djava.awt.headless=true -jar studio-observability/target/studio-observability-0.1.0.jar
```

- 通过密钥管理或私有环境注入 `STUDIO_OBS_DB_URL`、`STUDIO_OBS_DB_USER`、`STUDIO_OBS_DB_PASSWORD`，为每个并行实例分配唯一的 `STUDIO_OBS_NODE_ID`。使用独立的 `studio_obs_*` 库和只具备本库业务读写权限的账号。拒绝 root 和 sa。
- JDBC 地址示例为 `jdbc:mysql://db.example:3306/studio_obs_test?sslMode=VERIFY_IDENTITY`。生产须校验主机身份并配置 `STUDIO_OBS_PRINCIPALS_FILE` 或 `STUDIO_OBS_PROXY_SECRET`。测试可显式使用 `sslMode=REQUIRED`，此模式不校验主机身份。
- 常规启动必须保持 `STUDIO_OBS_AUTO_INIT_SCHEMA=false`、`STUDIO_OBS_VERIFY_SCHEMA=true` 和 `STUDIO_OBS_REDACT_PII=true`。启动时检查实际连接的库名、MySQL 版本、110 张 InnoDB 表及必需列。健康检查 `/readyz` 只确认当前可查询，持久化验收还需在隔离空间写入合成链路，按同一 trace ID 在重启后再次读取。

发布前从本次通过验证的构建目录取包。确认新包已注册 `GET /v1/agents` 与 `GET /v1/calls`，用授权读取身份分别请求这两个接口并检查返回的分页字段。仅凭版本号或就绪探针无法区分旧包。Windows 使用 `.\mvnw.cmd` 和 `py -3`。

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
