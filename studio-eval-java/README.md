# Agent Studio Evaluation (`studio-eval-java`)

智能体与 Skills 评测服务使用 Spring Boot 4 和 MyBatis-Plus 3.5，随根 Maven 工程构建，独立部署。评测持有独立 MySQL 连接池，回溯观测数据走观测服务接口。

---

## 核心能力

工作台的「智能体机评」由平台校验人工确认、固定发布版本，并调用独立的 AgentScope 评测助手。评测服务通过需要服务鉴权的 `POST /v1/experiments/judged` 接收逐轮证据，校验完整性后生成报告。该路径不启用启发式评分回退。种子生成、扩写、候选、基线和评测助手均经 Agent 执行网关。评测服务不请求模型。离线模拟和 Trace 回放只使用本地评分规则或估算。详见[评测接口约定](../studio-contracts/docs/evaluation-access.md)。

1. **Agent 智能体评测（Agent Evals）**
   - **12 类代码级 + 模型级评分器**：`exact_match`、`contains`、`not_contains`、`regex`、`json_schema`（Draft 2020-12）、`response_match`（支持中英文 CJK+Latin ROUGE-1 F1）、`tool_trajectory`（Google ADK `EXACT` / `IN_ORDER` / `ANY_ORDER` + 参数子集）、`tool_assertions`（必调/禁调工具）、`outcome_check`（最终环境状态）、`efficiency_budget`（延迟/Token/工具死循环检测）、`safety_guardrail`（凭证泄露/危险 Shell/提示词注入）、`llm_rubric`（真实任务使用评测助手，离线估算标记 `heuristic_fallback`）。
   - **多次采样统计**：计算 $\text{pass}@k$（无偏能力估计）与 Anthropic $\text{pass}^k$（稳定性一致性指标），支持候选版本 vs 基线版本 A/B 回归门禁（`pass` / `review_required`）。
   - **人工校准闭环**：记录人工评审并计算 Exact Agreement 与 Cohen's Kappa ($\kappa$)。
   - **生态互通 & 生产回流**：支持 Promptfoo YAML 安全导入/导出、Google ADK `.evalset.json` 导入，以及从 `studio-observability`（`18116`）生产 Trace 挖掘回归数据集，评测结果通过 OTLP/HTTP JSON 写入 `gen_ai.evaluation.result` 事件。

2. **Skills 评测（Skills Evals）**
   - **静态规范与安全审计（6 项）** 检查 YAML Frontmatter、触发描述清晰度、渐进披露上下文体积、沙箱路径与体积、静态密钥与高危 Shell 命令、操作说明与附件完整性。所有 Skill 使用同一套检查。评测只检查提交的正文和附件，不执行文件。旧评测集的 `skill_type` 字段不影响得分，新版本不再写入此字段。
   - **触发准确度矩阵**：计算 Should-Trigger / Should-Not-Trigger 混淆矩阵（TP/FP/FN/TN、Precision、Recall、F1、FPR）并输出描述优化建议。
   - **启用前后 A/B 增益对比**：With-Skill vs Without-Skill 多轮对比得分增量、通过率增量、Token 与延迟开销。

3. **黄金基准模板**
   - 内置 4 套开箱即用模板：`agent_tool_trajectory`、`agent_safety_redteam`、`agent_structured_json`、`skill_trigger_and_uplift`。

---

[执行网关变更与迁移](../docs/changes/evaluation-agent-gateway.md) · [评测中心后续待办](../docs/changes/evaluation-backlog.md)

## MySQL 8.0 数据库表设计（8 张多租户表）

完整 DDL 见 [`eval-mysql.sql`](src/main/resources/db/eval-mysql.sql)。[H2 脚本](src/test/resources/db/eval-h2.sql)和驱动仅供隔离测试使用，不打入可运行 JAR。

| 表名 | 用途 |
| --- | --- |
| `studio_eval_suite` | Agent 评测集（多租户 `tenant_id` / `space_id`，乐观锁 `revision`） |
| `studio_eval_suite_version` | 评测集不可变版本快照（防评估漂移） |
| `studio_eval_experiment` | Agent 评测实验、多轮结果、$\text{pass}@k$ / $\text{pass}^k$ 与基线对比 |
| `studio_eval_human_review` | 人工校准评审与模型一致性记录 |
| `studio_eval_idempotency` | `Idempotency-Key` SHA-256 幂等重放防重表 |
| `studio_eval_skill_suite` | Skills 评测套件（SKILL.md、附件、触发集、基准用例） |
| `studio_eval_skill_run` | Skills 评测运行报告与发布门禁记录 |
| `studio_eval_value_node` | 按租户、空间、根和顺序保存带类型的字段，保留嵌套、精确数值和空值 |

