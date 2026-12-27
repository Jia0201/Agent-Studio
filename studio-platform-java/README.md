# Agent Studio Java 平台后端

Spring Boot 4.0.4 平台服务，管理平台配置、账户、租户/空间、个人模型资源和提示词。
不实现模型循环，不写官方 Service 的运行状态机、事件或租约。
开发配置默认监听 127.0.0.1:18100。Spring 负责装配和关闭现有 JDK HTTP 服务、连接池和工作台组件。

## 构建

平台代码 release 17；本地完整官方 Service 链路使用 JDK 23。Maven 3.9.11。
从仓库根目录构建平台及其合同依赖。

```sh
# 在 project/ 根目录运行
./mvnw -pl studio-platform-java -am clean verify
```

产物位于 `studio-platform-java/target/studio-platform-java-0.1.0.jar`。

容器和本地预览使用 Boot JarLauncher 加载 `io.agentstudio.platform.bootstrap.PlatformApplication`。旧 Main 仅为源码兼容入口。配置、线程池、访问日志和诊断命令见[平台运行说明](../docs/changes/2026-12-13-platform-boot.md)。

## 智能体执行网关推送

平台按[执行网关协议](../studio-contracts/docs/gateway-event-socket.md)提交一次消息，在同一连接接收回执和事件。明确拒绝时标记未投递。消息发出后丢失回执则保留待核对状态。拿到回执后，断线只按已消费序号恢复订阅。待接管的连接超时或被淘汰后关闭，接管时立即从缓存移除。历史消息和事件仍以持久化记录为准。

以下均为非密整数，从 [application.yaml](src/main/resources/application.yaml) 和启动环境读取，重启平台后生效。端口变更需同步执行网关。

| 配置 | 默认值 | 范围 | 用途 |
| --- | ---: | --- | --- |
| `STUDIO_AGENT_EVENT_WS_PORT` | 18208 | 1–65535 | 网关内部推送端口 |
| `STUDIO_AGENT_EVENT_WS_PENDING_LIMIT` | 512 | 1–65535 | 等待消费方接管的连接上限 |
| `STUDIO_AGENT_EVENT_WS_PENDING_SECONDS` | 30 | 1–3600 | 回执后等待接管的秒数 |
| `STUDIO_AGENT_EVENT_WS_CONNECT_SECONDS` | 5 | 1–300 | 连接与握手超时，秒 |
| `STUDIO_AGENT_EVENT_WS_SEND_SECONDS` | 10 | 1–300 | 发送命令或心跳超时，秒 |
| `STUDIO_AGENT_EVENT_WS_ACK_SECONDS` | 75 | 1–3600 | 等待首次回执超时，秒 |
| `STUDIO_AGENT_EVENT_WS_PING_SECONDS` | 15 | 1–300 | 读取时的心跳间隔，秒，应小于网关读空闲超时 |
| `STUDIO_AGENT_EVENT_WS_RECONNECTS` | 2 | 0–10 | 每轮事件流的重连上限，0 表示关闭重连 |
| `STUDIO_AGENT_EVENT_WS_BACKOFF_MS` | 100 | 1–10000 | 首次重连等待毫秒数，后续逐次加倍 |

## 模型恢复与请求诊断

`STUDIO_MODEL_RECOVERY_ENABLED` 默认 `true`，仅接受小写 `true` 或 `false`。独立预览进程可设为 `false` 跳过工作台启动时的模型任务恢复。承担恢复职责的实例保持开启。结果未知的请求不会自动重发。

验证码发放成功后按需清理过期记录，每个工作台实例每分钟至多触发一次，每次最多清理 128 条。清理线程和队列容量分别由 `STUDIO_POOL_CHALLENGE_CLEANUP_THREADS`、`STUDIO_POOL_CHALLENGE_CLEANUP_QUEUE` 控制，默认均为 1。队列满时跳过本次清理，已发放的验证码仍有效。

访问日志中 `dbScope=handler` 统计当前处理线程的 JDBC 借用、连接等待与持有时间、执行次数、失败、提交和回滚尝试。批量执行一次记为一次，后台任务单独运行。池状态是采样时的全池值，缺少指标时显示 `dbPool=not_collected`。这些字段不记录 SQL 原文、参数或登录内容。

## 最近运行和 MCP 目录摘要缓存

