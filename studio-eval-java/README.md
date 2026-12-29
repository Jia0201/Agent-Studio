# Agent Studio Evaluation (`studio-eval-java`)

评测服务管理智能体、Skill 和知识库评测集，保存版本、报告和人工复核记录。服务使用 Spring Boot 4、MyBatis-Plus 3.5 和独立 MySQL 连接池，随根 Maven 工程构建，可独立部署。工作台通过平台访问评测接口，详见[评测访问合同](../studio-contracts/docs/evaluation-access.md)。

## 核心能力

### 智能体评测

1. 在「评测」选择智能体，生成种子与扩写用例、手动新建评测集或从 Trace 提取问答。也可以在「模板与评分器」从内置示例创建评测集，在「评测集」查看和编辑内容。
2. 核对场景、标准和用例后，人工确认当前版本。选择被测发布版本、可选基线、评测助手模型和独立重复次数。带有前序问题的用例可以在同一会话加载上下文，再评判最后一轮回答。
3. 平台负责权限检查、并发执行和任务回执。种子生成、扩写、候选与基线执行、评测助手判分均通过 Agent 执行网关。评测服务校验平台提交的执行证据与评测集版本，生成报告。工作台可按用例和轮次复核。
4. 评分器支持文本、正则表达式、JSON Schema、工具轨迹、结果、效率和安全等规则。真实机评记录工具名称与顺序，未采集原始调用参数或工具返回值。校验参数子集或最终业务状态需要相应证据。工具调用仅在配置了相关要求时参与判定。
5. 多次采样可查看 `pass@k` 和 `pass^k`、候选与基线差异、发布结论以及人工评审一致性。真实机评使用评测助手，离线模拟和 Trace 回放使用本地规则，离线估算的 `llm_rubric` 标记为 `heuristic_fallback`。

评测服务保留 Promptfoo YAML 导入导出和 Google ADK `.evalset.json` 导入接口。启用遥测并配置采集身份后，可将评测事件写入观测服务。工作台可访问的接口范围以平台路由和访问合同为准。

### Skill 评测

- **静态检查**读取正文和附件，检查元数据、触发描述、上下文体积、路径、敏感内容和操作说明，不运行附件。
- **触发和功能实测**选择已挂载目标 Skill 的智能体发布版本。需要对照时，可选同一智能体的另一个发布版本作为基线。基线须移除目标 Skill，并保持其余运行配置一致。平台通过 Agent 执行网关运行用例，按工具事件判断是否触发目标 Skill。无法确认归属时转人工复核。功能评测依据真实回答、用例断言和评测助手的判定。历史模拟记录不参与新评分。
- **沙箱脚本检查**由平台核对已发布版本、工作区内容摘要和执行权限，通过获批沙箱运行。输入应为 JSON 对象，输出按必含与禁止内容检查。涉及文件或流程要求时需人工复核。

### 知识库评测

通过当前用户有权使用的知识服务检索，按预期片段或完整文档名记录命中名次和文档标识。报告不复制知识库原文。

### 模板与评分器

内置示例涵盖工具轨迹、安全护栏、结构化输出和 Skill 检查。模板与评分器由项目实现，页面上的「方法参考」标注设计所借鉴的项目或文档。使用前请按实际任务核对问题、预期、工具与判分规则。

[执行网关变更与迁移](../docs/changes/evaluation-agent-gateway.md) · [评测中心后续待办](../docs/changes/evaluation-backlog.md)

## MySQL 8.0 数据库表设计（8 张多租户表）

完整 DDL 见 [`eval-mysql.sql`](src/main/resources/db/eval-mysql.sql)。[H2 脚本](src/test/resources/db/eval-h2.sql)和驱动仅供隔离测试使用，不打入可运行 JAR。