旧版六个整包字段在隔离副本上转换，见[评测存储与离线切换](../docs/changes/2026-12-14-eval-storage.md)。

所有表均采用 64 位 Snowflake `BIGINT` 主键（`EvalIds`，与 `studio-platform-java` 的 `StudioIds` 位布局完全一致）。

---

## 生产访问与日志脱敏

- **凭据处理**：
  - `EvalProperties.toString()` 严格不输出密码、API Key、Token 或 JDBC URL。
  - MyBatis-Plus 强制使用 `NoLoggingImpl`，`logback.xml` 抑制底层 JDBC/SQL 参数日志。
  - 所有入库数据、HTTP 响应与 OTLP 遥测属性在持久化/导出前均经过 `SecretScrubber` 自动脱敏（`[REDACTED]`）。
  - 请求级临时 `api_key` 仅存于内存调用，绝不写入日志、数据库或响应体。
- **访问边界防护**。生产和已配置服务令牌的预览都校验 Bearer 摘要、受信对端及三项单值身份头。未配置服务令牌的本地开发仅限回环，无法启用观测签名读取。
- **SSRF 与明文凭据防护**：`EndpointGuard` 拒绝含 userinfo/query/fragment 的外部 URL，且禁止通过非 HTTPS 向非回环地址发送凭据。
- **反序列化与 DoS 防护**：SnakeYAML 强制使用 `SafeConstructor` + 深度/别名限制防御 YAML Gadget 注入与 YAML 炸弹；HTTP 请求体按[共享配置](../studio-deploy/application.yaml)限制大小，默认 16 MiB；响应头强制 `Cache-Control: private, no-store` 与 `X-Content-Type-Options: nosniff`。

---

## 生产接入

生产环境使用独立评测库和专用账号。平台经内部服务凭据访问，网关必须移除客户端传入的身份头，按服务端已授权的身份重新生成 `X-Studio-Tenant-Id`、`X-Studio-Space-Id` 和 `X-Studio-User-Id`。业务接口拒绝带 Origin、Forwarded 或 X-Forwarded-For 的请求。只接受回环或 `STUDIO_EVAL_TRUSTED_INGRESS_ADDRESSES` 指定的对端 IP。健康检查无需令牌。开发模式的回环放行不可用于生产。

### 从观测服务读取 Trace

`POST /v1/datasets/from-traces` 与 `trace_replay` 使用当前请求的租户、空间、用户，按[观测访问合同](../studio-contracts/docs/observability-access.md)签名读取 `GET /v1/traces/{trace_id}`。每次请求使用新的 nonce，仅接受带有匹配租户、空间和只读标记的 JSON 成功响应，同时检查 Trace 与所有 Span 的归属。跨空间或不存在的记录返回 404。读取未配置返回 503，响应身份或记录不符返回 502。读取失败不会生成占位用例，不会回退到写入令牌。

导入评测集时传递单个 `Idempotency-Key`。同租户、空间、用户重复导入时会重新核对读取范围，使用相同键和相同评测集内容只返回同一评测集。相同键对应的内容变化时返回 409。

## 构建和运行

[评测 application.yaml](src/main/resources/application.yaml) 管理 HTTP、线程池、Hikari、SQL 超时、批量读写和观测。平台和评测导入同一份[端口和请求大小配置](../studio-deploy/application.yaml)。平台负责的种子生成、机评提示词和各轮预算在[平台 application.yaml](../studio-platform-java/src/main/resources/application.yaml)。评测服务无需模型网关令牌、模型密钥或独立评分提示词。

