# 后端构建与运行

在包含 `pom.xml` 和 `mvnw` 的源码根目录执行下列命令。新电脑本地开发请先看[Windows 与 macOS 安装手册](LOCAL_DEV.md)。四服务镜像编排及回退见[部署手册](README.md)。

常规 Java 构建使用仓库的 Maven Wrapper（3.9.11，下载包校验 SHA-256）。Java 模块编译目标为 17，建议使用 JDK 21。Windows PowerShell 将 `./mvnw` 替换为 `.\mvnw.cmd`。构建所用 JDK 由 `JAVA_HOME` 指定。用 `java -version` 与 `./mvnw -version` 核对两个入口。若系统默认 Java 仍为旧版本，在当前终端设置 `export PATH="$JAVA_HOME/bin:$PATH"`。

## Java 工程

```sh
./mvnw clean verify
./mvnw -pl studio-platform-java -am clean verify
./mvnw -pl studio-eval-java -am clean verify
./mvnw -pl studio-knowledge-java -am clean verify
./mvnw -pl studio-agent-java -am clean verify
./mvnw -pl studio-mcp -am clean verify
./mvnw -pl studio-observability -am clean verify
```

根 POM 负责模块顺序、依赖版本、编译目标、测试插件及可执行 JAR 打包规则。子 POM 声明业务依赖、资源、入口或 SPI 扩展。目标产物在各模块 `target/`。第一次从旧布局构建请使用 `clean`，避免旧包的 class 残留。

| 模块 | 源码和运行边界 |
|---|---|
| studio-platform-java | `bootstrap` 装配工作台，`config` 管理连接配置，`http` 负责请求入口，`identity` 处理身份，`applications` 保存应用与版本，`execution` 对接运行服务，`channels` 处理消费渠道，`models` 处理模型操场，`resources` 管理资源，`persistence` 和 `storage` 提供数据访问和文件加密。MySQL 与 MinIO 沿用现有归属。 |
| studio-agent-java | `runtime` 是三底座运行网关。默认使用 AgentScope Harness、独立的 Pi SDK 子进程或 Google ADK。`model` 还提供原生服务使用的官方 SPI。Dockerfile 提供运行网关和原生服务的独立构建目标。 |
| studio-mcp | `config` 加载策略，`http` 提供管理及消费入口，`gateway` 实现工具发现与调用，`identity` 绑定范围，`audit` 保存幂等调用记录。生产使用独立 MySQL 账本。开发或测试使用文件账本时需持久化目录，单个账本由一个服务实例写入。 |
| studio-sandbox | Python broker 按需承载一次性脚本或整会话容器。默认普通对话无需部署该节点。参见[节点运维说明](../studio-sandbox/OPERATIONS.md)。 |
| studio-observability | [独立 MySQL 观测库](../studio-observability/README.md)，仅在空库显式建表。采集、只读评测和告警管理使用独立凭据。平台通过签名 HTTP 查询，禁止将观测 DDL 加入平台迁移。 |
| studio-eval-java | [评测](../studio-eval-java/README.md) 依赖 studio-contracts，使用独立数据源、MyBatis-Plus Mapper 和 Spring JDBC 事务。 |
| studio-knowledge-java | 独立 Spring Boot 知识服务负责知识加工和检索，可接 ES。通过授权回调向平台读取数据、调用模型，无独立业务数据库，也不持有 MinIO 或模型凭据。 |
| studio-model-gateway | 由平台进程加载并监听内部回环端口 18118。平台与执行网关需要同一份专用模型网关身份，详见[模型网关合同](../studio-contracts/docs/model-gateway.md)。 |
| studio-contracts | 发布 Java JAR 和语言无关合同，通过 Reactor 作为依赖构建。 |

### Java 平台

[运行与验证记录](../docs/changes/2026-12-13-platform-boot.md)包括 Boot 可执行包标识、线程池、日志与回退。预览启动前检查实际包和固定副本，拒绝仍指向旧 Main 的产物。切换库前另读 [MySQL 8.0 演练步骤](../docs/changes/2026-12-13-mysql8-exercise.md)。

### 数据库准备

以下步骤用于全新部署。升级已有数据库前核对版本、快照和恢复步骤，保留原加密密钥。运行账号使用最小读写权限，与建库账号分离。生产 MySQL 8 连接使用与证书匹配的主机名和 `sslMode=VERIFY_IDENTITY`，不要在 JDBC URL 里写账号密码。

先构建平台，再用平台维护命令为全新环境生成 SQL。`agent_studio_prod` 是示例库名。以下命令只向临时文件输出 SQL，执行前先检查输出内容。

```sh
DDL_FILE="$(mktemp)"
java -jar studio-platform-java/target/studio-platform-java-0.1.0.jar schema-ddl agent_studio_prod > "$DDL_FILE"
printf '%s\n' "$DDL_FILE"
```