| 表名 | 用途 |
| --- | --- |
| `studio_eval_suite` | 智能体与知识库评测集（多租户 `tenant_id` / `space_id`，乐观锁 `revision`） |
| `studio_eval_suite_version` | 评测集不可变版本快照（防评估漂移） |
| `studio_eval_experiment` | 智能体实验、Skill 实测、报告分片、资源检查结果、$\text{pass}@k$ / $\text{pass}^k$ 与基线对比 |
| `studio_eval_human_review` | 人工校准评审与模型一致性记录 |
| `studio_eval_idempotency` | `Idempotency-Key` SHA-256 幂等重放防重表 |
| `studio_eval_skill_suite` | Skill 评测集（SKILL.md、附件、触发样例、功能用例） |
| `studio_eval_skill_run` | 历史 Skill 模拟报告（只读） |
| `studio_eval_value_node` | 按租户、空间、根和顺序保存带类型的字段，保留嵌套、精确数值和空值 |

旧版六个整包字段在隔离副本上转换，见[评测存储与离线切换](../docs/changes/2026-12-14-eval-storage.md)。

所有表均采用 64 位 Snowflake `BIGINT` 主键（`EvalIds`，与 `studio-platform-java` 的 `StudioIds` 位布局完全一致）。

---

## 生产接入

工作台使用平台登录会话访问 `/api/eval/v1/`。平台在服务端确认当前用户、租户和空间，向评测服务发送独立服务凭据，以及单值的 `X-Studio-Tenant-Id`、`X-Studio-Space-Id`、`X-Studio-User-Id` 身份头。不要将评测 HTTP 端口直接暴露给浏览器。

| 位置 | 配置与检查 |
| --- | --- |
| 平台 | 启用 `STUDIO_EVAL_PROXY_ENABLED`，私密注入 `STUDIO_EVAL_SERVICE_TOKEN`。跨机访问设置受信的 `STUDIO_EVAL_URL` HTTPS 源站 |
| 评测服务 | 通过 `STUDIO_EVAL_AUTH_TOKEN_SHA256` 配置对应服务令牌的 SHA-256 十六进制摘要。只允许回环或 `STUDIO_EVAL_TRUSTED_INGRESS_ADDRESSES` 列出的直连对端 IP。启用服务认证时，业务请求须包含一个有效 Bearer 令牌及上述三项身份头，拒绝带有 `Origin`、`Forwarded` 或 `X-Forwarded-For` 的请求 |
| 探针 | `GET /healthz` 检查进程，`GET /readyz` 检查数据库可用性。两者无需令牌，探针成功不代表业务接口已通过鉴权 |

未配置服务令牌摘要的本地开发模式仅接受直连回环请求，不能开启观测签名读取。机评证据写入 `POST /v1/experiments/judged`、分批报告组装 `POST /v1/experiments/assemble` 和资源检查结果写入 `POST /v1/checks/results` 始终要求服务鉴权。本地联调这些功能也需要配对平台令牌与评测端摘要。

### 凭据与数据

- 评测服务不调用模型。不要在请求体中传入模型密钥。工作台评测代理拒绝 `api_key` 等客户端凭据字段，平台按用户授权选择模型部署。
- `EvalProperties.toString()` 隐去数据库凭据、连接地址与令牌，MyBatis-Plus 使用 `NoLoggingImpl`。服务通过 `SecretScrubber` 过滤已知敏感内容，上传材料和提交用例前仍应移除真实凭据及个人信息。
- `EndpointGuard` 校验出站地址。YAML 使用 `SafeConstructor` 并限制深度和别名。评测请求体默认上限为 16 MiB，见[共享配置](../studio-deploy/application.yaml)。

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
| `STUDIO_EVAL_AUTH_TOKEN_SHA256` | 生产、工作台联调及启用观测签名读取时需配置，使用与平台服务令牌对应的 64 位十六进制摘要 |
| `STUDIO_OBSERVABILITY_URL` | 受信观测源站，默认 `http://127.0.0.1:18116`，非回环地址必须用 HTTPS |
| `STUDIO_OBS_PROXY_SECRET` | 只读 HMAC 签名密钥，至少 32 字节，与观测服务对应，仅经私有配置传入 |
| `STUDIO_EVAL_EMIT_TELEMETRY` 与 `STUDIO_OBSERVABILITY_TOKEN` | 未指定环境和 test 默认关闭，development、production 默认开启。实际发送需要独立采集令牌，并校验该令牌预期的租户和空间 |