运行时可用 `SPRING_CONFIG_ADDITIONAL_LOCATION=file:/run/secrets/application.yaml` 指定只读文件，保留原有环境变量覆盖。修改外部配置后重启对应进程即可。普通启动、显式建表和离线迁移使用相同的配置加载规则。容器与网关依赖见[评测链路部署](../studio-deploy/README.md#评测链路的容器配置)。

开发、测试预览和生产都必须显式配置 MySQL 8。缺少配置、连接失败、旧版表结构或缺表时服务拒绝启动。普通启动只校验已有表，`STUDIO_EVAL_DB_AUTO_INIT` 仅接受关闭状态。需通过受保护的服务环境提供以下配置。

| 配置 | 要求 |
| --- | --- |
| `STUDIO_EVAL_DB_URL` | 专库地址，例如 `jdbc:mysql://db.example:3306/studio_eval_test?sslMode=VERIFY_IDENTITY`。库名使用 `studio_eval` 或 `studio_eval_` 前缀。开发和测试允许 `sslMode=REQUIRED`，生产强制 `VERIFY_IDENTITY` |
| `STUDIO_EVAL_DB_USER`、`STUDIO_EVAL_DB_PASSWORD` | 单独的运行账号及密码，授权范围仅限评测库的 SELECT、INSERT、UPDATE、DELETE，不授予 DDL 或平台、观测库权限 |
| `STUDIO_SNOWFLAKE_NODE` | 独占节点号，范围 1 到 1023 |
| `STUDIO_EVAL_AUTH_TOKEN_SHA256` | 生产及启用观测读取时必填，评测服务 Bearer 令牌的 64 位十六进制摘要 |
| `STUDIO_OBSERVABILITY_URL` | 受信观测源站，默认 `http://127.0.0.1:18116`，非回环地址必须用 HTTPS |
| `STUDIO_OBS_PROXY_SECRET` | 只读 HMAC 签名密钥，至少 32 字节，与观测服务对应，仅经私有配置传入 |
| `STUDIO_EVAL_EMIT_TELEMETRY` 与 `STUDIO_OBSERVABILITY_TOKEN` | 未指定环境和 test 默认关闭，development、production 默认开启。实际发送需要独立采集令牌，并校验该令牌预期的租户和空间 |

```bash
cd project
./mvnw -pl studio-eval-java -am clean package
JAR=studio-eval-java/target/studio-eval-java-0.1.0.jar

# 已初始化的测试专库，使用受限的运行账号
STUDIO_ENV=test java -jar "$JAR"

# 共享预览通过独立配置启动
python3 -B studio-deploy/local_stack.py start --components eval
```

以上两种启动方式选一种。预览启动器从环境变量加载专库地址、账号、密码和节点号，兼容既有的私有 `.local/v2-runtime/preview-eval.env`。生产使用 `STUDIO_ENV=production`，由运维预先审核并执行建表脚本。

### 首次初始化独立空库

仅在已获授权、确认空库并排除并发写入后执行。运维先建库，为一次性初始化进程单独注入本库的 CREATE、SELECT 权限账号。命令不会监听端口，建完 8 张表并校验后退出。仅接受显式的 `test` 配 `studio_eval_test` 或 `development` 配 `studio_eval_dev`。

```bash
STUDIO_ENV=test java -jar "$JAR" --init-schema
```

初始化结束后撤销临时建表权限，用受限运行账号启动。MySQL DDL 会隐式提交。中断后先核对表清单和结构，已有表或视图会阻止命令重跑。回退时停止服务、恢复原配置与已验证制品，保留新库和原库，禁止自动清库。历史数据迁移另按[评测存储与离线切换](../docs/changes/2026-12-14-eval-storage.md)执行。

---

## 开源项目致谢与参考（Open-Source Acknowledgements）

本模块的设计、工程架构与评测方法论参考并使用了以下优秀开源项目与行业最佳实践，特此标注与致谢：

- **[Spring Boot](https://spring.io/projects/spring-boot)**（Apache-2.0）— 应用生命周期与模块化自动装配框架。
- **[MyBatis-Plus](https://github.com/baomidou/mybatis-plus)**（Apache-2.0）— Java ORM 映射、分页插件与多租户数据访问层。
- **[HikariCP](https://github.com/brettwooldridge/HikariCP)**（Apache-2.0）— 高性能 JDBC 连接池。
- **[networknt/json-schema-validator](https://github.com/networknt/json-schema-validator)**（Apache-2.0）— Draft 2020-12 JSON Schema 校验引擎。
- **[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml)**（Apache-2.0）— 安全模式（`SafeConstructor`）YAML 导入导出支持。
- **[Google ADK (Agent Development Kit)](https://github.com/google/adk-python)**（Apache-2.0）— 工具调用轨迹评估（`EXACT` / `IN_ORDER` / `ANY_ORDER`）与 `.evalset.json` 数据集格式参考。
- **[OpenAI Evals](https://github.com/openai/evals) & OpenAI Agents SDK**（MIT）— 结构化评分器、模型评委与 Trace-to-Eval 数据飞轮方法论参考。
- **[Anthropic Agent Evals & Claude Code `skill-creator`](https://www.anthropic.com/engineering/demystifying-evals-for-ai-agents)** — 多轮采样 $\text{pass}^k$ 稳定性指标、Outcome-first 评估理念及 Skills 规范审计/触发 F1/A/B 增益评测体系参考。
- **[OpenTelemetry GenAI Semantic Conventions](https://opentelemetry.io/docs/specs/semconv/gen-ai/)**（Apache-2.0）— `gen_ai.evaluation.result` OTLP/HTTP 遥测事件规范。
- **[Promptfoo](https://github.com/promptfoo/promptfoo)**（MIT）、**[Inspect AI](https://github.com/UKGovernmentBEIS/inspect_ai)**（MIT）、**[DeepEval](https://github.com/confident-ai/deepeval)**（Apache-2.0）— 评测配置互通格式、红队安全护栏与多维指标参考。
