# 后端构建与运行

以下命令从仓库根目录 `project/` 执行。常规 Java 构建使用仓库的 Maven Wrapper（3.9.11，下载包校验 SHA-256）。Java 模块编译目标为 17，本机验证使用 JDK 23。构建所用 JDK 由 `JAVA_HOME` 指定。

## Java 工程

```sh
./mvnw clean verify
./mvnw -pl studio-platform-java -am clean verify
./mvnw -pl studio-agent-java -am clean verify
./mvnw -pl studio-mcp -am clean verify
```

根 POM 负责模块顺序、依赖版本、编译目标、测试插件及可执行 JAR 打包规则。子 POM 声明业务依赖、资源、入口或 SPI 扩展。目标产物在各模块 `target/`。第一次从旧布局构建请使用 `clean`，避免旧包的 class 残留。

| 模块 | 源码和运行边界 |
|---|---|
| studio-platform-java | `bootstrap` 装配工作台，`config` 管理连接配置，`http` 负责请求入口，`identity` 处理身份，`applications` 保存应用与版本，`execution` 对接运行服务，`channels` 处理消费渠道，`models` 处理模型操场，`resources` 管理资源，`persistence` 和 `storage` 提供数据访问和文件加密。MySQL 与 MinIO 沿用现有归属。 |
| studio-agent-java | `runtime` 是三底座运行网关。默认在进程内运行 AgentScope Harness、Pi 或 Google ADK。`model` 还提供原生服务使用的官方 SPI。Dockerfile 提供运行网关和原生服务的独立构建目标。 |
| studio-mcp | `config` 加载策略，`http` 提供管理及消费入口，`gateway` 实现工具发现与调用，`identity` 绑定范围，`audit` 保存幂等调用记录。账本目录需持久化，单个账本由一个服务实例写入。 |
| studio-sandbox | Python broker 按需承载一次性脚本或整会话容器。默认普通对话无需部署该节点。参见[节点运维说明](../studio-sandbox/OPERATIONS.md)。 |
| studio-observability | [独立 MySQL 观测库](../studio-observability/README.md)，仅在空库显式建表。采集、只读评测和告警管理使用独立凭据。平台通过签名 HTTP 查询，禁止将观测 DDL 加入平台迁移。 |
| studio-contracts | 发布 Java JAR 和语言无关合同，通过 Reactor 作为依赖构建。 |

### Java 平台

[运行与验证记录](../docs/changes/2026-12-13-platform-boot.md)包括 Boot 可执行包标识、线程池、日志与回退。预览启动前检查实际包和固定副本，拒绝仍指向旧 Main 的产物。切换库前另读 [MySQL 8.0 演练步骤](../docs/changes/2026-12-13-mysql8-exercise.md)。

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

发布前在最终工作副本重新构建 Web 和 H5 再执行检查。`--include-dist` 只检查已存在的产物。业务数据的离线校验、授权和回退见[凭据与迁移操作记录](../docs/changes/2026-12-14-credential-storage.md)。评测与观测均在仓库根目录指定各自的 Dockerfile 构建，镜像只复制父 POM、本模块 POM 和主代码，凭据在部署时注入。

### 平台装配

- `bootstrap.PlatformApplication` 管理启动与关闭，`WorkbenchModules` 一次性装配业务处理器。
- `http.WorkbenchApi` 分派独立的消费渠道、会话、工作台和资源路由。登录、租户和用户资料由 `identity.AccountApi` 负责。
- `context` 放置身份标识，`transport` 提供请求响应类型，`validation` 和 `parameters` 处理标识、版本及参数校验。资源事务通过 `ResourceMutations` 复用。`compilation` 负责固化后定义的编译。
- MCP 的 `protocol` 提供错误和字段检查，`gateway` 管理绑定和调用。`http.ManagementCalls` 处理正式的工具调试接口，应随服务一起打包。

## 环境选择

每个服务的 `config/` 提供 `development.env`、`test.env`、`production.env`。官方组件按角色在 `studio-agent-java/config/<role>/` 分开配置。环境文件使用 UTF-8 的 `KEY=value`，值按字面读取，允许包含等号。私密配置存放在仓库外，通过环境或只读文件挂载注入。账户、资产、官方集成和 MCP 仍支持原有的服务专属 JSON 契约。