在包含根 `pom.xml` 和 `mvnw` 的仓库根目录执行。运行前先按上表注入专库、节点号与相应凭据。

```bash
./mvnw -pl studio-eval-java -am package
JAR=studio-eval-java/target/studio-eval-java-0.1.0.jar

# 已初始化的测试专库，使用受限的运行账号
STUDIO_ENV=test java -jar "$JAR"

# 共享预览通过独立配置启动
python3 -B studio-deploy/local_stack.py start --components eval
```

以上两种启动方式选一种。预览启动器从环境变量加载专库地址、账号、密码和节点号，兼容既有的私有 `.local/v2-runtime/preview-eval.env`。生产使用 `STUDIO_ENV=production`，由运维预先审核并执行建表脚本。

### 分发评测包

公开源码时保留仓库的 [LICENSE](../LICENSE) 和[第三方声明](../THIRD_PARTY_NOTICES.md)。如另行分发可执行 JAR 或容器，按实际打包内容核对依赖及镜像各层的许可，随制品附上适用的许可与声明。评测运行时包含 MySQL Connector/J，分发前应核对对应版本的许可和例外条款适用范围。

### 首次初始化独立空库

仅在已获授权、确认空库并排除并发写入后执行。运维先建库，为一次性初始化进程单独注入本库的 CREATE、SELECT 权限账号。命令不会监听端口，建完 8 张表并校验后退出。仅接受显式的 `test` 配 `studio_eval_test` 或 `development` 配 `studio_eval_dev`。

```bash
STUDIO_ENV=test java -jar "$JAR" --init-schema
```

初始化结束后撤销临时建表权限，用受限运行账号启动。MySQL DDL 会隐式提交。中断后先核对表清单和结构，已有表或视图会阻止命令重跑。回退时停止服务、恢复原配置与已验证制品，保留新库和原库，禁止自动清库。历史数据迁移另按[评测存储与离线切换](../docs/changes/2026-12-14-eval-storage.md)执行。

---

## 开源项目致谢与参考（Open-Source Acknowledgements）

### 构建依赖

以下为部分直接依赖。版本和作用域见[模块 POM](pom.xml)及[根 POM](../pom.xml)。

- **[Spring Boot](https://spring.io/projects/spring-boot)**（Apache-2.0）— 应用生命周期与模块化自动装配框架。
- **[MyBatis-Plus](https://github.com/baomidou/mybatis-plus)**（Apache-2.0）— Java ORM 映射、分页插件与多租户数据访问层。
- **[HikariCP](https://github.com/brettwooldridge/HikariCP)**（Apache-2.0）— 高性能 JDBC 连接池。
- **[networknt/json-schema-validator](https://github.com/networknt/json-schema-validator)**（Apache-2.0）— Draft 2020-12 JSON Schema 校验引擎。
- **[SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml)**（Apache-2.0）— 安全模式（`SafeConstructor`）YAML 导入导出支持。

### 方法与格式参考

- [Google ADK](https://github.com/google/adk-python) 的工具调用轨迹匹配方式与 `.evalset.json` 数据集格式。
- [OpenAI Evals](https://github.com/openai/evals) 和 [OpenAI Agents SDK](https://github.com/openai/openai-agents-python) 的结构化评分、运行追踪与回归用例设计。
- [Anthropic 智能体评测文章](https://www.anthropic.com/engineering/demystifying-evals-for-ai-agents) 中的多次采样、任务结果与执行过程评估，以及 [Anthropic skill-creator](https://github.com/anthropics/skills/tree/main/skills/skill-creator) 的 Skill 测试方法。
- [OWASP Top 10 for LLM Applications](https://genai.owasp.org/llm-top-10/) 中的提示词注入与敏感信息泄露风险分类。
- [OpenTelemetry GenAI Semantic Conventions](https://opentelemetry.io/docs/specs/semconv/gen-ai/) 的 `gen_ai.evaluation.result` 事件约定。
- [Promptfoo](https://github.com/promptfoo/promptfoo)、[Inspect AI](https://github.com/UKGovernmentBEIS/inspect_ai) 和 [DeepEval](https://github.com/confident-ai/deepeval) 的评测配置、工具断言与多维指标设计。
