# Agent Studio 部署手册

在包含 `pom.xml`、`mvnw`、`dev` 和 `studio-deploy/` 的源码根目录执行本手册中的命令。先根据目标选择入口。

| 目标 | 入口与范围 |
|---|---|
| 准备发布源码或制品 | [开源发布检查](RELEASE.md)。导出无历史源码、核对共享依赖并生成 Java 第三方声明。 |
| Windows 或 macOS 首次启动 | [本地安装与开发](LOCAL_DEV.md)。用 JDK、MySQL 8、Node.js 和 pnpm 启动平台、知识服务和工作台。上传文档另配对象存储，运行 Agent 时再准备网关专库和 Redis。 |
| 手动部署独立进程 | [后端构建与运行](BACKENDS.md)。按需装配平台、执行网关和可选模块。下文 shell 示例使用 POSIX 终端。 |
| 在一台主机上部署含评测和知识库的后端 | [四服务 Compose](#评测链路的容器配置)。需预先配置外部存储、服务身份和 HTTPS 入口，另行发布前端。 |
| 维护已有共享预览 | [独立 Java 平台与工作台](#独立-java-平台与工作台)。依赖已有的测试库、构建结果和私有预览目录。 |

## 部署顺序

1. 记录要发布的版本、依赖锁文件、各服务制品校验值、对应配置版本和回退版本。升级前备份业务库、事件分库、网关数据、对象存储及对应密钥，确认能还原。密钥与数据备份分开保管。
2. 按[数据库准备](BACKENDS.md#数据库准备)建立所需库，核对已有库版本。先完成账号开通、存储授权、服务间令牌配对及证书信任。通用启动不会代为迁移业务库、创建平台管理员或创建桶。
3. 采用独立进程或下文的 Compose 部署后端。使用 systemd 时分别设置运行账号、`WorkingDirectory`、`ExecStart` 和私有 `EnvironmentFile`，配置路径以服务进程可见的绝对路径为准。
4. 按[前端发布](#前端发布)部署工作台和可选的独立 H5。通过 HTTPS 入口转发平台业务请求，保留流式响应。仅对外开放应用所需路由，禁止转发内部取密、管理及服务间接口。登录来源与 HTTPS 域名需一致。
5. 先用隔离空间执行[上线验证](#上线验证与回退)，通过后再切换用户流量。

旧根部署入口保留退出码 64 的保护。历史版本的 `studio/` 启动说明和远程部署脚本不适用于当前工程。本地可用 `node --test studio-deploy/tests/legacy-entry.test.mjs` 验证保护。现有进程与队列须单独协调交接，远程测试也要通过隔离和 TLS 检查。

## 前端发布

[工作台](../studio-web/README.md)使用 Node.js 24.18.x（也支持 22.22 及以上的 22.x 或 26 及以上版本）和 pnpm 10.32.0。发布 `studio-web/dist/`，浏览器通过工作台同源入口访问平台。若要内嵌 H5，先在构建环境中设置公开的 `VITE_STUDIO_H5_URL`。所有前端构建变量均应视为公开信息。

```sh
(cd studio-web && pnpm install --frozen-lockfile && pnpm build)
```

[独立 H5](../studio-mobile/README.md#生产反向代理)生产部署使用 Node.js 22.18 及以上，先配置构建变量 `VITE_STUDIO_PARENT_ORIGINS`、运行变量 `STUDIO_PARENT_ORIGINS`、`STUDIO_MOBILE_API_TARGET` 和平台的 `STUDIO_MOBILE_AUDIENCE_ORIGINS`。保留 Node 入口、引用的源码和构建结果，通过 HTTPS 反向代理转发到 Node 服务。仅托管 H5 的 `dist/` 会缺少发布策略和响应头校验。

```sh
(cd studio-mobile && pnpm install --frozen-lockfile && pnpm build && pnpm start)
```

## 独立 Java 平台与工作台

新电脑请先看 [Windows 和 macOS 从源码启动](LOCAL_DEV.md)，使用 `dev` 或 `dev.cmd`。以下 Python 命令使用 POSIX 文件权限和锁，适用于已准备好 `.local/v2-runtime` 的共享预览环境。

普通对话默认使用[仅执行时隔离](BACKENDS.md#三底座会话隔离)。从已完成构建和测试库配置的 `project/` 根目录执行 `python3 studio-deploy/local_stack.py start --components runtime,platform,web`。运行网关使用 18108，Java 平台使用 18100，工作台使用 5180。启动器不会启动 Docker 或隔离节点。

已运行时先检查 `status --components runtime,platform,web`，只启动缺少的组件。仅查看账户或资源页面可选择 `platform,web`。受控测试模型、MCP 或显式 `off` 所需的官方组件按需另选。角色编排的路由以[执行模式与原生连接](BACKENDS.md#agentscope-原生能力)为准。启用 Python 或 Skill 脚本前单独配置并验证[脚本节点](../studio-sandbox/OPERATIONS.md)。
私密连接配置均在 Git 忽略的 `.local/v2-runtime`。启动不会迁移 MySQL 或初始化账号/桶。
当前账户/资源迁移说明与构建命令见 `../studio-platform-java/README.md`。

平台 MySQL 默认沿用系统路由。如需绑定本机网卡，可在当前用户持有、权限为 0600 的 `.local/v2-runtime/preview-platform.env` 中设置 `STUDIO_MYSQL_NETWORK_INTERFACE=en0`，以实际网卡名为准。启动进程的同名环境变量优先。网卡名以英文字母开头，限 1 至 15 个英文字母、数字、点、下划线或短横线。Java 平台启动时检查网卡是否启用并具有 IPv4 地址。此设置只影响平台 MySQL 连接。修改后只需重启平台，移除文件中的这一项并取消同名环境变量后重启即可恢复默认路由。

平台 MySQL 传输压缩默认关闭。远程连接带宽受限时，可在同一份 `preview-platform.env` 中设置 `STUDIO_MYSQL_WIRE_COMPRESSION=true`，重启平台后通过 Connector/J 启用压缩。仅接受小写 `true` 和 `false`，启动进程的同名变量优先。设置为 `false` 或移除两处配置后重启平台即可关闭。压缩与网卡绑定可独立使用，原有 TLS 校验保持不变。

停止时使用同一脚本并仅选择本次启动的组件，例如 `stop --components runtime,platform,web`。等待旧 PID 退出后才重新 start。
不会执行根目录历史部署入口，也不会修改远程 systemd 或生产数据库。

### 知识服务预览

从源码使用 `dev` 或 `dev.cmd` 的用户请看[知识库配置](LOCAL_DEV.md#知识库配置)。以下命令适用于已有的共享预览环境，两种启动方式不要共用同一组端口。

工作台仍使用平台的 `/api/knowledge-bases`。需要知识库功能时先检查 `python3 studio-deploy/local_stack.py status --components platform,knowledge`，从现有预览中补启缺少的组件。从全停状态可使用 `python3 studio-deploy/local_stack.py start --components runtime,platform,knowledge,web`。启动前先构建独立的 `studio-knowledge-java` 模块。启动器校验可执行 Spring Boot 包，排除测试夹具。状态命令只检查进程，启动探测访问知识服务的 `/readyz`。实际检索还要验证平台回调、模型和索引。

预览在 `.local/v2-runtime/` 中维护以下文件，均由当前账号持有，权限 `0600`。

| 文件 | 用途 |
|---|---|
| `preview-knowledge-link.env` | 首次通过启动器运行平台或知识服务时生成。仅含 `STUDIO_KNOWLEDGE_SERVICE_TOKEN`，只传给这两端。已由进程环境提供时沿用该值。轮换后两端需同时加载新值。 |
| `preview-knowledge.env` | 可选。仅给知识服务加载 [ES 连接与索引参数](BACKENDS.md#知识库-elasticsearch)、工作线程数、队列长度和平台回调超时。原 `preview-platform.env` 中的 ES 设置应转到此文件。 |

预览中知识服务默认监听 `127.0.0.1:18119`，通过 `http://127.0.0.1:18100` 回调平台。自定义 `STUDIO_KNOWLEDGE_PORT` 时两端需使用同一端口。单独启动知识服务无需测试库、MinIO 或模型凭据。

## 评测链路的容器配置

[compose.yaml](compose.yaml) 统一声明工作台平台、执行网关、知识服务和评测服务。工作台经平台访问评测数据。生成种子、扩写、执行候选与基线版本、调用机评助手均走 [Agent 执行网关](../docs/changes/evaluation-agent-gateway.md)。检查网关时同时核对集成地址、模型授权、网关专库及 Redis。

| 配置入口 | 职责 |
|---|---|
| [共享 application.yaml](application.yaml) | 平台与服务共享评测端口、评测请求上限、知识服务端口和模型网关端口。预览使用同一份端口值。 |
| [知识服务 application.yaml](../studio-knowledge-java/src/main/resources/application.yaml) | 监听、加工队列、回调超时和 ES 非敏感默认值。 |
| [平台 application.yaml](../studio-platform-java/src/main/resources/application.yaml) | 评测代理、提示词、执行预算、平台连接池。 |
| [评测 application.yaml](../studio-eval-java/src/main/resources/application.yaml) | 环境差异、监听、连接池、SQL、批量参数和观测客户端。 |
| [网关 runtime/application.yaml](../studio-agent-java/src/main/resources/runtime/application.yaml) | 执行网关专用的监听、引擎、连接池及数据库驱动参数。 |

同机编排使用 execution 模式。平台拥有网络命名空间，网关、知识服务和评测在同一命名空间只监听回环地址。平台与执行网关必须使用支持[事件推送](../studio-contracts/docs/gateway-event-socket.md)的配套版本。需要覆盖内部事件端口时，Compose 将同一个 `STUDIO_AGENT_EVENT_WS_PORT` 传给这两端。仅发布平台入口到宿主机回环。入口代理需按平台生产规则处理 HTTPS 与受信来源。编排不创建业务库、Redis、ES、外部模型或观测服务。

此编排需要 Docker Compose v2 和支持缓存挂载的 BuildKit。首次构建需要下载基础镜像、锁定的 AgentScope 上游源码、Maven 和 npm 依赖。外部数据库和 Redis 需能从容器网络访问，容器内的 `127.0.0.1` 指向四个服务共享的网络空间。MCP、独立观测、沙箱、原生四组件、前端和反向代理均另行部署。

### 准备配置

部署环境指定绝对目录 `STUDIO_DEPLOY_ROOT` 和两个不同的端口 `STUDIO_PLATFORM_PORT`、`STUDIO_AGENT_RUNTIME_PORT`。如要改评测端口或请求上限，统一传 `STUDIO_EVAL_PORT`、`STUDIO_EVAL_MAX_REQUEST_BYTES`。各服务使用独立只读子目录，在容器内均挂于 `/run/secrets`。宿主机需预建四个目录。按容器内 UID 10001 设置文件属主和仅属主可读写的权限，目录仅属主可访问。所有配置引用的文件放在对应子目录内，以容器内路径引用。

| 私密子目录 | 需要提供的内容 |
|---|---|
| `platform/` | `application.yaml` 提供[平台生产配置](../studio-platform-java/README.md)、平台数据库、资源授权、评测和知识服务各自的令牌。挂载账户等配置引用的文件。通过 `official-integration.json` 提供运行网关的两项身份，`baseUrl` 和 `runtimeBaseUrl` 都指向网关回环地址与所选网关端口。 |
| `knowledge/` | `application.yaml` 提供与平台一致的 `STUDIO_KNOWLEDGE_SERVICE_TOKEN` 和可选的 ES 配置。知识服务回调平台获取已授权的数据和模型结果。无需挂载平台密钥、存储配置或模型网关身份。 |
| `eval/` | `application.yaml` 提供[评测专库、独占节点号、服务令牌摘要](../studio-eval-java/README.md#构建和运行)。使用观测时另配受信观测源站及对应凭据。 |
| `runtime/` | `application.yaml` 提供至少一项网关 YAML 中的非密键。按现有网关规则提供 `storage.json`、`redis.json`。用独立文件 `runtime-token` 和 `runtime-internal-token` 对应平台集成的两项身份，`platform-resource-token` 对应平台资源授权。 |

配置时逐项核对以下对应关系。

- `platform/application.yaml` 中配置 `STUDIO_MYSQL_URL`、`STUDIO_MYSQL_USER`、`STUDIO_MYSQL_PASSWORD`、`STUDIO_SNOWFLAKE_NODE`、`STUDIO_MODEL_ALLOWED_ORIGINS`、`STUDIO_RESOURCE_KEY_FILE` 和 `STUDIO_ACCOUNT_CONFIG_FILE`。账户文件启用 `secureCookie`，用 `origins` 列出允许的 HTTPS 来源。反向代理与平台非回环直连时，`STUDIO_TRUSTED_INGRESS_ADDRESSES` 填平台实际看到的直连 IP。知识库使用独立的私有桶，配置 `STUDIO_ASSET_CONFIG_FILE` 和 `STUDIO_KNOWLEDGE_BUCKET`。
- 平台的 `STUDIO_PLATFORM_RESOURCE_TOKEN` 对应 `runtime/platform-resource-token`。`official-integration.json` 的 `token`、`internalToken` 分别对应 `runtime/runtime-token`、`runtime/runtime-internal-token`。三项独立生成。执行网关的 MySQL 和 Redis 配置见[数据库准备](BACKENDS.md#数据库准备)。
- 平台使用 `STUDIO_EVAL_SERVICE_TOKEN`，评测端配置其 SHA-256 十六进制摘要 `STUDIO_EVAL_AUTH_TOKEN_SHA256`。若未部署观测，在评测端显式关闭 `STUDIO_EVAL_EMIT_TELEMETRY`。知识服务与平台另用一份独立的 `STUDIO_KNOWLEDGE_SERVICE_TOKEN`。

按[模型网关约定](../studio-contracts/docs/model-gateway.md)在 `platform/` 和 `runtime/` 中提供 `model-gateway-token`。如需自定义内部端口，Compose 同时向这两个角色传递 `STUDIO_MODEL_GATEWAY_PORT`，无需发布端口。独立启动官方数据平面时使用 `dataplane` 角色。评测服务不发起模型请求，`eval/` 中不要放置该文件或模型密钥。

Compose 通过 `SPRING_CONFIG_ADDITIONAL_LOCATION` 指向各自的外部 YAML。环境变量优先，修改外部配置后重启对应服务，修改容器变量时重建对应容器。提示词和连接参数可在外部覆盖，无需重建镜像。令牌轮换需同步更新调用方与校验方，禁止将密钥放入共享配置、命令行或日志。

跨机器部署时在平台配置中指定受信的 `STUDIO_EVAL_URL` HTTPS 源站。评测 HTTP 监听器前需提供认证证书有效的 TLS 入口，优先让入口与评测进程同机走回环。非回环入口需设置 `STUDIO_EVAL_BIND` 并用 `STUDIO_EVAL_TRUSTED_INGRESS_ADDRESSES` 列出直连入口的精确 IP。入口仅允许平台服务调用，清除外部 `Origin`、`Forwarded` 与 `X-Forwarded-For`，保留服务鉴权和平台断言的租户、空间、用户头。禁止把评测 HTTP 端口直接暴露给浏览器。

### 构建和启动

以下路径和端口是示例。将目录换成已准备好的仓库外绝对路径。端口须互不冲突，并避开内部的评测 18117、模型网关 18118、知识 18119 与事件推送 18208。自定义端口需同步修改对应配置和探测地址。

```sh
export STUDIO_DEPLOY_ROOT=/srv/agent-studio/secrets
export STUDIO_PLATFORM_PORT=18100
export STUDIO_AGENT_RUNTIME_PORT=18108
docker compose -f studio-deploy/compose.yaml config --quiet
docker compose -f studio-deploy/compose.yaml build
docker compose -f studio-deploy/compose.yaml up -d --no-build
docker compose -f studio-deploy/compose.yaml ps
curl -fsS "http://127.0.0.1:${STUDIO_PLATFORM_PORT}/healthz"
```

`config --quiet` 只检查编排解析。上线前另外确认私有挂载、目录权限、证书、数据库授权和持久化。编排默认只挂载只读配置，重建容器会丢失可写层。对需要保留的生成文件、日志等设置独立存储或外部采集。替换平台容器时一起重建共享网络的其他三个容器。

## 上线验证与回退

| 检查 | 通过条件 |
|---|---|
| 进程与监听 | 平台 `/healthz` 成功。通过同一网络空间内的受控探针检查执行网关 `/healthz` 的 `sessionIsolation` 为 `execution`，评测和知识服务 `/readyz` 成功。无需为探测增加宿主机端口。 |
| 工作台与服务鉴权 | 经 HTTPS 登录并进入预期工作空间。未授权账号无法读取其他空间的资源，外部访问无法到达内部接口。 |
| 业务 | 用专用测试账号发起一次获准的模型调用并确认流式结果和历史会话。按启用功能验证知识文件上传与召回、评测任务与结果、MCP 工具发现、观测链路。真实模型可能产生费用。 |

失败时先停止引入新流量、排空运行中任务，记录失败步骤及脱敏日志。使用上面的同一组环境变量和编排文件，按需停止本次部署。

```sh
docker compose -f studio-deploy/compose.yaml stop runtime eval knowledge
docker compose -f studio-deploy/compose.yaml stop platform
```

恢复上一组经过验证的镜像、编排文件和配套私有配置，核对数据结构兼容性再启动并重复验证。若已迁移数据库或写入新数据，先按已演练的数据恢复方案处理，保留原数据和审计记录。禁止用删卷或重跑空库脚本回退。手动进程另见[历史服务和回退](BACKENDS.md#历史服务和回退)。

## 共享预览的可选组件

### 观测与评测

共享预览启动器 `local_stack.py` 的默认组件包含观测与评测。两者要求独立的 MySQL 8 库、账号和节点号，缺少配置会在启动前报错。单独启动使用 `python3 -B studio-deploy/local_stack.py start --components observability,eval`。首次初始化、验证和回退见[专库切换说明](../docs/changes/2026-12-15-observation-evaluation-mysql.md)。只启动工作台和平台时使用上方显式组件列表。

工作台统一走平台的 `/api/observability/v1/` 和 `/api/eval/v1/`。本机联调使用以下独立文件，置于 `.local/v2-runtime/`，属主为运行用户，权限 0600。本机预览只向回环地址转发。平台和评测共享 `STUDIO_EVAL_PORT`，平台和执行网关共享 `STUDIO_AGENT_RUNTIME_PORT`。端口覆盖同时用于预览探测和平台连接。下列文件兼容既有私密配置，普通评测参数均在 YAML 中。

| 私有文件 | 用途 |
|---|---|
| `preview-platform.env` | `STUDIO_OBS_PROXY_SECRET` 启用观测只读代理，`STUDIO_EVAL_SERVICE_TOKEN` 启用评测代理。两个值分别随机生成，使用 32 至 128 位 Base64URL 无填充字符。可选 `STUDIO_OBS_INGEST_FILE` 必须指向本目录的 `preview-obs-ingest.json` 绝对路径 |
| `preview-observability.env` | 观测库连接与节点号、同一只读签名密钥、按空间绑定的 `STUDIO_OBS_PRINCIPALS_FILE`。采集身份只授权 ingest，配置中保存其令牌摘要 |
| `preview-obs-turn.env` | 可选。仅一项 `STUDIO_OBS_TURN_SECRET`，独立生成 32 至 128 位 Base64URL 无填充字符。启动器只向平台和观测服务注入，用于授权调试对话的脱敏正文上报与查询 |
| `preview-eval.env` | 评测库连接与节点号、`STUDIO_EVAL_AUTH_TOKEN_SHA256` 作为评测服务令牌的十六进制摘要。签名回溯另需同一 `STUDIO_OBS_PROXY_SECRET` |

私有配置不进入前端、镜像或 Git。签名读取、采集写入和评测服务使用不同凭据。新增空间的采集需要单独绑定。完整验证和回退见[工作台联调记录](../docs/changes/2026-12-16-eval-observation-preview.md)。

启用[调试对话正文](../docs/changes/2026-12-23-observation-turn-content.md)时，先让观测服务加载新版及专用密钥，再让平台加载相同密钥。保留 `STUDIO_OBS_CAPTURE_CONTENT=false`。撤销时先停用平台的专用密钥，再停用观测端，原有链路采集和签名读取继续工作。

个人 Debug 的凭据遮蔽始终生效。额外的个人信息遮蔽默认关闭，需在启动运行时之前设置 `STUDIO_OBS_DEBUG_REDACT_PII=true`，只影响新记录。部署前参阅[观测凭据和正文采集](BACKENDS.md#观测凭据和正文采集)和[观测生产空库安装](../studio-observability/sql/INSTALL.md)。

### 智能体验与独立 H5

从全停状态运行 `python3 studio-deploy/local_stack.py start --components runtime,platform,mobile,web`。已有服务先用 `status --components runtime,platform,mobile,web` 检查，只启动缺少的组件。

本地启动器给工作台注入 `VITE_STUDIO_H5_URL=http://127.0.0.1:5181/`，H5 允许的父页面为 `http://127.0.0.1:5180`。从工作台的「智能体验」或已发布首页进入，票据通过授权握手传递。直接打开 H5 根地址不会获得工作台身份。

Vite 启动时读取该配置。旧的工作台进程需单独重启。生产构建时按实际域名配置 H5 地址、父页面来源和平台票据受众，不能沿用本地回环地址。

## 构建与运行隔离

共享预览启动器会对 Java 启动产物校验 SHA-256 并复制到 `.local/v2-runtime/launch-artifacts/`。
进程使用固定副本，重新运行 Maven 不会替换正在运行的 JAR。下一次受控重启才加载新包。
该行为由 `python3 -m unittest discover -s studio-deploy -p 'test_local_stack.py'` 验证，不启动服务或访问数据库。

官方 DP 日常启动默认 `ddl-auto=validate`。只有首次、明确授权的隔离库初始化才使用
`start --components data --initialize-official-schema`。不要把该参数用于普通重启。
MySQL V004/V005 仍需先停止新平台、备份并执行各自独立迁移工具。通用 start 不会替你执行。
迁移备份保存在私有目录，包含敏感业务数据，不上传 Git 或当成普通报告分享。

共享预览由 `studio-web` 提供页面，API 指向 Java 平台。
不要为了补齐未迁移接口而启动旧 Node API、Worker 或 Python 执行器。