工作台对每次请求先校验成员身份，再按租户、空间和用户查最近运行。默认不保存跨请求摘要。启用后，平台从 Redis 读取 AES-256-GCM 加密的摘要。正常结果最多缓存 5 秒，来源部分失败或不可用时最多 2 秒。超过 256 KiB 的摘要不缓存。过期、认证失败、Redis 连接或写入异常均不会阻断来源读取。进程内只合并同时进行的相同范围读取，完成即释放。运行真相仍由执行服务提供。

MCP 列表和工作台首屏先校验 MySQL 中的当前身份和资源版本，再批量读取加密摘要。每条最多 8 KiB，按不可变版本隔离，最长保留 24 小时。未命中的版本统一回库校验，Redis 故障不会阻止读取。遇到 `mcp_summary_cache_unavailable` 时检查受保护连接与专用键权限。连接、编辑和调试始终使用实际配置。

仅给平台设置 `STUDIO_PLATFORM_REDIS_FILE`，指向服务用户持有的普通 JSON 文件，权限 `0600`，最大 16 KiB。配置错误会阻止启动。字段如下。

| 字段 | 要求 |
|---|---|
| `host`、`port`、`tls` | 主机名或 IP、整数端口、布尔值。回环地址可关闭 TLS。远端默认要求 TLS，证书须受 JVM 信任且主机名匹配 |
| `allowPlaintextForTest` | 默认关闭。仅在 `STUDIO_ENV=test`、`tls=false` 且指定非 `default` 的 ACL 用户时，设为 `true` 才允许远端明文连接。认证信息会明文传输 |
| `username`、`password` | ACL 用户名可省略，密码必填。最近运行限制在 `<prefix>:platform:recent:v1:*`，MCP 列表限制在 `<prefix>:platform:mcp-summary:1:*`。最近运行需要 `GETRANGE`、`SET`、`DEL`，MCP 摘要需要 `GETRANGE`、`SET`，连接检查需要 `PING` |
| `prefix` | 每个环境独立的前缀，以字母或数字开头，允许字母、数字、下划线和短横线，最长 48 字符 |
| `keyBase64` | 平台缓存专用的随机 32 字节密钥，经标准 Base64 编码。同一环境的平台副本共享，独立于其他服务和登录凭据 |

通过私密文件更换密码或密钥并重启平台。轮换加密密钥时同步更换前缀，旧摘要自然过期。取消变量并重启即可关闭缓存，无需清库。

合成联调可给专用测试实例配置 `STUDIO_PLATFORM_TEST_REDIS_FILE`，格式与上表相同。由仓库根目录运行 `./mvnw -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=RedisConfigurationTest,SingleFlightTest,StudioDirectoryApiTest,RecentRunsCacheTest,RecentRunsUnavailableTest,McpDirectoryCacheTest test`。未设置测试文件时跳过真实 Redis 案例。

## 评测工作台代理

默认关闭。启用时设置 `STUDIO_EVAL_PROXY_ENABLED=true` 和独立的 `STUDIO_EVAL_SERVICE_TOKEN`，评测端只配置对应 SHA-256 摘要。浏览器不接触令牌。停用时关闭开关并重启平台。

