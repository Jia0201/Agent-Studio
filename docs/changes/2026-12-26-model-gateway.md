# Studio 内部模型网关

## 调用与职责

模型管理继续维护厂商、模型、路由、凭据版本及连接测试。业务入口继续使用原来的模型 ID 和调用方式。平台保留权限检查、模型解析、凭据解密和协议适配。由 [studio-model-gateway](../../studio-model-gateway) 接收已解析的调用，验证服务身份和目标，统一准入并向厂商发送一次请求。跨主机强制 HTTPS，HTTP 只允许显式批准的回环目标。生产来源白名单独立生效，网络地址获批不能绕过来源校验。服务之间使用 [studio-contracts](../../studio-contracts/docs/model-gateway.md)。网关在平台 Spring 容器内以独立监听器运行，共用平台数据库和事务基础设施。当前部署为单平台实例，多个平台副本不共享内存中的速率窗口与并发计数。

| 已接入入口 | 统一出口 |
|---|---|
| 获取厂商模型、测试凭据与部署 | CredentialProbe.directoryClient，包含 ProviderModelClient |
| 试用对话、决策、结构化任务、向量、重排、图像、语音、视频、异步轮询与下载 | ModelProvider、DecisionService、ModelMediaProvider.client |
| 智能体各底座、规划、成员、工具回合及上下文压缩 | SessionModelProxy、PinnedModelProvider 共用 PinnedModelTransport，旧调用使用 OpenAiCompatibleClient |
| 实时评测的目标与裁判 | EvaluationAgent 走智能体执行链路，离线模拟和回放无模型请求 |

平台及底座各自在首次调用时建立一条[内部 WebSocket 长连接](../../studio-contracts/docs/model-gateway-ws.md)。并发请求用请求 ID 分流，流式传输双向限窗。挂断时结束该连接内的在途请求，新请求才能建新连接。新增模型请求必须复用 GatewayInterceptor.SHARED，适配层沿用原有 OkHttp 请求和响应对象。厂商侧继续使用各协议原生的 HTTP 或 SSE。内部调用端禁用代理、自动跟随重定向和失败重发。网关只接受回环调用，服务令牌不发往下游。模型失败直接返回。没有自动切换、熔断、配额或对外模型 API。对象存储、工具和身份回调不属于模型推理。

## 设置与统计

平台管理员进入系统设置 → 模型网关。每个自然秒最多 100 次、自然分钟最多 1000 次，默认使用这两个上限。并发默认 50、最大 100，超时默认 600 秒。四项均须填写正整数。秒、分钟或并发任一到达上限时，网关返回 429 且不向厂商发出请求。四项限制由同一行全局策略控制，保存、幂等回执和审计同事务，下一次准入使用新修订。幂等回执复用平台现有的 studio_biz_request_view，按租户、空间、账号和请求键隔离。旧请求返回原回执，限流仍按最新策略执行。保存结果未知时先刷新核对，手动重试同一版本与内容沿用原键。刷新保留编辑值，其他字段随最新修订更新。无权限时清除设置缓存。已有业务超时更短时仍按较短上限执行。调用按网关发往下游的 HTTP 请求统计，包含模型列表、轮询及下载。拒绝的请求另计，失败率按失败数除以完成数计算。服务端识别 JSON 和 SSE 的用量，包括 OpenAI、Responses、Anthropic 和 Gemini。标准 OpenAI 流请求开启用量报告。缺少用量、超出采集上限的响应显示为未报告。流式响应按单行和单个事件、普通 JSON 按单体最多观察 1 MiB，转发不受此采集上限影响。策略与累计用量落 MySQL，并发、自然秒和自然分钟计数保存在网关进程内，重启时清零。现有部署使用单网关，多个实例不能合并计算配额。统计记录不保存请求内容、响应、密钥和厂商 URL。

## 启动配置