本地启动器优先级为进程环境、指定的私密 env 文件、版本化环境配置。可用 `STUDIO_ENV` 或 `--profile` 选择配置，缺省为 development。

```sh
python3 studio-deploy/run_backend.py platform --profile development --env-file /run/secrets/platform.env -- java -Djava.awt.headless=true -jar studio-platform-java/target/studio-platform-java-0.1.0.jar
python3 studio-deploy/run_backend.py mcp --profile test --env-file /run/secrets/mcp.env -- java -jar studio-mcp/target/studio-mcp-0.1.0.jar
(cd studio-sandbox && uv sync --frozen && uv run --frozen pytest -q)
```

| 服务 | 部署时提供 | 状态与存储 |
|---|---|---|
| platform | `STUDIO_MYSQL_URL/USER/PASSWORD`、`STUDIO_ACCOUNT_CONFIG_FILE`。默认还需下文的运行网关集成文件和专用认证。按功能提供 `STUDIO_ASSET_CONFIG_FILE`、`STUDIO_MCP_MANAGEMENT_URL` 及对应服务令牌。 | 默认本地端口 18100，`GET /healthz`。生产固定模型由平台正式库保存、内部服务按指纹读取。生成资产目录按实例持久化。 |
| mcp | `STUDIO_MCP_CONFIG_FILE` 指向私有 JSON；结构示例为 `studio-mcp/config/service.example.json`。消费身份、平台管理令牌、工具批准名单按环境提供。 | 18105，`GET /healthz`。生产使用专用 MySQL 账本，旧目录仅用于受控迁移。 |
| control | 独立 PostgreSQL 的 `AISTIO_PRODUCT_DSN`、`AISTIO_STORAGE_DSN`（rt schema）、JWT/内部令牌、稳定的 vault 密钥。首次建立管理员身份时提供受保护的 bootstrap 设置。 | 18101，`/healthz`；持久化 `/data/workspaces`、`/data/artifacts`。官方控制面会运行自身迁移，首次启动须按数据库变更流程批准。 |
| dataplane、scheduler | `BUILDER_DB_URL/USER/PASSWORD`（dp schema）、`BUILDER_JWT_SECRET`、`BUILDER_INTERNAL_TOKEN`。数据面与控制面共享同一把 vault 密钥。数据面读取已固定模型时还需要 `STUDIO_PLATFORM_RESOURCE_TOKEN`。 | 18102、18103，`/actuator/health`。环境配置使用 schema validate。 |
| gateway | 配置 control、dataplane、scheduler 三个上游组件地址。预览网关不注入数据库、签名和 vault 凭据。 | 18104，`/actuator/health`。 |
| runtime | 独立的三底座运行网关。使用 `studio-agent-java/config/runtime` 配置，用不同的 `STUDIO_AGENT_RUNTIME_TOKEN` 和 `STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN` 认证平台。 | 18108，`/healthz` 的 `sessionIsolation` 报告当前会话模式。 |
| eval | Java 评测使用 `STUDIO_EVAL_DB_URL`、`STUDIO_EVAL_DB_USER`、`STUDIO_EVAL_DB_PASSWORD`、`STUDIO_EVAL_AUTH_TOKEN_SHA256` 和独占节点号。生产代理按[接入要求](../studio-eval-java/README.md)传递身份。 | 18117，`/readyz`。独立评测库，生产关闭自动建表。 |
| observability | Java 观测使用 `STUDIO_OBS_DB_URL`、`STUDIO_OBS_DB_USER`、`STUDIO_OBS_DB_PASSWORD` 和独占节点号。查询代理与采集凭据隔离。 | 独立观测库，生产校验服务器证书、表结构并开启个人信息脱敏。 |
| sandbox | [会话与脚本节点配置](../studio-sandbox/OPERATIONS.md#节点配置)。仅旧版脚本路径使用 `SKILL_SANDBOX_CONTROL_PLANE_URL`。 | 8092，`/health/live`。仅整会话模式使用需认证的 `/internal/sandbox/ready`。生产容器依赖专用 Linux 节点、runsc 和按 digest 批准的镜像。 |

平台和数据面均不得回读本地模型目录。平台和数据面使用匹配的 `STUDIO_PLATFORM_RESOURCE_TOKEN`，数据面通过 `STUDIO_PLATFORM_RESOURCE_URL` 访问内部接口。仅官方控制面与数据面按要求共享 `/data/workspaces`。不要把管理端口、内部取密接口或数据库暴露到公网。

生产使用 `STUDIO_ENV=production`，平台还需要 `STUDIO_SNOWFLAKE_NODE`、`STUDIO_RESOURCE_KEY_FILE`、`STUDIO_MODEL_ALLOWED_ORIGINS` 和 MySQL 专用账号，JDBC 使用 `sslMode=VERIFY_IDENTITY`。默认仅回环可进入业务接口。反向代理通过 `STUDIO_TRUSTED_INGRESS_ADDRESSES` 填写逗号分隔的实际直连 IP。禁止使用转发头代替来源校验。独立管理域名、访问控制和公网限速由入口层实施，见[凭据与存储变更](../docs/changes/2026-12-14-credential-storage.md)。

### 三底座会话隔离

按[执行时隔离合同](../studio-contracts/docs/execution-isolation-v1.md)统一配置平台与运行网关的 `STUDIO_SESSION_SANDBOX_MODE`。省略该项采用 `execution`，空值、未知值和模式不一致均拒绝。浏览器不能选择运行模式。

| 模式 | 对话运行位置 | 需要准备的沙箱资源 |
|---|---|---|
| `execution`（默认） | 三套底座在运行网关进程内执行。会话以 `exec_` 开头，沿用所有者、固定底座和工具授权校验。各会话共享网关进程及其网络权限。 | 普通对话无需 Docker、会话服务、会话凭据或 worker 镜像。启用脚本时仅配置一次性脚本节点。 |
| `required` | 每个会话在专属容器内执行。会话以 `sbx_` 开头。 | 准备会话节点、独立凭据和获批 worker 镜像。脚本仍需单独授权和脚本镜像。 |
| `off` | 显式使用原生服务与原有集成配置。 | 关闭上述受控会话能力。禁止同时启用脚本沙箱或本机 Docker 测试。 |

要求整会话隔离的 Builder 必须使用 `required`。两种受控模式都使用私有认证的 `/internal/isolated` 执行路径。集成文件只填服务源，路径由平台追加。身份、模式或节点不匹配时禁止回退到其他底座或宿主执行脚本。

从干净构建中一起发布运行网关主包和完整 `runtime-libs/`。默认模式须包含锁定版本的 `agentscope-harness-2.0.5.jar` 和 `agentscope-core-2.0.5.jar`，禁止混入旧版本或以工作容器镜像替代网关依赖。生产示例使用只读发布目录和服务专属的私密配置。

```sh
python3 studio-deploy/run_backend.py runtime --profile production --env-file /run/secrets/runtime.env -- java -cp 'studio-agent-java/target/studio-agent-java-0.1.0.jar:studio-agent-java/target/runtime-libs/*' io.agentstudio.agent.runtime.gateway.AgentRuntimeMain
```

| 调用方向 | 私密配置与地址 |
|---|---|
| 平台到运行网关 | 平台的 `STUDIO_OFFICIAL_INTEGRATION_FILE` 采用专用 JSON。将 `baseUrl`、`runtimeBaseUrl` 和平台的 `STUDIO_TRUSTED_GATEWAY_ORIGIN`、`STUDIO_TRUSTED_DATAPLANE_ORIGIN` 设为同一运行网关源。JSON 的 `token`、`internalToken` 分别对应运行网关的两项认证值。平台动态作用域可使用 `"scopes":[]`，固定资源来自平台时可使用 `"resources":{"models":[],"mcpBindings":[],"vaultIds":[]}`。 |
| 运行网关到会话节点 | 仅 `required` 模式在网关设置 `STUDIO_SESSION_SANDBOX_URL`，与会话节点共享 `STUDIO_SESSION_SANDBOX_TOKEN`。默认模式不给平台或网关注入这两项。 |
| 运行网关到平台与 MCP | 网关的 `STUDIO_PLATFORM_RESOURCE_URL` 和 `STUDIO_TRUSTED_PLATFORM_ORIGIN` 配置同一平台源。平台与网关共享 `STUDIO_PLATFORM_RESOURCE_TOKEN`。按实际授权设置 `STUDIO_MODEL_ALLOWED_ENDPOINTS` 和 `STUDIO_TRUSTED_MCP_ORIGIN`。 |
| 可选的 Skill 脚本 | 在平台、运行网关和脚本节点同时启用 `STUDIO_SKILL_SANDBOX_ENABLED=true`。运行网关与平台共享 `STUDIO_SKILL_EXECUTION_TOKEN`。平台单独设置 `STUDIO_SKILL_SANDBOX_POLICY_FILE`、`SKILL_SANDBOX_URL`，与脚本节点共享 `SKILL_SANDBOX_AUTH_KEY`。 |
| Skill 草稿调试 | 复用脚本节点。平台策略文件的 `draftGrants` 可按用户和禁网策略版本授权反复试跑，默认无授权。详见[智能创建和调试](../docs/changes/2026-12-16-skill-builder-live.md)。 |
| 个人对话 Python | 复用上述隔离节点，在平台策略文件的 `pythonGrants` 中单独授权到用户和禁网策略版本。见[对话脚本、验证与回退](../docs/changes/2026-12-15-agent-python.md)。 |

每种凭据单独生成，使用 32 至 4096 位可见 ASCII 字符。分服务注入，避免把整份私密文件交给多个进程。只允许 `127.0.0.1` 或 `localhost` 使用 HTTP。跨主机使用 HTTPS 并核对直连对端地址。网关和平台均无需 Docker socket。

脚本策略文件是部署方审核的 JSON，必填数组为 `policies` 和 `approvals`。可选的 `draftGrants` 和 `pythonGrants` 数组分别控制个人草稿调试和对话脚本，条目各含 `policyVersionId`、`userId`，两者均不授予发布权限。策略沿用 Skill 沙箱策略结构，绑定租户、工作区、固定镜像、运行限额和禁网策略 `network.mode=deny`。每条正式包审批包含 `policyVersionId`、`userId`、`packageHash` 和 `entrypoint`。使用已保存的包哈希和已审阅的 Python 入口，变更后重新审批并加载配置。仅支持已批准的单 Agent 脚本。平台按会话身份和冻结版本复核，每次交由独立脚本任务执行，结果未知时不自动重试。

在已准备测试数据库且端口空闲的独立预览环境中，运行 `python3 studio-deploy/local_stack.py start --components runtime,platform` 即可只启动这两个进程。启动器先检查网关 `/healthz` 报告的 `sessionIsolation`，与所选模式一致才启动平台。需使用受控模型、MCP 或前端时另外选择对应组件。未指定组件的完整启动会保留原有服务，受控模式另启动运行网关。预览启动器不会启动 Docker 或沙箱节点。

预览通过环境变量或状态目录中权限为 `0600` 的 `preview-sandbox.env` 提供模式、可选脚本配置和所需节点身份。两种受控模式都使用独立的 `preview-runtime-identity.json`，首次启动时生成。平台生成权限为 `0600` 的 `preview-isolated-integration.json`，两条路径固定到 `http://127.0.0.1:18108`，保留原有 `official-integration.json`。历史 `prepare_platform_execution.py` 用于准备原生服务的测试作用域，默认对话不使用该脚本。

生产容器使用 gVisor 的 `runsc` 和按摘要批准的镜像。仅在回环监听的开发或测试环境下，平台、运行网关与测试节点可显式设置 `STUDIO_SESSION_SANDBOX_LOCAL_DOCKER=true`，以本机 Docker 镜像 ID 验证流程。这不代表通过 gVisor 验收。

切换或回退前排空会话，记录原制品与配置，核对平台、网关、底座目录和新建会话的模式与身份。既有会话不得切换引擎或降级续聊。恢复原生服务时必须显式指定 `off`，停用脚本和本机 Docker 选项并恢复旧集成。删除模式配置会启用 `execution`。

### 预览隔离与服务地址

`local_stack.py` 使用各自的 test 配置、固定的回环监听地址和组件白名单。平台单独获得 MySQL 连接配置。控制面使用独立 DSN，数据面和调度器使用 dp schema。Web 仅获得受控平台身份文件，H5 和测试工具不继承数据库或控制面凭据。预览环境允许保留平台专属连接池、网卡与功能开关。已运行的进程需要后续正常重启才会加载新环境。该进程环境隔离不替代操作系统文件权限和独立运行账户。

生产环境使用专用内部网络，按实际部署地址覆盖允许的源。平台集成文件的 `baseUrl` 和 `runtimeBaseUrl` 分别对应 `STUDIO_TRUSTED_GATEWAY_ORIGIN`、`STUDIO_TRUSTED_DATAPLANE_ORIGIN`。`STUDIO_MCP_MANAGEMENT_URL` 与 `STUDIO_TRUSTED_MCP_ORIGIN` 对应。数据面的 `STUDIO_PLATFORM_RESOURCE_URL` 与 `STUDIO_TRUSTED_PLATFORM_ORIGIN` 对应。每个配置都只接受 HTTP(S) 源，不允许附带账号、路径、查询参数或片段。缺少专用允许项时仅接受本机回环地址。

平台模型凭据接口同时检查服务令牌及直接连接的对端地址。使用数据面直连平台，经过额外代理或 NAT 时需先验证真实对端。不要通过转发请求头放宽鉴权。内部示例使用私网 HTTP，跨主机时应配置受保护的传输。平台镜像引入和静态检查代码一致的 Ruff 0.14.3，上传的脚本不会由平台执行。

## 镜像

| 目标 | 构建命令 |
|---|---|
| Java 平台 | `docker build -f studio-platform-java/Dockerfile -t studio-platform:0.1.0 .` |
| Java MCP | `docker build -f studio-mcp/Dockerfile -t studio-mcp:0.1.0 .` |
| 三底座运行网关 | `docker build -f studio-agent-java/Dockerfile --target runtime -t studio-agent-runtime:0.1.0 .` |
| 官方 AgentScope 四组件 | `for role in control dataplane scheduler gateway; do docker build -f studio-agent-java/Dockerfile --target "$role" -t "studio-agent-$role:0.1.0" . || break; done` |
| 沙箱 broker / guest | `docker build -t studio-sandbox:0.1.0 studio-sandbox` 和 `docker build -f studio-sandbox/Dockerfile.guest -t studio-skill-guest:0.1.0 studio-sandbox` |

运行镜像时先加载公开 profile，再加载目标环境的私密配置。例如：

```sh
docker run --rm --name studio-mcp -p 127.0.0.1:18105:18105 \
  --env-file studio-mcp/config/production.env \
  --mount type=bind,src=/run/secrets/mcp.json,dst=/run/secrets/mcp.json,readonly \
  --mount type=volume,src=studio-mcp-ledger,dst=/var/lib/studio \
  studio-mcp:0.1.0
```

挂载目录需分别授予镜像用户的读写权限（Java 与沙箱 broker 默认 UID 10001）。生产 profile 采用平台和各组件的内部服务名，部署方提供私有网络和域名解析。镜像首次构建需要访问锁定的上游源码和依赖库。对外交付应记录构建镜像的实际 digest。

沙箱 broker 使用专用 Linux 节点的 Docker CLI 与 runsc。容器化 broker 需要可访问该节点的引擎，并将任务临时目录用**同一绝对路径**挂载到 broker 与宿主，由 `TMPDIR` 指定；guest 不获得 Docker socket 或私密环境。节点未配置时执行器拒绝任务。

## 历史服务和回退

旧 Node API、Worker 和 Python Runtime 的命令仅适用于含 `studio/` 的历史版本。切换部署前须核对旧执行合同、沙箱授权回调与历史 Python 会话，排空队列并验证恢复。不要将本地目录的移除作为线上退役依据。根目录历史部署入口已停用。

本次整理未包含数据库迁移。回退应用时使用对应服务上一份验证通过的制品和环境文件，保留业务库、MCP 操作账本和对象存储，再检查相应健康端点。