同机默认通过回环访问[共享端口](../studio-deploy/application.yaml)。跨机时在平台受信部署配置里指定 `STUDIO_EVAL_URL`，如 `https://evaluation.example.org`，只接受 HTTPS 源站，禁止路径、账号、查询参数和重定向。评测端的 TLS 入口、对端地址限制及密钥轮换见[部署说明](../studio-deploy/README.md#评测链路的容器配置)。

[application.yaml](src/main/resources/application.yaml) 管理平台代理、连接池、生成和评测预算。内置智能体详情与执行共用 `STUDIO_EVAL_SEED_PROMPT`、`STUDIO_EVAL_JUDGE_PROMPT`。可通过 `SPRING_CONFIG_ADDITIONAL_LOCATION` 提供外部 YAML，重启生效，无需重新打包。输出须符合[机评契约](../studio-contracts/schemas/evaluation-agent.v1.schema.json)。

工作台登录后，当前租户及空间的所有有效成员均可经 `/api/eval/v1/` 访问本空间的评测集、实验、审核、模板和 Skills 评测。写入沿用来源和 `X-Studio-Request: 1` 检查。平台按会话重建用户、租户和空间，审核人取当前用户。导出只允许 `GET /api/eval/v1/suites/{id}/export?format=promptfoo_yaml`。不转发浏览器 Cookie、授权头或自报身份。

新建知识库评测集、新建及修改 Agent 评测集需提供 `Idempotency-Key`，修改另传正整数 `If-Match`。其他写接口的幂等保障以评测服务支持范围为准。[共享配置](../studio-deploy/application.yaml)默认限制评测请求体为 16 MiB，平台默认限制响应为 32 MiB，单次代理调用总时限 115 秒。机评按[批次和回执](../studio-contracts/docs/evaluation-access.md)执行。超时、断流或上游异常时不自动重放写入，`EVALUATION_RESULT_UNKNOWN` 需先核对记录。评测数据归独立评测服务持有，平台不访问其数据库。

## 可观测只读代理

三个环境默认关闭代理。开启时通过 `studio-deploy/run_backend.py platform` 的私密环境文件或服务进程变量设置以下项。独立观测服务采用 MySQL 和[观测访问合同](../studio-contracts/docs/observability-access.md)，平台不读取观测库。

| 变量 | 生效条件 |
|---|---|
| `STUDIO_OBS_PROXY_ENABLED` | 设为 `true` 后启动时检查地址与密钥 |
| `STUDIO_OBS_URL` | 只填服务源地址。回环地址 `127.0.0.1`、`localhost` 允许 HTTP，其他主机要求 HTTPS |
| `STUDIO_TRUSTED_OBS_ORIGIN` | 非回环地址必须与上项精确匹配 |
| `STUDIO_OBS_PROXY_SECRET` | 只读签名密钥，UTF-8 至少 32 字节。由平台和观测服务使用。启用评测回溯时，受信评测服务也参与签名，不得下发浏览器 |

当前租户及空间的所有有效成员登录后，可用站内会话访问 `GET /api/observability/v1/traces?limit=10` 等合同中的只读路径，查看当前空间内的共享链路。平台依据有效会话签名，拒绝客户端提供租户或空间参数，校验响应中的范围和只读标志。写入、告警管理和外部通知不经过此代理。关闭开关并重启平台即停用代理，不改变采集端和历史数据。

### 按需采集已完成的 Agent 运行

此功能独立于只读代理，默认关闭。开启 `STUDIO_OBS_RUN_EXPORT_ENABLED=true` 时须同时设置 `STUDIO_OBS_URL` 和 `STUDIO_OBS_INGEST_FILE`，远端地址沿用上表约束。后者指向服务端只读私密文件，其中的 JSON 数组每条包含 `tenantId`、`workspaceId`、`token` 三个字符串。每个空间各用一个至少 32 字符的独立 Bearer 令牌，在观测服务配置中绑定同一租户、空间及仅 `ingest` 权限。平台不使用管理令牌或全局默认令牌。两端共同核对目标租户和空间。

平台原本读取完整官方事件时，依据会话所属空间、真实起止时间及连续事件序号提取根 Run，只将标识、配置修订、引擎、状态、时间及事件序号发到 `POST /v1/spans`。不会发送对话内容、工具参数、错误原文或用户凭据。没有读取、仅增量读取、缺少实际起止时间、无法归属或结果未知时均不采集。模型广场不经过此路径。需要完整的主动采集时，继续配置独立 OTLP 或运行时上报。

仅处理本进程启用后、最近 15 分钟内结束的运行。每进程最多记录 65,536 个近期发送标识，跨副本使用稳定 Trace 和 Span 标识。默认使用 2 个线程和 128 个队列位置，可通过 `STUDIO_POOL_OBSERVABILITY_THREADS`、`STUDIO_POOL_OBSERVABILITY_QUEUE` 调整。过载、网络异常及上报失败可能丢失观测记录，平台不会回放请求、补采旧历史或改变业务结果。关闭采集开关并重启平台即可停用。

观测上报器正常停机时最多等待 6 秒让已接受的任务完成。超过期限将中断剩余任务并记录警告。进程强制退出、过载或上游不可用仍可能丢失遥测，不保证每条运行都有记录。

## MySQL 正式结构

开发、测试和生产使用同一份 [MySQL 定义](src/main/resources/db/platform/)。启动时检查校验标记、工作台所需视图、执行策略和事件分片，缺失则停止启动。每个写入进程独占一个 `STUDIO_SNOWFLAKE_NODE`（1–1023）。[初始化和运行方式](../studio-deploy/TEST-DATABASES.md)及[切换记录](../docs/changes/2026-12-15-platform-cutover.md)。

## 启动已有隔离环境

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
python3 studio-deploy/local_stack.py status --components platform,web
# 仅在对应组件已停止时启动；不会重置或迁移数据库
python3 studio-deploy/local_stack.py start --components platform,web
```

此入口读取 Git 忽略的 `.local/v2-runtime` 私密配置，不读取 `studio/.env*`。
新建测试环境的 `connections.json` 只记录地址，连接身份按[测试库说明](../studio-deploy/TEST-DATABASES.md)在运行时注入。
`accounts.json` 提供 Cookie 配置和 CSRF 同源白名单，主密钥由独立的 `resource-key` 提供。
`assets.json` 提供私有 MinIO 测试桶配置。初始化工具从 `STUDIO_TEST_BOOTSTRAP_PASSWORD` 获取初始密码，新的 `workbench-account.json` 只存账号标识。旧文件不自动改写。
测试平台使用 `agent_studio_test` 及两个事件分片库。独立资产桶和官方 PostgreSQL 连接保持不变。
头像读取要求登录，原始上传被解码并重编码为 PNG；不设置公共桶策略。

单独部署平台时注入 `STUDIO_SNOWFLAKE_NODE`、`STUDIO_MYSQL_URL/USER/PASSWORD`、`STUDIO_ACCOUNT_CONFIG_FILE`、
可选 `STUDIO_ASSET_CONFIG_FILE` 后运行 `java -Djava.awt.headless=true -jar target/studio-platform-java-0.1.0.jar`。

可选环境变量 `STUDIO_MYSQL_NETWORK_INTERFACE` 让平台 MySQL 连接通过指定网卡直接建立 IPv4 套接字，跳过 JVM 的 SOCKS 代理。其他服务连接继续使用各自的网络配置。默认沿用系统路由。启动时会解析该网卡的当前地址，网卡不可用时启动报错。取消此变量并重启 Java 平台即可恢复默认路径。
账户模式不要求测试 Bearer 身份。`STUDIO_PRINCIPALS_FILE` 只供明确启用的隔离测试使用。
执行集成依赖 `STUDIO_OFFICIAL_INTEGRATION_FILE`、账户资源与 `STUDIO_PLATFORM_RESOURCE_TOKEN`。模型和编译快照只读写当前 MySQL。数据面需配置匹配的内部鉴权和 `STUDIO_PLATFORM_RESOURCE_URL`。
主密钥使用 `STUDIO_RESOURCE_KEY_FILE` 指向受限文件，内容是原有 32 字节密钥的 Base64 编码。需要沿用原密钥。更换必须先进行受控重加密和回读验证。
服务启动不建表、不初始化账号、不导入旧业务数据。

### 正式结构与离线维护

当前 MySQL 表结构、事件分片及空库初始化见[测试库说明](../studio-deploy/TEST-DATABASES.md)，实库校验结果见[切换记录](../docs/changes/2026-12-15-platform-cutover.md)。服务启动仅验收结构和校验标记。在线读取仅接受绑定到凭据版本的密文、加密的 MCP 请求头和二进制 Skill 归档。

离线维护命令依次使用 `dry-run` 预检和 `apply-frozen` 处理停写后的目标。每次操作后再执行 `dry-run` 验证变更数为零。已有环境未经核对不得重复导入。

| 子命令 | 操作 |
|---|---|
| `credential-masks` | 验证旧密文、按用户与资源版本重新加密、核对解密结果，并更新掩码和内容摘要。平台 API Key 仅验证已有散列并规范掩码 |
| `snapshot-headers` | 将编译快照中的旧请求头加密并转换文档字段 |
| `skill-archives` | 校验旧对象和索引后生成二进制归档，保持资源标识和版本 |

### 离线迁移模型与编译快照

先冻结写入、备份源目录并完成业务表迁移。在已配置目标库和原资源密钥的隔离环境中执行以下命令。`FROZEN` 指向只读源目录，`VERIFIED` 指向源目录外一个尚不存在的目录，其父目录须已存在。`JAR` 指向平台构建产物。

```sh
STUDIO_MODEL_PIN_DIRECTORY="$FROZEN" STUDIO_CLASSIFIED_PIN_DIRECTORY="$VERIFIED" java -jar "$JAR" model-snapshots classify
STUDIO_MODEL_PIN_DIRECTORY="$VERIFIED" java -jar "$JAR" model-snapshots dry-run
# 核对分类结果、已发布版本和历史会话绑定后再写入目标库
STUDIO_MODEL_PIN_DIRECTORY="$VERIFIED" java -jar "$JAR" model-snapshots apply-frozen
```

分类仅输出统计，导出目录权限为 0700，文件为 0600。未匹配的原件保持只读归档。早期团队编译键保留原值，不替代新策略键。没有归属的环境模型需要通过 `STUDIO_LEGACY_PIN_OWNERS_FILE` 指定逐项审核的指纹和编译键，两列以制表符分隔。不得用空目录导入成功来判定切换成功。对照原始清单复核未匹配文件、缺失定义和全部排除项后再切换，服务运行时不使用这些目录。

## 已承接的现有页面接口

| 范围 | HTTP 接口 | 约束 |
|---|---|---|
| 账户 | `/api/auth/captcha`、`login/password`、`me`、`logout` | 验证码一次性且浏览器绑定；Argon2id；Cookie/CSRF |
| 外部 Agent 连接 | [草稿、版本和配置校验](../studio-contracts/README.md) | 按租户、空间和用户隔离。保存不发起网络请求，执行保持关闭 |
| 资料与安全 | `/api/me`、`profile`、`password`、`avatar` | 密码改变撤销旧会话；头像仅本人读取 |
| 空间 | `/api/me/contexts`、`context` | 切换空间轮换 Cookie，检查新空间成员资格 |
| 管理 | `/api/platform/tenants`、`/api/tenants/:id/workspaces`、`members`、空间成员与候选人 | 平台/租户/空间管理员分离；最后管理员保护 |
| 账号管理 | `/api/admin/members`、`/api/admin/sessions/revoke` | 只在授权租户/空间内生效 |
| Agent 网关 | `GET /api/settings/agent-gateway` | 仅当前空间有效成员中的平台管理员可读。实时读取主运行网关的[访问、白名单和限流策略](../studio-contracts/schemas/agent-gateway-policy.v1.schema.json)，模型端点仅展示脱敏源站。网关未配置、读取失败或响应异常时返回 `503 AGENT_GATEWAY_UNAVAILABLE` |
| 模型资源 | `/api/providers`、`credentials`、`deployments`、`provider-connections/custom` | 按用户及空间私有；凭据加密；固定历史版本 |
| 公共目录 | `/api/provider-catalog`、`:id/preview`、`:id/import` | 目录版本固定；幂等原子导入；不会自动调用厂商 |
| 参数 | `/api/deployments/:id/parameter-settings`、`parameter-defaults`、`/api/agent-model-options` | 保留 0 值；结构/范围/版本校验；普通模型配置不被工具核实状态阻断 |
| 提示词 | `/api/prompt-templates`、`:id`、`:id/versions` | 空间共享，作者或空间管理员写；CAS；数据库分页 |
| Agent 资源配置 | `/api/agent-resources` GET/POST | 指令 Skill、显式 MCP 工具白名单、所属应用记忆配置；保存不等于执行 |
| 外部密钥管理 | `/api/agent-api-keys` GET/POST、`:id` GET/PUT/DELETE、`options` GET、`:id/rate-limit` PUT、`:id/record` DELETE、`requests/:key` GET | 仅本人应用，哈希存储，只展示一次，校验到期、撤销和授权范围 |
| 新执行配置 | `/v2/agents`、历史修订、会话映射和官方服务转接 | 配置按租户/空间/用户隔离，旧引擎会话不迁入 |
| 旧 Agent 页面 | `/api/agent-applications`、`draft`、`compile`、`/api/agent-runs` | 沿用页面；配置归平台，真实 Run 与事件从官方服务读取 |
| 模型操场 | `/api/runs`、`conversations`、`experiments`、`usage` | 单/双模型、持久 SSE、固定资源、取消及显式重试；与 Agent 运行分域 |
| 版本与发布 | `/api/agent-applications/:id/versions`、`releases`、`publish`，`/api/agent-deployments/:id/rollback` | 官方固定配置注册成功后 CAS 切换正式版本，回滚保留历史 |

资源普通读取没有定时任务。访问日志记录服务端请求 ID、脱敏路由、方法、状态、排队时间和总耗时。
数据库查询有超时；连接池最多 8，最少 0，不靠无限增大连接数隐藏慢查询。

## 数据归属与未完成边界

Java 平台独占写入配置、官方对象映射、账户与资源、模型操场和发布指针。
官方 CP/DP/RT PostgreSQL 仍由官方服务写入，未创建第二套 Run 状态机。
MinIO 保存私有头像、Agent 图标、Skill 包和模型图片；MySQL 保存作用域、版本与内容指纹。

本轮不是旧库数据导入，已有旧账号、ID、资源和历史记录仍在旧库。
模型操场已接入文本/图片对话、同步图片生成/编辑、embedding、rerank、TTS/ASR，以及异步图片/视频任务。具体协议、限制及受控验收见下方最新记录。私有媒体默认上限256MiB、账户配额10GiB；模型输入附件另限32MiB，不以存储上限代替模型输入限制。软删除保留历史引用。
旧 Agent 页面已承接创建、保存、官方单 Agent 调试、测试集与固定版本测试批次；多成员执行及部分高级策略尚未完成。
发布指针、回滚、网页发布入口及 API Key SSE 已接线；SSE 当前发送官方消息完成快照，并非逐 token 输出。已有会话固定原发布版本，下一轮自动切换尚未实现。
Skill 包归档和独立 H5 已有实现与受控测试。平台默认[仅执行时隔离](../docs/changes/2026-12-15-execution-isolation.md)，脚本执行默认关闭。授权执行脚本需要单独启用脚本服务、审批策略和节点，普通对话不需要 Docker。H5 未完成内置浏览器视觉验收。

已接入[个人调试对话的 Python 工具](../docs/changes/2026-12-15-agent-python.md)，模型按轮选择是否调用。需明确配置部署授权，工作台默认选择按需执行。

[轻量知识库](../docs/changes/2026-12-15-knowledge.md) 使用平台资源版本和已有私有对象存储。工作台 [knowledge-v1 接口](../studio-contracts/docs/knowledge-v1.md) 支持租户目录、导入、原文查看、混合检索、脚本分析和删除。检索在 JVM 内完成。感谢 [Apache PDFBox](https://github.com/apache/pdfbox) 提供 PDF 文字提取能力，许可为 Apache-2.0。
API Key 管理与消费身份已分离；外部 SSE 的鉴权、重连与未知结果保护通过受控 HTTP 测试，未做真实厂商或公网验收。

新增数据库步骤、备份与停用方法见 `docs/model-playground-migration.md`、`docs/agent-publication-migration.md`。
实际受控执行及浏览器验收结果需查看本轮验证报告；页面能打开或依赖构建成功不等于整条业务链通过。
个人模型通过固定版本的内部凭据接口接入官方 ModelProvider；指令 Skills 发布为官方工作空间版本，MCP 通过独立网关的绑定级消费身份接入。具体执行验收须以同一 Run 的真实证据为准，不能以配置保存成功代替执行成功。
未承接接口返回 `501 API_NOT_MIGRATED`；不伪造空数据、运行或授权。

## 本批接口与验证

2026-11-01 后端增量见 `../docs/history/2026-11/BACKEND-INCREMENT-20261101.md`；平台123项、共享Node合同44项和Java合同5项测试通过。与真实远程基础设施联调、浏览器验收分别记录，不以单测代替。新增接口复用已有资源版本、幂等、模型会话和发布表，本批无DDL。

## 验证与回退

上述 Wrapper 构建包含 HTTP/H2 回归；共享合同在 Java 和 TypeScript 使用同一批正反例。
真实 MySQL/MinIO 页面证据见 `../studio-web/output/accounts`、`output/resources`、`output/permissions`。
它们含真实页面测试、独立尝试、时间与指纹；不是 Live 模型验证。

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
python3 studio-deploy/local_stack.py stop --components platform,web
```

停用新入口即可隔离新链路。保留新增表/版本/审计和测试桶，不删表或覆盖旧库。
旧平台本轮保持停止；恢复旧平台需要单独操作，停用新链路不会自动启动旧平台。
回退前先核对当前库版本和切换后的增量，详见[切换记录](../docs/changes/2026-12-15-platform-cutover.md)。

## 后续批次与运行实例

前文为较早迁移基线；不要把它当作后续候选制品的完整功能清单。新代码、受控验证、运行实例加载分别记录：

- 体验应用、Skills 草稿/导入/校验/发布、MCP 工作区与 HTTP 工具适配：`../docs/history/2026-11/EXPERIENCE-WORKSPACE-INCREMENT-20261102.md`。
- 固定 Skill 附件与官方读取适配：`../docs/history/2026-11/SKILL-REFERENCE-INCREMENT-20261102.md`；默认不开启运行附件能力。
- OpenAI 同步图片生成/编辑、加密待归档结果与仅归档重试：`docs/model-media-migration-20261102.md`；`STUDIO_GENERATED_ASSET_DIRECTORY` 为持久私有目录。这是同步图片批次；后续异步任务、语音和大文件验收见最新记录。
- Embedding、Rerank、TTS、ASR 与音频私有资产：`docs/model-structured-speech-migration-20261102.md`；均已接现有 Run 接口，实际验证边界见该文档。异步任务关联、查单、取消、恢复和归档见 `docs/model-async-runs-20261102.md`。
- 单 Agent 固定只读记忆及消费者隔离：`../docs/history/2026-11/FIXED-MEMORY-INCREMENT-20261102.md`；`STUDIO_FIXED_MEMORY_ENABLED` 默认关闭，需官方补丁 0007，写记忆与团队记忆未开放。
- Debug 实际 Attempt 关联与长连接权限撤销：`../docs/history/2026-11/DEBUG-INCREMENT-20261102.md`；官方补丁 0008 提供新增采集字段，旧证据仍显示未采集。

2026-11-04 按用户要求启动新平台，平台加载已验收的 `9a46a1df…` 制品，MCP 加载 `d0c95e49…` 制品。官方服务与工作台健康检查通过；新增官方补丁及业务链路的运行验收仍须按各批次记录核对。当前状态和可复制命令见 `../docs/history/2026-11/MODEL-MEDIA-COMPLETE-20261104.md`。

历史91项模型验收：`../docs/history/2026-11/MODEL-OPERATIONS-VERIFICATION-20261102.md`。后续统一验收见 `../docs/history/2026-11/MODEL-MEDIA-COMPLETE-20261104.md`；历史证据不改写。

跨模块定向回归、合同包和官方补丁边界核对：`../docs/history/2026-11/CROSS-MODULE-AUDIT-20261104.md`（51项通过；不代表当前全项目全量验收）。

### 对外智能体接口的流量控制

创建和编辑都要传 `Idempotency-Key`。仅创建成功的 201 响应返回一次明文。重放及 `GET /api/agent-api-keys/requests/:key?operation=create` 只返回元数据，编辑核对时使用 `operation=update`，单独修改限额使用 `operation=rate-limit`。编辑还要提交当前 `revision`。密钥和授权应用两个目录都支持服务端分页。

按[接口约定](../studio-contracts/docs/external-agent-v1.md#api-key-管理与请求上限)，本人可编辑名称、授权应用、有效期和限额。指定 `expiresInDays=0` 表示长期，未填写则保留原到期时间。过期密钥可续期。已撤销的记录可编辑名称、有效期和限额，授权应用和撤销时间保持不变，不能恢复调用。删除记录会让授权立即失效并保留原有审计。

`studio_res_item.api_key_requests_per_second` 持久化每把密钥的每秒上限，默认 30。热修改从下次鉴权生效。Bucket4j 按自然秒补满额度，发送、文件与审批共用，响应帧不扣额度。限额随鉴权单次读取，计数无额外 SQL。计数只在当前平台进程内生效，重启会重置本秒用量，多实例需按 Key 固定路由或配置分布式限流后再扩容。活跃 Key 达到容量时拒绝新 Key，不淘汰仍在计数的 Key。

以下为平台非敏感启动配置，修改后重启平台。并发额度限制尚未结束的流，与每秒请求数分别计算。

| 配置项 | 默认值 | 合法范围及用途 |
| --- | ---: | --- |
| `STUDIO_AGENT_STREAM_TIMEOUT_MS` | 300000 | 1–3600000，单次流等待毫秒数 |
| `STUDIO_AGENT_STREAM_CONCURRENCY` | 8 | 1–65535，同时打开的流总数 |
| `STUDIO_AGENT_STREAM_PER_KEY` | 4 | 1 至总并发数，单 Key 同时打开的流 |
| `STUDIO_AGENT_RATE_ACTIVE_KEYS` | 65536 | 1–1000000，保留令牌桶的 Key 数量 |
| `STUDIO_AGENT_RATE_IDLE_SECONDS` | 5 | 2–3600，空闲令牌桶回收秒数 |