| 配置名 | 默认值及约束 | 作用范围 |
|---|---|---|
| STUDIO_MODEL_GATEWAY_PORT | 18118，1–65535，仅 127.0.0.1 | 来自共享 application.yaml，所有调用服务需要同一端口，定制时统一设置环境变量 |
| STUDIO_MODEL_GATEWAY_THREADS | 144，129–512 | 平台网关工作线程上限 |
| STUDIO_MODEL_GATEWAY_QUEUE | 64，1–1024 | 平台网关等待队列及监听积压上限 |
| STUDIO_MODEL_GATEWAY_KEEPALIVE_SECONDS | 30，1–600 | 空闲工作线程留存秒数 |
| STUDIO_MODEL_GATEWAY_MAX_REQUEST_BYTES | 134217728，1024–536870912 | 最大上行请求体字节数 |
| STUDIO_MODEL_GATEWAY_TOKEN_FILE 或 STUDIO_MODEL_GATEWAY_TOKEN | 无默认值，二选一，32–512 个可见 ASCII 字符的独立随机令牌 | 仅平台、运行时以及需要直接运行模型的官方数据平面 |
| STUDIO_MODEL_ALLOWED_ENDPOINTS | 默认空，逗号分隔的受控地址 | 平台与运行时共同批准的目标地址，不能由请求修改。生产模型来源继续由 STUDIO_MODEL_ALLOWED_ORIGINS 限制 |

上述启动项变更需要重启。私密文件要求绝对路径、属主为启动用户、权限 0600、无符号链接。各环境独立生成令牌。轮换时先暂停新调用，在各角色的私密目录同步替换，重启各角色并复测。Compose 下在 platform、runtime 各自的只读挂载目录提供同一环境的 model-gateway-token 文件。不得发布网关端口。local_stack.py 在本机私密状态目录首次启动时自动生成。无调用身份时模型请求失败，不尝试直连。

## 迁移与回退

1. 先备份平台库并验证可恢复性。新库通过 schema-ddl 包含建表和初始行。存量库先检查 studio_model_gateway 表及保留行。已有表的环境不得重复建表、初始化或清零统计，旧版可空 request_key 和 operator_id 列无需删除。仅缺表时经批准用迁移账号在目标平台库执行一次 [model-gateway.sql](../../studio-platform-java/src/main/resources/db/platform/model-gateway.sql)。已有表缺少 rps 列时，用迁移账号执行一次 [upgrade-model-gateway-rps.sql](../../studio-platform-java/src/main/resources/db/platform/upgrade-model-gateway-rps.sql)。所有存量表在确认 rps 列存在后再执行 [upgrade-model-gateway-limits.sql](../../studio-platform-java/src/main/resources/db/platform/upgrade-model-gateway-limits.sql)，统一默认值和已有数据。旧版的 0 或超额限频值按新上限处理。未编辑过的并发 64 调为 50，已编辑的合法值保留，超过 100 的并发改为 100。核对超时、修订号与累计统计不变。新平台读取旧表时也按上述规则限制请求。缺少 rps 列时每秒限额固定为 100，尝试调整为其他值返回 503。运行账号仅需对新表 SELECT 和 UPDATE。无需搬迁厂商密钥、模型或历史调用。
2. 核对表内恰有一行，只有新建表的初始 revision 应为 0。统一更新平台、执行、评测和工作台制品，官方数据平面的扩展目录需要包含 studio-contracts。核对管理员可读、普通成员被拒，在隔离环境调低限流后对同一模型连续调用，确认超限请求未到厂商。恢复设置后核对成功、失败和拦截计数。
3. 回退时暂停新请求，同步恢复前一版各端制品，保留新增表和 rps 列以便恢复和核对。回退到仅支持分钟配额的版本后，秒限额不再生效。无需清空已有模型数据。生产迁移、停服和恢复须单独授权。

## 每秒请求上限验证

- 契约测试 `node --test studio-contracts/test/model-gateway.test.mjs` 通过 2 项，覆盖旧请求缺省和新版回执要求。
- 隔离构建选择 `GatewayServerTest` 和 `ModelGatewaySettingsApiTest`，分别通过 13 项和 2 项。回环 WebSocket 跨模型、跨秒和跨分钟验证超限请求被拦截，调整策略不清零额度。平台通过 H2 临时库验证默认值、旧表、迁移更新语句、持久化、幂等重放、权限和审计回滚。MySQL 的 ALTER TABLE 未在共享库执行。
- 工作台 `ModelGatewaySettings.test.tsx` 通过 12 项，覆盖默认值、限额边界、并发、超时、旧接口兼容和冲突回读。以上测试没有修改共享库或请求真实厂商。

## 首次实现验证记录