| 服务 | 初始化和授权 |
|---|---|
| 平台 | [基线生成器](../studio-platform-java/src/main/java/io/agentstudio/platform/migration/PlatformBaseline.java)创建主库和同名前缀的 `_evt0`、`_evt1` 两个事件分库。三个库均应尚不存在。用建库账号执行审核过的 SQL，给平台专用账号授予三个库的所需权限。每个写入实例独占 `STUDIO_SNOWFLAKE_NODE`（1 到 1023）。生产管理员按部署方账号流程开通，`dev account` 仅用于全新本机测试库。 |
| 执行网关 | 建立独立 MySQL 8 空库，例如 `studio_runtime_prod`，执行[运行库完整脚本](../studio-agent-java/src/main/resources/db/runtime/schema.sql)，授予专用账号读写权限。另准备 Redis，按环境隔离键前缀和订阅通道。 |
| 评测 | 预建独立的 `studio_eval` 或 `studio_eval_` 前缀的库，执行[评测建表脚本](../studio-eval-java/src/main/resources/db/eval-mysql.sql)。运行账号只访问评测库，另分配独占节点号。 |
| 观测，可选 | 准备独立的 MySQL 8.0.17+ 空库和节点号。按[建库说明](../studio-observability/sql/INSTALL.md)执行[完整 SQL](../studio-observability/sql/mysql8-init.sql)，核对 110 张表后改用受限运行账号。存量库单独迁移。 |
| MCP，可选 | 独立空库按顺序执行 [mcp-v1.sql](../studio-mcp/src/main/resources/db/mcp-v1.sql) 和 [mcp-rate-limit.sql](../studio-mcp/src/main/resources/db/mcp-rate-limit.sql)。按[MCP 迁移流程](../studio-mcp/README.md)复核账本与迁移摘要，缺少有效摘要时生产模式会拒绝启动。 |
| 知识服务，可选 | 通过平台回调访问业务数据。准备[私有对象存储](#知识库文件存储)，按需启用[Elasticsearch](#知识库-elasticsearch)。 |

运行网关的两份 JSON 文件应由运行用户持有，权限为 `0600`，路径通过 `STUDIO_RUNTIME_STORAGE_FILE` 和 `STUDIO_RUNTIME_REDIS_FILE` 指定。两份文件的 `keyBase64` 分别使用独立的 32 字节随机值经 Base64 编码，轮换前先规划存量数据恢复。

- [storage.json 字段](../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/GatewayPersistence.java)包括 `jdbcUrl`、`username`、`password`、`workerId` 和 `keyBase64`。示例地址为 `jdbc:mysql://db.example.invalid:3306/studio_runtime_prod?sslMode=VERIFY_IDENTITY`。同一运行库的各实例分配不同的整数 `workerId`。
- [redis.json 字段](../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/RedisWakeups.java)包括 `host`、整数 `port`、`username`、`password`、`prefix`、布尔值 `tls` 和 `keyBase64`。生产使用 TLS，实例间共享同一环境内的 Redis 配置。

### AgentScope Service

使用原生服务时，本地启动器按 [组件锁文件](../studio-agent-java/components.lock.json) 选择上游目录和 JAR 版本。首次准备或切换版本时，按 [2.0.5 构建步骤](../docs/changes/2026-12-13-agentscope-2.0.5.md) 生成控制面、三个 Java 服务和模型扩展。默认执行模式只需要本项目的运行网关及其运行依赖，普通对话不依赖上述四项原生服务。

### 隔离验证

如果本地服务正在使用常规制品，在独立目录执行以下命令。旧的 `studio.build.directory` 参数现在指定整个构建的输出根目录，每个模块在其下创建独立的 artifactId 子目录。使用绝对路径，避免不同模块解析到不同位置。

```sh
BUILD_ROOT="$(mktemp -d)"
./mvnw -Dstudio.build.directory="$BUILD_ROOT" clean verify
python3 studio-deploy/check_backend_layout.py --build-root "$BUILD_ROOT"
python3 studio-deploy/check_business_storage.py
python3 studio-deploy/check_source_secrets.py --include-dist
(cd studio-deploy && python3 -m unittest discover)
```

常规构建后直接运行 `python3 studio-deploy/check_backend_layout.py`。脚本用 JDK 的 jdeps 检查主代码编译产物的包依赖，并核对主代码与测试包的目录。该检查不涉及动态加载、网络和数据库。

单独构建时可指定相同的模块范围。例如 `./mvnw -pl studio-platform-java -am clean verify` 后运行 `python3 studio-deploy/check_backend_layout.py --module studio-contracts --module studio-platform-java`。未指定模块时仍检查全部 Java 工程。局部检查结果只适用于选中的模块。

发布前在最终工作副本重新构建 Web 和 H5 再执行检查。`--include-dist` 只检查已存在的产物。业务数据的离线校验、授权和回退见[凭据与迁移操作记录](../docs/changes/2026-12-14-credential-storage.md)。评测镜像从仓库根目录构建，复制根构建所需的 POM、合同、共享 YAML 和本模块主代码。凭据在部署时注入。

### 平台装配

- `bootstrap.PlatformApplication` 管理启动与关闭，`WorkbenchModules` 一次性装配业务处理器。
- `http.WorkbenchApi` 分派独立的消费渠道、会话、工作台和资源路由。登录、租户和用户资料由 `identity.AccountApi` 负责。
- `context` 放置身份标识，`transport` 提供请求响应类型，`validation` 和 `parameters` 处理标识、版本及参数校验。资源事务通过 `ResourceMutations` 复用。`compilation` 负责固化后定义的编译。
- MCP 的 `protocol` 提供错误和字段检查，`gateway` 管理绑定和调用。`http.ManagementCalls` 处理正式的工具调试接口，应随服务一起打包。

## 环境选择

生产环境通过 `run_backend.py --env-file` 显式加载私有配置时，POSIX 系统要求启动账号持有该 UTF-8 普通文件，权限为 `0400` 或 `0600`，不能使用符号链接或多个硬链接。Windows 请通过 ACL 限制读取权限。MCP 的私有 JSON 文件另需符合 [MCP 配置要求](../studio-mcp/README.md#构建与启动)。

平台、评测和知识服务的 Spring Boot 入口使用 `src/main/resources/application.yaml`，共同导入[共享配置](application.yaml)。执行网关使用模块内的 [runtime/application.yaml](../studio-agent-java/src/main/resources/runtime/application.yaml)，避免影响上游 SPI。各角色的部署参数和私密文件见[统一编排](README.md#评测链路的容器配置)。

仍使用旧环境文件的角色在 `config/` 提供 `development.env`、`test.env`、`production.env`。官方组件按角色在 `studio-agent-java/config/<role>/` 分开配置。环境文件使用 UTF-8 的 `KEY=value`，值按字面读取，允许包含等号。私密配置存放在仓库外，通过环境或只读文件挂载注入。账户、资产、官方集成和 MCP 仍支持原有的服务专属 JSON 契约。

[run_backend.py](run_backend.py) 使用 Python 3，部署参数的优先级为进程环境、指定的私密 env 文件、版本化环境配置。评测和知识服务由 Spring 处理 YAML 的加载与覆盖。显式 `--profile` 优先于 `STUDIO_ENV`，缺省为 development。分开运行每个服务，不在同一 shell 中导出所有服务的凭据。

### 手动启动

下列命令是 POSIX 主机上的生产进程示例。先准备各自独立的私密 env 文件，并按下表填写配置。每行启动一个前台进程。先启动[执行网关](#三底座会话隔离)，再启动平台，其他服务按功能选择。首次本地启动可使用[开发入口](LOCAL_DEV.md)自动准备本机配置。

同机 `execution` 部署时，必须覆盖版本化配置中面向原生服务的示例地址。在平台私有配置中将 `STUDIO_TRUSTED_GATEWAY_ORIGIN`、`STUDIO_TRUSTED_DATAPLANE_ORIGIN` 及集成文件的两项地址都设为 `http://127.0.0.1:18108`。运行网关的 `STUDIO_PLATFORM_RESOURCE_URL` 与 `STUDIO_TRUSTED_PLATFORM_ORIGIN` 均设为 `http://127.0.0.1:18100`。平台和网关的 `STUDIO_MODEL_GATEWAY_TOKEN_FILE` 分别指向内容一致的独立私密文件。将 `STUDIO_PLATFORM_BIND_ADDRESS`、`STUDIO_AGENT_RUNTIME_HOST` 设为 `127.0.0.1`，其他内部端口同样限制访问。使用自定义端口时同步更新所有调用方、信任源和探测。

```sh
python3 studio-deploy/run_backend.py platform --profile production --env-file /run/secrets/platform.env -- java -Djava.awt.headless=true -jar studio-platform-java/target/studio-platform-java-0.1.0.jar
python3 studio-deploy/run_backend.py knowledge --profile production --env-file /run/secrets/knowledge.env -- java -Djava.awt.headless=true -jar studio-knowledge-java/target/studio-knowledge-java-0.1.0.jar
python3 studio-deploy/run_backend.py mcp --profile production --env-file /run/secrets/mcp.env -- java -jar studio-mcp/target/studio-mcp-0.1.0.jar
python3 studio-deploy/run_backend.py eval --profile production --env-file /run/secrets/eval.env -- java -jar studio-eval-java/target/studio-eval-java-0.1.0.jar
python3 studio-deploy/run_backend.py observability --profile production --env-file /run/secrets/observability.env -- java -jar studio-observability/target/studio-observability-0.1.0.jar
```

沙箱节点可单独执行 `(cd studio-sandbox && uv sync --frozen && uv run --frozen pytest -q)` 运行测试。实际部署见[节点运维手册](../studio-sandbox/OPERATIONS.md)。

| 服务 | 部署时提供 | 状态与存储 |
|---|---|---|
| platform | `STUDIO_MYSQL_URL/USER/PASSWORD`、`STUDIO_ACCOUNT_CONFIG_FILE`。默认还需下文的运行网关集成文件和专用认证。按功能提供 `STUDIO_ASSET_CONFIG_FILE`、`STUDIO_MCP_MANAGEMENT_URL` 及对应服务令牌。 | 默认本地端口 18100，`GET /healthz`。生产固定模型由平台正式库保存、内部服务按指纹读取。生成资产目录按实例持久化。 |
| mcp | `STUDIO_MCP_CONFIG_FILE` 指向私有 JSON。结构示例为 `studio-mcp/config/service.example.json`。消费身份、平台管理令牌、工具批准名单按环境提供。单机部署应将 `STUDIO_MCP_BIND_ADDRESS` 设为 `127.0.0.1`，并同步更新平台和网关的 MCP 信任源。 | 18105，`GET /healthz`。生产使用专用 MySQL 账本，旧目录仅用于受控迁移。 |
| control | 独立 PostgreSQL 的 `AISTIO_PRODUCT_DSN`、`AISTIO_STORAGE_DSN`（rt schema）、JWT/内部令牌、稳定的 vault 密钥。首次建立管理员身份时提供受保护的 bootstrap 设置。 | 18101，`/healthz`。持久化 `/data/workspaces`、`/data/artifacts`。官方控制面会运行自身迁移，首次启动须按数据库变更流程批准。 |
| dataplane、scheduler | `BUILDER_DB_URL/USER/PASSWORD`（dp schema）、`BUILDER_JWT_SECRET`、`BUILDER_INTERNAL_TOKEN`。数据面与控制面共享同一把 vault 密钥。数据面读取已固定模型时还需要 `STUDIO_PLATFORM_RESOURCE_TOKEN`。 | 18102、18103，`/actuator/health`。环境配置使用 schema validate。 |
| gateway | 配置 control、dataplane、scheduler 三个上游组件地址。容器入口还检查 `BUILDER_JWT_SECRET` 和 `BUILDER_INTERNAL_TOKEN`，无需数据库和 vault 凭据。 | 18104，`/actuator/health`。 |
| runtime | 独立的三底座运行网关。使用 `studio-agent-java/config/runtime` 配置，用不同的 `STUDIO_AGENT_RUNTIME_TOKEN` 和 `STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN` 认证平台。 | 18108，`/healthz` 的 `sessionIsolation` 报告当前会话模式。 |
| eval | Java 评测使用 `STUDIO_EVAL_DB_URL`、`STUDIO_EVAL_DB_USER`、`STUDIO_EVAL_DB_PASSWORD`、`STUDIO_EVAL_AUTH_TOKEN_SHA256` 和独占节点号。生产代理按[接入要求](../studio-eval-java/README.md)传递身份。 | 18117，`/readyz`。独立评测库，生产关闭自动建表。 |
| knowledge | 与平台共享专用的 `STUDIO_KNOWLEDGE_SERVICE_TOKEN`，用 `STUDIO_PLATFORM_RESOURCE_URL` 回调平台。 | 18119，`/healthz` 和 `/readyz` 仅检查服务进程。 |
| observability | Java 观测使用 `STUDIO_OBS_DB_URL`、`STUDIO_OBS_DB_USER`、`STUDIO_OBS_DB_PASSWORD` 和独占节点号。查询代理与采集凭据隔离。 | 18116，`/readyz`。独立观测库，生产校验服务器证书、表结构并开启个人信息脱敏。 |
| sandbox | [会话与脚本节点配置](../studio-sandbox/OPERATIONS.md#节点配置)。仅旧版脚本路径使用 `SKILL_SANDBOX_CONTROL_PLANE_URL`。 | 8092，`/health/live`。仅整会话模式使用需认证的 `/internal/sandbox/ready`。生产容器依赖专用 Linux 节点、runsc 和按 digest 批准的镜像。 |

平台和数据面均不得回读本地模型目录。数据面通过 `STUDIO_PLATFORM_RESOURCE_URL` 访问平台内部接口。`off` 模式下双方使用匹配的 `STUDIO_PLATFORM_RESOURCE_TOKEN`。`execution` 下的可选原生连接使用[独立的模型凭据](#agentscope-原生能力)。仅官方控制面与数据面按要求共享 `/data/workspaces`。不要把管理端口、内部取密接口或数据库暴露到公网。

生产使用 `STUDIO_ENV=production`，平台还需要 `STUDIO_SNOWFLAKE_NODE`、`STUDIO_RESOURCE_KEY_FILE`、`STUDIO_MODEL_ALLOWED_ORIGINS` 和 MySQL 专用账号，JDBC 使用 `sslMode=VERIFY_IDENTITY`。默认仅回环可进入业务接口。反向代理通过 `STUDIO_TRUSTED_INGRESS_ADDRESSES` 填写逗号分隔的实际直连 IP。禁止使用转发头代替来源校验。独立管理域名、访问控制和公网限速由入口层实施，见[凭据与存储变更](../docs/changes/2026-12-14-credential-storage.md)。

### 观测凭据和正文采集

按进程注入配置。`run_backend.py` 在合并进程环境和私有配置文件后，按服务筛选观测变量。使用容器或直接运行 JAR 时也应按下表拆分配置，避免挂载整份共享密钥文件。

| 接收进程 | 用途和范围 |
| --- | --- |
| 观测服务 | 独占观测库连接、`STUDIO_OBS_PRINCIPALS_FILE`、简易令牌摘要和采集策略。原始采集令牌由发送端保管。 |
| 平台 | 读取使用 `STUDIO_OBS_URL` 和代理签名。上报使用 `STUDIO_OBS_INGEST_FILE` 中对应空间的独立采集身份。 |
| 平台、观测、评测 | `STUDIO_OBS_PROXY_SECRET` 用于签名只读查询。评测有独立的观测客户端配置，不能持有调试正文密钥。 |
| 平台、观测 | 可选 `STUDIO_OBS_TURN_SECRET`，与代理密钥分开生成。仅需共享调试问答时在两端配置。 |
| 运行时 | 只需要个人 Debug 的额外脱敏开关。MCP 和独立网关不需要观测数据库、采集令牌或代理密钥。 |

**个人 Debug 的额外脱敏默认关闭。** 它和观测中心分开存储、分开授权。部署前请分别核对以下设置。

| 配置 | 默认值 | 影响范围 |
| --- | --- | --- |
| 运行时 `STUDIO_OBS_DEBUG_REDACT_PII` | `false` | 个人 Debug 启用详情采集时，凭据遮蔽始终生效。设为 `true` 会额外遮蔽邮箱、常见大陆手机号及部分长数字，订单号也可能被遮蔽。详情随加密运行事件保存，访问需通过个人会话校验。 |
| 观测服务 `STUDIO_OBS_CAPTURE_CONTENT` | `false` | 控制普通遥测正文、预览和自定义属性。只需统计时保持关闭。不要在服务名或标识符中写入用户输入。 |
| 观测服务 `STUDIO_OBS_REDACT_PII` | `true` | 服务启动要求开启。独立于个人 Debug 配置。 |
| 平台与观测服务 `STUDIO_OBS_TURN_SECRET` | 未配置 | 配置后在[独立验签的工作台通道](../studio-contracts/docs/observability-access.md#工作台调试对话正文)采集脱敏提问和最终公开回复，当前空间成员可见。即使通用正文采集关闭也可生效。普通采集、评测和只读令牌均无此正文权限。 |

如需开启个人信息遮蔽，在运行时环境设置 `STUDIO_OBS_DEBUG_REDACT_PII=true` 后重启运行时。用合成邮箱和手机号发起新一轮个人 Debug，检查[执行详情](../studio-contracts/docs/debug-execution-details.md)。改动只影响新采集的详情，历史记录不会重写或清除。恢复默认值也不会还原已经遮蔽的字段。

### 知识服务与平台的连接

知识服务使用独立的 Spring Boot 可执行包。部署时排除 `-fixtures.jar` 和 `-tests.jar`。工作台和 Agent 统一通过平台鉴权，知识服务保持内网访问。两端使用同一份独立生成的 `STUDIO_KNOWLEDGE_SERVICE_TOKEN`，允许 32 到 128 位无填充 Base64URL 字符。令牌分别通过各自的私密配置注入。平台缺失令牌时知识入口不可用。[本地预览](README.md#知识服务预览)由启动器管理该身份。

| 角色 | 配置 |
|---|---|
| 两端 | 共享 `STUDIO_KNOWLEDGE_PORT`，默认 18119。 |
| 平台 | `STUDIO_KNOWLEDGE_URL` 默认使用共享端口的回环 HTTP 地址。连接超时 `STUDIO_KNOWLEDGE_CONNECT_TIMEOUT_MS` 默认 3000，代理超时 `STUDIO_KNOWLEDGE_PROXY_TIMEOUT_MS` 默认 275000。跨主机部署使用 HTTPS，并通过 `STUDIO_KNOWLEDGE_TRUSTED_CALLBACK_ADDRESSES` 配置允许回调的直连 IP，以逗号分隔。 |
| 知识服务 | `STUDIO_KNOWLEDGE_BIND` 默认 `127.0.0.1`。回调地址 `STUDIO_PLATFORM_RESOURCE_URL` 默认 `http://127.0.0.1:18100`，跨主机使用 HTTPS。回调超时 `STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS` 默认 125000。加工线程数 `STUDIO_KNOWLEDGE_WORKERS` 默认 2，等待队列容量 `STUDIO_KNOWLEDGE_QUEUE` 默认 32。 |

### 知识库文件存储

平台通过现有对象存储连接读写 `STUDIO_KNOWLEDGE_BUCKET`。请单独创建私有桶并授权平台读写，不能复用平台资源桶。生产环境显式指定桶名，其他环境默认使用 `ai-studio-knowledge-<环境>`。原件、切片、配图、生成内容和向量均通过平台加密写入。知识服务和浏览器不会收到 MinIO 凭据。

### 知识库 Elasticsearch

只给 `knowledge` 配置 ES。没有 `STUDIO_KNOWLEDGE_ES_URL` 时不创建连接。预览可使用状态目录的 `preview-knowledge.env`（当前账号持有、权限 `0600`）。正式部署使用知识服务专属的私密环境或 `--env-file`。以下连接参数应在同一来源提供，启动器收到任一连接参数的环境覆盖时，会丢弃整组文件值，防止原凭据被发往另一台服务器。

| 连接参数 | 要求 |
| --- | --- |
| `STUDIO_KNOWLEDGE_ES_URL` | HTTPS 根地址，可带端口，不能包含用户信息、路径、查询或片段。仅非生产环境允许 `http://127.0.0.1`。禁用代理、重定向及自动重试。 |
| `STUDIO_KNOWLEDGE_ES_API_KEY` | 填写 ES 返回的编码值，不含 `ApiKey ` 前缀。也可改用 `STUDIO_KNOWLEDGE_ES_USER` 和 `STUDIO_KNOWLEDGE_ES_PASSWORD`，两种方式互斥。不要复用模型凭据。 |
| `STUDIO_KNOWLEDGE_ES_CA_FILE` | 可选的私有 X.509 CA 证书文件，最大 1 MiB，由知识服务运行账号持有，权限 `0400` 或 `0600`，禁止符号链接。仅该 ES 客户端信任指定证书链，仍校验主机名。 |

开发和测试环境可用 `STUDIO_KNOWLEDGE_ES_CERT_FILE` 固定目标 HTTPS 服务证书。该配置与 CA 文件互斥，生产环境禁止使用。

非敏感默认值在[知识服务配置](../studio-knowledge-java/src/main/resources/application.yaml)中。`STUDIO_KNOWLEDGE_ES_CONNECT_TIMEOUT_MS` 默认 3000，`STUDIO_KNOWLEDGE_ES_TIMEOUT_MS` 默认 15000，`STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES` 默认 2097152。`STUDIO_KNOWLEDGE_ES_INDEX_PREFIX` 默认为 `studio-knowledge`，测试和生产应分开前缀及账号。前缀最长 63 位，以小写字母或数字开头，后续可含下划线和连字符。每库使用独立索引 `<前缀>-v2-k<库摘要>-d<维度>`，库摘要为租户 ID、NUL 分隔符、知识库 ID 按 UTF-8 编码后的 SHA-256 十六进制值。旧的按维度共享索引不会被新代码读取，切换前缀或从 v1 升级后需按库重建。

部署目标需支持 [CJK 分析器](https://www.elastic.co/docs/reference/text-analysis/analysis-lang-analyzer)、[向量字段及模型所需维度](https://www.elastic.co/docs/reference/elasticsearch/mapping-reference/dense-vector)、[带前置过滤的顶层 kNN](https://www.elastic.co/docs/solutions/search/vector/knn) 和 [多路搜索](https://www.elastic.co/docs/api/elasticsearch/operation/operation-msearch)。给知识服务专属账号或 API Key 按下表分别授予[索引权限](https://www.elastic.co/docs/reference/elasticsearch/security-privileges)，将 `<前缀>` 换成当前环境的配置值。不要合并两组权限或授予集群管理权限。

| 索引范围 | 权限 | 用途 |
| --- | --- | --- |
| `<前缀>-v2-k*-d*` | `create_index`、`view_index_metadata`、`read`、`write`、`maintenance`、`delete_index` | [文档索引](../studio-knowledge-java/src/main/java/io/agentstudio/knowledge/elastic/ElasticIndex.java)按库和维度分开。批量写入等待刷新，替换版本时清理旧数据，删除整个知识库时删除其专属索引。 |
| `<前缀>-recall-v1-*` | `create_index`、`view_index_metadata`、`create_doc`、`read` | [召回记录](../studio-knowledge-java/src/main/java/io/agentstudio/knowledge/elastic/RecallIndex.java)按检索开始时间所在的北京时间自然月（`Asia/Shanghai`）分区，如 `studio-knowledge-recall-v1-2026-12`。首次写入时创建索引或检查已有映射，仅用[批量创建](https://www.elastic.co/docs/api/elasticsearch/operation/operation-bulk)追加记录，支持跨月查询。 |

月索引由同一环境的多个租户和空间共用。应用不会自动删除旧月份，保留期和清理由运维另行管理。请勿给知识服务授予月索引的 `write` 或 `delete_index`。未配置 ES 时，召回历史不可用。

**首次接入验证**

1. 使用知识服务身份调用 [`POST /_security/user/_has_privileges`](https://www.elastic.co/docs/api/elasticsearch/operation/operation-security-has-privileges)，按上表两行分别核对索引范围和权限。确认 `has_all_requested` 为 `true`，月索引的授权覆盖后续月份。健康检查不验证这些权限。
2. 用测试租户上传含有唯一检索词的文档。在「检索测试」确认关键词与向量两路均有结果，且可跳转原文。批量写入失败或超时后先核对该版本状态，勿将不完整的版本发布为可检索数据。文档索引的 `_source` 排除切片正文与向量，恢复时从平台原始文档重新加工。
3. 在同一空间打开「召回记录」，按知识库和时间筛选并查看本次详情。[平台异步写入](../studio-platform-java/src/main/java/io/agentstudio/platform/knowledge/KnowledgeRecords.java)，月索引使用 `refresh=false`，需等待 ES 自动刷新。若只能看到检索结果，检查平台的 `Knowledge recall` 告警和月索引权限。已丢失的记录不会自动补写，修正后重新发起检索验证。
4. 在另一空间确认看不到该条记录，另一个租户不能召回该文档。替换或删除测试文档后确认旧版本不可检索。

### 三底座会话隔离

`execution` 先按[存储说明](../docs/changes/2026-12-16-runtime-storage.md)配置独立 MySQL 8.0 和 Redis。通过私密文件路径注入 `STUDIO_RUNTIME_STORAGE_FILE` 和 `STUDIO_RUNTIME_REDIS_FILE`。平台只接收自己的 `STUDIO_PLATFORM_REDIS_FILE`。新平台使用网关的 `/cursor` 接口，排空旧实例后先升级网关再升级平台。回退先回平台，保留能识别已创建会话的执行服务。

测试环境直连云端时，私密文件填实际主机和端口，无需本机转发。仅在 `STUDIO_ENV=test` 下，网关可对 `studio_runtime_test` 使用 `sslMode=REQUIRED`，连接加密但不验证服务器身份。生产远程连接仍要求 `VERIFY_IDENTITY`。测试 Redis 端口无 TLS 时，平台和网关须分别指定非 `default` 的 ACL 账号，显式配置 `"tls": false` 和 `"allowPlaintextForTest": true`。此时 Redis 认证信息和命令明文传输，不能用于生产。

Pi 执行需要 [Pi SDK 安装步骤](../studio-agent-java/pi-native/README.md)。本机预览从 PATH 解析 Node，并检查模块内安装目录。其他部署仅向 runtime 设置绝对路径 `STUDIO_PI_NODE` 和 `STUDIO_PI_SDK_DIR`。未安装时目录标记不可用，不转交旧 Java Pi 实现。

按[执行时隔离合同](../studio-contracts/docs/execution-isolation-v1.md)统一配置平台与运行网关的 `STUDIO_SESSION_SANDBOX_MODE`。省略该项采用 `execution`，空值、未知值和模式不一致均拒绝。浏览器不能选择运行模式。

| 模式 | 对话运行位置 | 需要准备的沙箱资源 |
|---|---|---|
| `execution`（默认） | 网关会话以 `exec_` 开头。Harness 和 ADK 在 JVM 内执行，Pi 使用受控 Node 子进程，脚本仍由独立沙箱处理。多成员的路由和限制见[原生服务说明](#agentscope-原生能力)。 | 普通对话无需 Docker、会话服务、会话凭据或 worker 镜像。启用脚本时仅配置一次性脚本节点。 |
| `required` | 每个会话在专属容器内执行。会话以 `sbx_` 开头。 | 准备会话节点、独立凭据和获批 worker 镜像。脚本仍需单独授权和脚本镜像。 |
| `off` | 显式使用原生服务与原有集成配置。 | 关闭上述受控会话能力。禁止同时启用脚本沙箱或本机 Docker 测试。 |

要求整会话隔离的 Builder 必须使用 `required`。两种受控模式的运行网关都使用私有认证的 `/internal/isolated` 执行路径。集成文件只填服务源，路径由平台追加。身份、模式或节点不匹配时禁止回退到其他底座或宿主执行脚本。

从干净构建中一起发布运行网关主包和完整 `runtime-libs/`。默认模式须包含锁定版本的 `agentscope-harness-2.0.5.jar` 和 `agentscope-core-2.0.5.jar`，禁止混入旧版本或以工作容器镜像替代网关依赖。生产示例使用只读发布目录和服务专属的私密配置。默认配置启用三种底座。启用 Pi 时按[网关启动说明](../studio-agent-java/README.md#启动时选择底座)准备 Node.js 24.18、SDK、`STUDIO_PI_NODE` 和 `STUDIO_PI_SDK_DIR`。只需另外两种底座时设置 `STUDIO_AGENT_ENABLED_RUNTIMES=agentscope,google-adk`。

```sh
python3 studio-deploy/run_backend.py runtime --profile production --env-file /run/secrets/runtime.env -- java -cp 'studio-agent-java/target/studio-agent-java-0.1.0.jar:studio-agent-java/target/runtime-libs/*' io.agentstudio.agent.runtime.gateway.AgentRuntimeMain
```

| 调用方向 | 私密配置与地址 |
|---|---|
| 平台到运行网关 | 平台的 `STUDIO_OFFICIAL_INTEGRATION_FILE` 采用专用 JSON。将 `baseUrl`、`runtimeBaseUrl` 和平台的 `STUDIO_TRUSTED_GATEWAY_ORIGIN`、`STUDIO_TRUSTED_DATAPLANE_ORIGIN` 设为同一运行网关源。JSON 的 `token`、`internalToken` 分别对应运行网关的两项认证值。平台动态作用域可使用 `"scopes":[]`，固定资源来自平台时可使用 `"resources":{"models":[],"mcpBindings":[],"vaultIds":[]}`。 |
| 运行网关到会话节点 | 仅 `required` 模式在网关设置 `STUDIO_SESSION_SANDBOX_URL`，与会话节点共享 `STUDIO_SESSION_SANDBOX_TOKEN`。默认模式不给平台或网关注入这两项。 |
| 运行网关到平台与 MCP | 网关的 `STUDIO_PLATFORM_RESOURCE_URL` 和 `STUDIO_TRUSTED_PLATFORM_ORIGIN` 配置同一平台源。平台与网关共享 `STUDIO_PLATFORM_RESOURCE_TOKEN`。按实际授权设置 `STUDIO_MODEL_ALLOWED_ENDPOINTS` 和 `STUDIO_TRUSTED_MCP_ORIGIN`。 |
| 可选的 Skill 脚本 | 在平台、运行网关和脚本节点同时启用 `STUDIO_SKILL_SANDBOX_ENABLED=true`。运行网关与平台共享 `STUDIO_SKILL_EXECUTION_TOKEN`。平台单独设置 `STUDIO_SKILL_SANDBOX_POLICY_FILE`、`SKILL_SANDBOX_URL`，与脚本节点共享 `SKILL_SANDBOX_AUTH_KEY`。 |
| Skill 草稿调试 | 已登录、可编辑当前草稿的用户可直接使用工作空间的默认禁网沙箱。 |
| 个人对话 Python | 在工作台使用默认禁网沙箱。每轮权限由用户选择，详情见[对话脚本](../studio-contracts/docs/agent-python-v1.md)。 |

每种凭据单独生成，使用 32 至 4096 位可见 ASCII 字符。分服务注入，避免把整份私密文件交给多个进程。只允许 `127.0.0.1` 或 `localhost` 使用 HTTP。跨主机使用 HTTPS 并核对直连对端地址。网关和平台均无需 Docker socket。

在平台的策略文件中，将 `defaultSandboxPolicyId` 设为 `policies` 内一个固定环境的 `id`。该环境必须固定镜像摘要和超时、输出上限，设置 `network.mode=deny`、`allowedHosts=[]`、`maxRequests=0`。无效引用会阻止启动。重启平台后，所有已登录且有当前空间访问权的账号可使用这一环境，不需要填写 `draftGrants`、`pythonGrants` 或逐包 `approvals`。工作空间之间只复用环境参数，平台按租户和空间派生稳定的环境标识，原空间保持原标识。不同用户不共享草稿、文件和会话。草稿校验和正式包版本固定仍为必需步骤。

未指定默认环境的旧部署及其他专用环境保留原有显式限制。回退时先等待在途请求结束，恢复旧配置文件和程序包，再重启平台。修改镜像或限额前使用新的策略版本，已固定的旧版本不会自动替换。

在已准备测试数据库且端口空闲的独立预览环境中，运行 `python3 studio-deploy/local_stack.py start --components runtime,platform` 即可只启动这两个进程。启动器先检查网关 `/healthz` 报告的 `sessionIsolation`，与所选模式一致才启动平台。需使用受控模型、MCP 或前端时另外选择对应组件。未指定组件的完整启动会保留原有服务，受控模式另启动运行网关。预览启动器不会启动 Docker 或沙箱节点。

预览通过环境变量或状态目录中权限为 `0600` 的 `preview-sandbox.env` 提供模式、可选脚本配置和所需节点身份。两种受控模式都使用独立的 `preview-runtime-identity.json`，首次启动时生成。平台生成权限为 `0600` 的 `preview-isolated-integration.json`，两条路径固定到 `http://127.0.0.1:18108`，保留原有 `official-integration.json`。历史 `prepare_platform_execution.py` 用于准备原生服务的测试作用域，默认对话不使用该脚本。

生产容器使用 gVisor 的 `runsc` 和按摘要批准的镜像。仅在回环监听的开发或测试环境下，平台、运行网关与测试节点可显式设置 `STUDIO_SESSION_SANDBOX_LOCAL_DOCKER=true`，以本机 Docker 镜像 ID 验证流程。这不代表通过 gVisor 验收。

切换或回退前排空会话，记录原制品与配置，核对平台、网关、底座目录和新建会话的模式与身份。既有会话不得切换引擎或降级续聊。恢复原生服务时必须显式指定 `off`，停用脚本和本机 Docker 选项并恢复旧集成。删除模式配置会启用 `execution`。

### AgentScope 原生能力

新会话按[执行路由代码](../studio-platform-java/src/main/java/io/agentstudio/platform/execution/ExecutionRouting.java)和[策略校验](../studio-platform-java/src/main/java/io/agentstudio/platform/validation/RuntimePolicy.java)选择主执行路径。默认 `execution` 模式下，受支持的多角色编排使用运行网关。旧固定记忆绑定等不支持的定义需要先调整，配置原生连接不会让校验失败的会话自动改道。

以下配置用于维护需要官方服务的历史 `runner=managed` 会话和相应预览环境。仅在 `execution` 模式下按需接入该辅助连接。显式 `off` 模式使用独立的原生主连接，见上表。

#### 手动配置

1. 保留平台的 `STUDIO_OFFICIAL_INTEGRATION_FILE` 和主网关信任设置。仅在平台设置 `STUDIO_AGENT_NATIVE_INTEGRATION_FILE`，指向单独的私有 JSON 文件，最大 64 KiB。必填字段为 `baseUrl`（官方网关）、`runtimeBaseUrl`（官方数据面）、`token`（独立的官方服务身份）和 `internalToken`（与官方内部服务匹配）。只允许额外提供空数组 `scopes`。预先为专用非管理员账号分配全局角色 `user`，按需授予 `default` 租户下对应共享命名空间的 `developer` 角色。命名空间取 `studio-` 加 `tenantId/workspaceId/userId` 的 UTF-8 SHA-256 小写十六进制前 48 位。运行账号不创建命名空间。
2. 非回环地址必须使用 HTTPS，分别在平台固定 `STUDIO_TRUSTED_NATIVE_GATEWAY_ORIGIN` 和 `STUDIO_TRUSTED_NATIVE_DATAPLANE_ORIGIN`。两个地址都不得指向主运行网关。所有原生设置都省略时，普通对话仍可用。配置不完整、重复使用凭据或来源校验失败会阻止启动。
3. 在平台设置独立的 `STUDIO_AGENT_NATIVE_RESOURCE_TOKEN`，在官方数据面将同一值注入 `STUDIO_PLATFORM_RESOURCE_TOKEN`，授权模型与知识回调。仅当平台启用本轮沙箱工具时还可兑换当前会话授权，不能直接访问文件、脚本或沙箱服务。保留平台与运行网关原有的 `STUDIO_PLATFORM_RESOURCE_TOKEN`。各凭据均使用独立生成的 32 到 4096 个可见 ASCII 字符。只向对应服务注入所需配置。
4. 确认官方数据面已应用[对应补丁](../studio-agent-java/patches/)、重新构建并加载匹配的插件后，再按需启用平台开关。固定主从团队需要补丁 0005 和 `STUDIO_FIXED_TEAM_ENABLED=true`。单人固定只读记忆需要补丁 0007 和 `STUDIO_FIXED_MEMORY_ENABLED=true`。高级策略需要相应扩展及 `STUDIO_EXECUTION_STRATEGIES_ENABLED=true`。原生连接不会自动开启这些功能，也不会改变 `STUDIO_CONFIRM_TEAM_DELEGATION`。

本机手动接入时，在私有的 `.local/v2-runtime/service-identity.json` 中单独提供 `runtimeAgentScopeToken` 和 `nativeResourceToken`，保留与官方服务匹配的 `internal`。通过权限为 `0600` 的 `preview-sandbox.env` 或同名环境变量，将 `STUDIO_AGENT_NATIVE_INTEGRATION_FILE` 设为 `.local/v2-runtime/preview-native-integration.json` 的绝对路径。平台启动器只向该路径写入权限为 `0600` 的连接文件，固定到 `127.0.0.1` 的 18104 和 18102。旧的 `official-integration.json` 含有管理员身份，禁止借用。

#### 本机测试预览工具

仅在本机隔离测试栈用 [native_preview.py](native_preview.py)，与上述手动身份二选一。禁止用于生产。先准备已初始化的 MySQL 8.0 `agent_studio_test` 和官方 PostgreSQL `agent_studio_v2_test`、JDK 23、Maven 本地缓存中的 Connector/J 9.3.0，以及 `.local/v2-runtime/` 下权限为 `0600` 的 `connections.json` 和 `service-identity.json`。保持 `execution` 模式。完整预览需要 `control,data,scheduler,gateway,runtime,platform`，授权前确保控制面和官方网关可用。以下命令在 `project/` 下按需执行。

| 命令 | 作用与边界 |
|---|---|
| `python3 studio-deploy/native_preview.py check` | 只读查询测试 MySQL 中已有有效智能体的启用成员、租户和空间。去重后超过 100 个作用域会中止。统计时另含受控测试作用域。只报告数量，不调用官方 API、不授予权限。 |
| `python3 studio-deploy/native_preview.py sync` | 首次启用或新增所有者时执行。用临时管理员会话预置专用普通账号和对应的命名空间授权，保留其他成员，不回收旧授权。注销本次管理会话，再用运行账号逐个核验访问权限。成功后保存专用账号、租约、连接文件和启用标记。创建结果未知时保留待核实账号，先核对官方状态，禁止删除文件后重建。 |
| `python3 studio-deploy/native_preview.py renew` | 已有租约时用同一普通账号重新登录，复核受控作用域，保留模型回调身份。不重新扫描 MySQL，不增加空间授权。官方 2.0.5 登录令牌有效期为 7 天，需在到期前主动续签。 |

首次启用前先排空相关请求。仅当对应进程已停止时，执行 `python3 studio-deploy/local_stack.py start --components data,platform`。若已运行，先用同一组件列表执行 `stop`，通过 `status` 确认退出，再启动。启用标记 `preview-native.enabled` 只让平台与数据面加载专用配置，平台默认开启固定团队和高级策略，可用上述开关显式关闭。记忆、委派确认及沙箱权限保持独立。

平台首次使用原生账号时通过 `/api/auth/me` 核验身份。完成首次核验后，支持原路径、同属主、权限 `0600` 的连接文件原子替换，仅允许同一账号更新 `token`。后续请求会核验新令牌，其他字段和服务地址必须保持一致。首次核验前已换令牌、切换账号或调整地址时需重载平台，内部凭据或回调授权变化时同步重载数据面。不要重放失败后结果不明的消息。

停用前先排空原生会话。工具模式将 `preview-native.enabled` 移出原路径，停用期间不要执行 `renew` 或 `sync`，两者成功后都会重新写入启用标记。手动模式撤下原生连接配置。按上述方式重启数据面和平台。停用后保留历史记录，现有原生会话不可转由普通网关续聊。如需注销账号会话或撤销授权，另在官方服务处理。

验收时分别核对新建的网关会话前缀 `exec_` 与既有 `runner=managed` 会话的原路恢复。本机预览通过 `native_preview.py` 启用时，平台默认启用 `STUDIO_AGENT_NATIVE_TOOLS=true`。手动部署默认关闭。先加载含 NativeToolsMiddleware 的官方数据面插件，再打开平台开关并重启平台。关闭时先排空运行，在平台设置同名开关为 false 后重启。保留旧会话与服务端历史，不切换底座。

文件需要已配置的对象存储。历史原生团队执行脚本 Skill 或 Python 时还需核对当前会话授权。平台、原生服务、普通网关与沙箱节点分开鉴权。详见[隔离合同](../studio-contracts/docs/execution-isolation-v1.md)。

### 预览隔离与服务地址

`local_stack.py` 使用各自的 test 配置、固定的回环监听地址和组件白名单。平台单独获得 MySQL 连接配置。控制面使用独立 DSN，数据面和调度器使用 dp schema。Web 仅获得受控平台身份文件，H5 和测试工具不继承数据库或控制面凭据。预览环境允许保留平台专属连接池、网卡与功能开关。已运行的进程需要后续正常重启才会加载新环境。该进程环境隔离不替代操作系统文件权限和独立运行账户。

生产环境使用专用内部网络，按实际部署地址覆盖允许的源。平台集成文件的 `baseUrl` 和 `runtimeBaseUrl` 分别对应 `STUDIO_TRUSTED_GATEWAY_ORIGIN`、`STUDIO_TRUSTED_DATAPLANE_ORIGIN`。`STUDIO_MCP_MANAGEMENT_URL` 与 `STUDIO_TRUSTED_MCP_ORIGIN` 对应。数据面的 `STUDIO_PLATFORM_RESOURCE_URL` 与 `STUDIO_TRUSTED_PLATFORM_ORIGIN` 对应。每个配置都只接受 HTTP(S) 源，不允许附带账号、路径、查询参数或片段。缺少专用允许项时仅接受本机回环地址。

平台模型凭据接口同时检查服务令牌及直接连接的对端地址。使用数据面直连平台，经过额外代理或 NAT 时需先验证真实对端。不要通过转发请求头放宽鉴权。内部示例使用私网 HTTP，跨主机时应配置受保护的传输。平台镜像引入和静态检查代码一致的 Ruff 0.14.3，上传的脚本不会由平台执行。

## 镜像

| 目标 | 构建命令 |
|---|---|
| Java 平台 | `docker build -f studio-platform-java/Dockerfile -t studio-platform:0.1.0 .` |
| Java 知识服务 | `docker build -f studio-knowledge-java/Dockerfile -t studio-knowledge:0.1.0 .` |
| Java 评测 | `docker build -f studio-eval-java/Dockerfile -t studio-eval:0.1.0 .` |
| Java 观测 | `docker build -f studio-observability/Dockerfile -t studio-observability:0.1.0 .` |
| Java MCP | `docker build -f studio-mcp/Dockerfile -t studio-mcp:0.1.0 .` |
| 三底座运行网关 | `docker build -f studio-agent-java/Dockerfile --target runtime -t studio-agent-runtime:0.1.0 .` |
| 官方 AgentScope 四组件 | `for role in control dataplane scheduler gateway; do docker build -f studio-agent-java/Dockerfile --target "$role" -t "studio-agent-$role:0.1.0" . || break; done` |
| 沙箱 broker / guest | `docker build -t studio-sandbox:0.1.0 studio-sandbox` 和 `docker build -f studio-sandbox/Dockerfile.guest -t studio-skill-guest:0.1.0 studio-sandbox` |

以下 MCP 示例先加载公开 profile，再从仓库外的私密 env 文件注入 `STUDIO_MCP_JDBC_URL`、`STUDIO_MCP_JDBC_USER`、`STUDIO_MCP_JDBC_PASSWORD`、`STUDIO_MCP_NODE_ID` 与 `STUDIO_MCP_MIGRATION_SHA256`。MySQL 账本须已完成[初始化与核验](#数据库准备)。容器环境可由 Docker 管理员读取，应限制引擎访问和诊断信息导出。

```sh
docker run --rm --name studio-mcp -p 127.0.0.1:18105:18105 \
  --env-file studio-mcp/config/production.env \
  --env-file /srv/agent-studio/secrets/mcp/production.env \
  --mount type=bind,src=/srv/agent-studio/secrets/mcp/mcp.json,dst=/run/secrets/mcp.json,readonly \
  studio-mcp:0.1.0
```

挂载目录需分别授予镜像用户的读写权限（Java 与沙箱 broker 默认 UID 10001）。生产 profile 采用平台和各组件的内部服务名，部署方提供私有网络和域名解析。镜像首次构建需要访问锁定的上游源码和依赖库。对外交付应记录构建镜像的实际 digest。

沙箱 broker 使用专用 Linux 节点的 Docker CLI 与 runsc。容器化 broker 需要可访问该节点的引擎，并将任务临时目录用**同一绝对路径**挂载到 broker 与宿主，由 `TMPDIR` 指定。guest 不获得 Docker socket 或私密环境。节点未配置时执行器拒绝任务。

## 历史服务和回退

旧 Node API、Worker 和 Python Runtime 的命令仅适用于含 `studio/` 的历史版本。切换部署前须核对旧执行合同、沙箱授权回调与历史 Python 会话，排空队列并验证恢复。不要将本地目录的移除作为线上退役依据。根目录历史部署入口已停用。

先停止接入新流量，排空在途调用，确认新写数据与旧版结构兼容。按服务恢复上一份验证通过的制品和环境文件，保留业务库、MCP 操作账本、密钥及对象存储。存在不兼容迁移时须按对应模块的恢复步骤还原数据并核验一致性，再按依赖顺序启动并完成[上线验证](README.md#上线验证与回退)。