- WebSocket 版隔离构建通过。网关 4 项、底座 25 项、平台 59 项定向测试全部通过，无跳过。受控厂商用回环服务模拟，真实 WebSocket 完成握手、复用、并发隔离、取消及断开后的新请求重连。模型目录限流、底座流式用量、异步媒体结果未知、凭据隔离及 96 MiB 媒体路径有对应测试。
- 设置接口使用真实路由和 H2 兼容表验证权限、修订冲突、重复保存及持久化。没有对共享 MySQL 执行 DDL。协议正反例 1 项、启动与隔离检查 70 项通过。四模块 jdeps 无包循环，业务存储检查、含前端产物的凭据检查均无发现。
- 工作台生产构建与 15 项前端边界检查通过。首次全量单测 991 项通过、22 项失败。将当时有失败的卡片编辑、创建队列、技能流和模型网关设置页四个文件一起重跑，51 项通过。复跑延长了单项测试超时，期间技能流测试随并行改动更新。没有重新跑整套前端测试。
- 使用生产前端及受控接口数据核对 1920×1080、1440×900、760×900、390×844，测试成功保存与冲突保留输入。截图位于本机 output/playwright/model-gateway。未构建容器，未使用真实厂商凭据，未发布到共享服务。

## 规范复查与修复

- 调用链修改涉及 studio-contracts 的 GatewayConnection、GatewayInterceptor、GatewayStream、GatewayWire 和 ModelGateway，studio-model-gateway 的 GatewayServer、ProviderTargets、UsageMeter、GatewayTraffic。平台和底座各自显式复用一个连接。调用方的读写超时独立生效，取消未读流会终止对应请求，断线不重发，释放并发位后再完成请求。修复多行 SSE、Gemini 终态、错误及截断统计，保留模型目录的禁用缓存请求头。跨主机要求 TLS。
- 平台 ModelGatewaySettingsApi 和 ModelGatewayStore 复用工作台授权和事务。设置页 ModelGatewaySettings、useModelGatewayPolicy、modelGatewayPolicy 处理授权失效、回读和版本冲突。部署侧 run_backend、local_stack、compose 对齐角色和端口。底座使用 AgentScope 2.0.5 对应的 OkHttp 5.3.2，平台使用 4.12.0。检查独立制品，运行时只有一份 OkHttpClient 实现，每个可执行包各一份 Logback 绑定，未打入网关测试包。
- 在 output 下隔离构建，分别执行 `./mvnw -o -pl studio-agent-java -am verify` 与 `./mvnw -o -pl studio-platform-java -am verify`，以 `-Dtest` 选取网关、设置路由、模型目录、决策、语音、异步媒体、原生底座和应用启动测试。两次构建均通过，去重后网关 10、平台 59、底座 26 项，失败与跳过均为 0。曾遇到体验渠道构造参数变更不同步，相关文件同步后重新编译通过。四模块 `python3 studio-deploy/check_backend_layout.py` 均无包循环。
- `node --test studio-contracts/test/model-gateway.test.mjs` 通过 1 项。在 studio-deploy 执行 `python3 -m unittest test_backend_profiles test_preview_environment test_source_secrets test_local_stack test_preview_runtime test_repository_layout` 通过 72 项。Java 接口测试同步读取合同正反例，验证未登录、撤权、写入、审计失败回滚、跨修订重放、拒绝同键异参及恢复。
- studio-web 的 `pnpm build` 通过。`pnpm test` 边界测试 15 项通过，单测 1028 项通过、7 项失败，无跳过。用 `pnpm exec vitest run --reporter=default --testTimeout=30000` 复测三个失败文件和 ModelGatewaySettings.test.tsx，70 项通过、5 项失败。模型网关 9 项全部通过，创建队列和卡片编辑复测通过。剩余失败位于 SubmissionInteractions.test.tsx 的智能体事件预览和提交核对，测试仍模拟定时读取，调试会话正在迁移到事件推送。未修改该模块，也未将全量前端测试记为通过。
- Playwright 操作生产前端构建，接入本机 Java 路由和 H2 临时库。通过回环 WebSocket 访问受控厂商，三次请求返回 200、503、429，下游实际收到两次。刷新看到调用 2、拦截 1、失败率 50%、累计 74 Token。并发保存返回 409，刷新保留已编辑的限流字段并采用最新并发值。撤权后 PUT 403，页面隐藏数据。四个尺寸的截图位于本机 output/playwright/model-gateway/audit-*。本次未写共享库、未构建容器、未连接真实厂商、未切换预览或部署。回退沿用上文步骤，保留已存在的策略、统计与幂等回执。
