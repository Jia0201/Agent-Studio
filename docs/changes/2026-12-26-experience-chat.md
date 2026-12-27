# 智能体验预览连接、回复增量与历史分页

## 原因

旧版预览端在新建对话时重新加载独立 H5。每次连接需要工作台签发临时票据、H5 兑换消费凭证，两次请求有先后关系。原先两端重复读取已锁定的数据，消费凭证校验还会加载整个体验草稿。发送时输入框一直等服务端回执，原有历史投影省略了公开正文增量，页面每隔 5 秒才读取一次。单凭脚本大小或整轮耗时无法确定模型首字延迟。

## 处理与边界

- [工作台](../../studio-web/src/features/experience/ExperiencePage.tsx)按用户、空间、体验、页码和页长获取[预览记录](../../studio-contracts/docs/experience-directory.md)。侧栏使用通用分页，支持折叠。执行区仅展示简要状态、一次耗时、Session ID 和 Trace ID。历史标题缺失时使用序号与创建时间。
- [独立 H5](../../studio-mobile/src/lib/useChat.ts)和工作台在相同草稿、有效连接下新建对话复用原授权首页。旧会话继续使用固定版本。工作台保存并新建时，修订变化会重新授权。主动重连、刷新页面或新开窗口会重新请求预览。访客按公开发布授权加载。已删除未被页面引用的工作台 useMobileExperience 轮询实现，回执校验和固定版本测试迁至实际的独立 H5。
- [登录预览](../../studio-platform-java/src/main/java/io/agentstudio/platform/channels/ExperiencePreviewAccess.java)使用[直接授权](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/ExperiencePreviews.java)。工作台通过一次请求获得预览授权和首页，与加载 H5 并行。来源、登录、当前成员资格、修订和发布引用在服务端核验。重试使用与登录及请求绑定的认证密文。H5 仅在内存持有预览凭证。已删除两种预览票据、兑换、客户系统登录和集成密钥接口。非公开发布不会自动转为公开。
- [固定版本正文复用](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/ExperienceContent.java)只缓存校验过摘要的不可变首页与配置内容。按所有者租户、空间、用户、资源类型、标识、版本和摘要隔离，最多 64 项，每项至多 128 Ki 字符，5 分钟过期。每次先查当前授权和归属，重新校验策略，缺失时按固定版本回库。登录态、凭证、请求授权对象、聊天消息均不缓存。
- [会话绑定](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/ExperienceSessionDirectory.java)新会话沿用网关的 `exec_` 标识。平台从请求计算创建键，网关在授权范围内按创建键和已有唯一索引防重。网络调用在事务外。收到网关回执后，在一个短事务内插入执行记录和完整体验绑定。预览重新核验登录和成员资格，公开入口核验发布者资格。创建结果未知时不自动重发。再次提交相同键不会重复建会话或产生空白历史。旧 UUID 会话继续使用原绑定，历史按体验和现有访问身份过滤后统一分页。
- [生产装配](../../studio-platform-java/src/main/java/io/agentstudio/platform/bootstrap/WorkbenchConfiguration.java)要求对话首页和智能体验使用 execution 模式、隔离网关数据面与 WebSocket 端口。平台与执行网关的 `STUDIO_AGENT_EVENT_WS_PORT` 须一致。未配置或不可用时禁止改道 HTTP 消息投递。历史附件仍按本地会话和文件归属校验。
- [平台消息通道](../../studio-platform-java/src/main/java/io/agentstudio/platform/channels/ChannelReplyStream.java)按[网关协议](../../studio-contracts/docs/gateway-event-socket.md)每轮只提交一次，复用本轮连接接收回执和事件。发送直接使用回执中的运行标识和输入前序号。网关断开时由共用客户端按序号续订。配置、会话登记、取消、历史和文件等接口保留各自的授权检查。
- [独立 H5](../../studio-mobile/src/lib/useTurnFeed.ts)发送后立即展示文本和独立附件，按[实时回复合同](../../studio-contracts/docs/experience-reply-delta.md)消费一条 SSE。登录预览与公开访客均接收本会话主回复正文增量。单独的对话首页仍只接收渠道可见的运行状态和最终正文。终态替换正文并关闭订阅。工作台在会话首次绑定时刷新一次列表，结束后读一次管理详情。
- 浏览器连接中断只续订。运行途中恢复时平台可一次性读取先前证据以恢复附件和确认状态。仅当旧回执缺少运行标识时，H5 主动核对一次会话。明确拒绝时恢复输入与附件，结果未知时保留原幂等键，不自动重发。
- [文件能力](../../studio-contracts/docs/sandbox-files-v1.md)在用户点回形针时按需查询。纯文字默认省略 `fileAccess` 和 `attachments`。上传附件或选择「本轮生成文件」后只对当轮开启。

## 统一网关会话 ID

- 工作台预览、公开体验、H5 合同、文件下载和观测使用相同 Session ID。仅会话字段兼容网关格式和旧 UUID。保留租户、空间、体验及当前访问身份校验，避免不同登录或访客读到彼此的记录。未新增用户表或登录流程。
- 共享执行包中 [ExecutionSessions](../../studio-platform-java/src/main/java/io/agentstudio/platform/execution/ExecutionSessions.java) 负责新会话，普通续聊只读取已绑定会话。[ExecutionTurnDelivery](../../studio-platform-java/src/main/java/io/agentstudio/platform/execution/ExecutionTurnDelivery.java) 将体验原文提交给网关，不执行知识预检索、片段缓存或知识回执写入。未增加新的网关检索能力。登录和知识访问策略仍生效。
- 发布及预加载时记录网关已确认的注册引用，按所有者、应用、修订和摘要定位。引用缺失时只读取已有注册的标识、运行时和代次，兼容历史命名空间。普通首发和续聊均不请求能力目录。显式脚本仍需能力检查。普通文本无需提前保存上下文，只保留防重复投递和受理回执。事件起点由回执返回，用于断线续订。

### 发送路径

- 普通文本首发和续聊都先验证登录状态及成员资格。一次查询按体验和访问身份找首发幂等键或现有绑定，并匹配版本摘要和最少的文件策略字段。首发重试命中同一绑定时复用已有会话，改变输入则拒绝。旧版未完成的创建记录只允许恢复已确认的结果。
- 首发只调用网关创建会话，收到真实 ID 后写入执行记录和体验绑定。续聊直接读现有会话。普通文本无需读取智能体正文、查询知识库权限、读取编译快照或重新注册。公开访客不得使用需要成员身份的知识资源。脚本和文件仍需独立授权。
- 投递记录的唯一键阻止同一轮重复提交。普通文本在投递前写入一次，WebSocket 受理后批量写入回执内容并更新投递状态。流式订阅复用版本标识，只按回执中的运行标识和起始序号订阅。管理详情和主动恢复历史单独计量。
- SQL 按平台请求线程执行的 JDBC 语句计数，批量写入计一次。HTTP 控制请求指平台到执行网关的请求。浏览器发送、SSE、后台回调、网关内部持久化和模型调用分开计量。

### 2026-12-26 更新后的验证

原 18100 平台 `8cc823ea960b` 和原 18108 执行网关 `c7551c4192b1`。按同一请求的访问日志和网关客户端日志关联，以下数据互不累加。只有一次新会话样本及一次重启前已打开网页的续聊样本，没有补发消息。

| 操作 | 提交前 SQL | 到 WebSocket 提交 ms | 请求 SQL | SQL 用时 ms | HTTP 受理 ms | 平台到网关的 HTTP 控制请求 |
|---|---:|---:|---:|---:|---:|---|
| 新建后发送 | 5 | 832 | 7 | 190 | 1677 | 3，命名空间查询、创建及建会话 |
| 重启后原页面续聊 | 5 | 442 | 7 | 180 | 1458 | 0 |

- 两轮均只提交一次 WebSocket，HTTP 受理均为 202。新建样本后续执行失败，不能据此宣称整轮成功。此次授权阶段 1 条，固定绑定核对 1 条，创建阶段 2 条，投递防重 1 条，回执 2 条。共享客户端首次访问动态命名空间时仍会查建命名空间，本轮没有改动其公共行为。
- 原页面续聊的授权阶段用了 2 条，启动后首页缓存为空时会多读一次首页。绑定核对 1 条，恢复执行信息 1 条，投递防重 1 条，回执 2 条。该轮 SSE 持续 33.317 秒，共返回 22 段、813 字。按运行库写入时间，开始至首段正文为 24.280 秒，首段至末段相隔 8.887 秒。没有采集当时浏览器的实际绘制时间。
- [受控平台测试](../../studio-platform-java/src/test/java/io/agentstudio/platform/channels/ExperienceStorageTest.java)验证了普通预览授权后，注册预加载命中与未命中的两种首发均不超过 7 条 SQL，后续同会话不超过 6 条。显式配置沙箱的版本仍按原逻辑加载文件及脚本权限所需的固定配置。
- 已授权公开访客原先只能接收最终结果。现与登录预览共用主回复增量投影，原始事件、其他会话、推理和子任务内容不开放。Java 测试在发送终态前依次读取两个独立增量。H5 测试覆盖分段 UTF-8、重复帧、序号和跨会话拒绝。原 Chrome 使用合成数据做两次受控回放，每次一条订阅，第一段和第二段均在终态前可见。未再调用真实智能体。
- 最后一次平台部署只替换 `GrantedExperienceExecution.class`，其余条目与 `8cc823ea960b` 逐项一致，现有 `18100` 包 `d9f96137e82a` 的流式类和 Maven 验证产物一致。健康检查通过，直连与 H5 代理未授权订阅均为 401。原 `18108` 未重启。访客回退时按原启动参数恢复 `8cc823ea960b`，不修改数据库。
- 末次验证通过平台 41 项、Java 合同 1 项、Node 增量合同 2 项、H5 lib 60 项和类型检查。独立网关 33 项通过。平台与网关无包循环，存储与凭据检查无命中。此前较宽的平台验证 133 项中 132 项通过，独立库迁移 1 项跳过。未部署生产环境，未验证实体手机。

### 优化前实测

2026-12-26 19:44 至 19:47，原 Chrome、原工作台和 H5、原 18100 平台包 `8b3901e80a6e`、原 18108 网关、业务数据分析助手。按请求标识关联平台访问日志与 WebSocket 提交时间。每行各一次，毫秒取整。提交前从平台收到发送请求算起，包含新会话的网关控制请求。受理耗时包括提交、等待回执和落库。整轮取页面显示值，不能与受理相加。

| 操作 | 提交前 SQL | 到 WebSocket 提交 ms | 请求 SQL 合计 | SQL 用时 ms | HTTP 受理 ms | 整轮 |
|---|---:|---:|---:|---:|---:|---:|
| 打开预览，首页已加载 | — | — | 4 | 103 | 196 | — |
| 平台切换后该体验首次发送 | 11 | 1330 | 13 | 387 | 1810 | 13.72 秒 |
| 同一会话续聊 | 5 | 206 | 7 | 205 | 700 | 12.07 秒 |
| 同进程再次新建，使用相同首句 | 10 | 730 | 12 | 351 | 1220 | 20.94 秒 |

- 首次发送加载配置正文多 1 条 SQL，创建阶段还多一次网关读取。新会话创建阶段分别耗时 871 和 526 毫秒，均为 6 条 SQL。后一次能力目录 GET 用时 3 毫秒，创建会话 POST 用时 157 毫秒，均包含在 526 毫秒内。续聊没有这两次控制请求，读取已绑定会话用时 30 毫秒，1 条 SQL。
- 再次新建的 12 条 SQL 分布为授权 1、幂等键和固定配置 2、准备并登记会话及完整绑定 6、投递幂等 1、回执 2。续聊 7 条依次为授权 1、绑定与配置 2、已绑定会话 1、投递幂等 1、回执 2。三轮的正文准备与提交前元数据保存均为 0 条。每轮只提交一次，均收到 202 和一条短正文增量。上一版样本提交前分别为 913 和 384 毫秒，重启后的第一次仍慢于上一版样本。
- 续聊后记录总数不变，刷新可恢复同一网关标识、两轮正文和 Trace ID。新建后增加一条记录。预览开发服务曾因旧 Vite 依赖缺少会话校验导出而停在加载中，现与工作台一致，开发时直接引用合同源码。未改动网关服务。
- 仅测普通文本。浏览器首字绘制、真实附件、断线恢复、物理手机、生产部署和容器构建未在本轮实测。独立迁移测试跳过，原库表结构无变更。

## 统一会话 ID 之前的基线

2026-12-26 使用原有 Chrome、工作台、H5 和业务数据分析助手。以下为 18100 访问日志中的单次样本。SQL 次数统计每个请求线程执行的 JDBC 语句，不含事务边界、网关内部数据库和独立回调。SQL 耗时已包含在请求耗时中。页面执行时间与流订阅时间重叠，不相加。

| 请求 | HTTP | SQL 次数 | SQL 耗时 ms | 请求耗时 ms |
|---|---:|---:|---:|---:|
| 预览授权，首次读取首页正文 | 200 | 5 | 133 | 259 |
| 预览授权，复用首页正文 | 200 | 4 | 104 | 214 |
| 纯文字首发受理 | 202 | 19 | 551 | 1347 |
| 同一会话续聊受理 | 202 | 13 | 367 | 834 |
| 首发 SSE，4 次正文增量 | 200 | 6 | 165 | 28512 |
| 续聊 SSE，1 次正文增量 | 200 | 4 | 140 | 11405 |

预览只请求一次 `preview-access`。常规 4 条 SQL 分别用于工作台认证、联合读取权限与固定版本、写入授权和审计。首次未命中固定首页缓存时多读一次正文。旧签发与兑换已删除。打开历史会话时需要额外校验会话归属，该次授权为 6 条 SQL、293 毫秒。

### 发送受理阶段

每轮只有一次 `POST /runs`。下表按请求内实际执行顺序列出各阶段的耗时和 SQL 次数，毫秒取整。提交到执行网关后按回执订阅同一轮。

| 阶段 | 归属 | 首发 ms / SQL | 续聊 ms / SQL |
|---|---|---:|---:|
| 当前授权和身份 | 智能体验 | 60 / 1 | 59 / 1 |
| 预占或读取绑定、加载配置与策略 | 智能体验 | 152 / 2 | 56 / 2 |
| 创建或恢复会话 | 共享执行层 | 343 / 6 | 30 / 1 |
| 校验归属并回填会话绑定 | 智能体验 | 115 / 1 | 0 / 0 |
| 幂等占用 | 共享执行层 | 32 / 1 | 32 / 1 |
| 事件游标 | 共享执行层 | 0 / 0 | 3 / 0 |
| 执行上下文 | 共享执行层 | 59 / 2 | 60 / 2 |
| 保存投递信息 | 共享执行层 | 143 / 2 | 138 / 2 |
| WebSocket 投递 | 共享执行层 | 246 / 0 | 253 / 0 |
| 保存回执 | 共享执行层 | 193 / 4 | 200 / 4 |

- 首发的 19 条中，智能体验 4 条、共享执行层 15 条。续聊的 13 条中，智能体验 3 条、共享执行层 10 条。差额来自新建会话比恢复多 5 条，以及首次回填绑定多 1 条。
- 同一平台版本、同组问题，原先无附件也默认开启文件工具，首发受理为 23 条、1865 毫秒，续聊为 17 条、1052 毫秒。按需开启后，两轮的执行上下文均由 6 条降至 2 条，打开页面也不再预查文件能力。调整前首轮在受理后调用文件工具失败，仅比较受理阶段。
- 调整后两轮均收到正文，页面显示执行耗时分别为 28.58 秒和 11.53 秒。首轮订阅超过 15 秒，包含一次权限复核。浏览器首字绘制时间未采集。
- 首发绑定后工作台刷新一次列表，6 条 SQL、283 毫秒。两轮结束后管理详情各读取一次，均为 8 条 SQL，分别为 360 和 375 毫秒。续聊无列表刷新。两个时间段内日志还各记录 4 次独立的 `/internal/agent-models` 请求，每次 1 条 SQL。未按调用标识归因，单独列出，不计入受理请求。
- 初次切换时旧网关缺少注册引用，首发返回 503。平台与网关版本一致后验证了历史恢复、旧附件下载入口、独立预览、新建、两轮回复和文件选项开关。未在浏览器实际生成或上传新文件。
- 隔离测试使用 H2、HikariCP 和回环 WebSocket 测试网关。每组 20 次，冷预览、首发、续聊的单次 SQL 数分别为 5、12、7，固定版本复用后分别为 4、10、7。该数据仅检查查询回归。

### 受理后为什么仍有等待

上述两轮各有一次 WebSocket 提交。执行网关记录的收帧到进入 AgentScope 用时分别为 238 和 251 毫秒，已经包含在发送受理时间内。执行与回执落库有重叠。两轮的事件顺序均与当时的平台团队编排逻辑（后续已切换至[原生协作](2026-12-26-native-teams.md)）一致。下表按运行库同一轮各对模型请求开始、结束事件的写入时间相减，含框架和事件存储开销，不能当作模型厂商的纯推理时间。

| 串行阶段 | 首发 ms | 续聊 ms |
|---|---:|---:|
| 制定计划 | 5114 | 2914 |
| 选择成员 | 2870 | 2391 |
| 成员执行 | 9821 | 2537 |
| 汇总回复 | 9478 | 2575 |
| 四段合计 | 27283 | 10417 |

[执行引擎](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/IsolatedRuntimeEngine.java#L608)将成员结果交给汇总步骤，不直接向用户推送中间内容。两轮从 `session.run_started` 到第一条 `agent.output.delta` 入库分别为 27.206 秒和 11.205 秒，均在第四次请求内。数据来自已有两轮的事件类型、顺序和时间，未读取消息正文，未重发请求。两轮问题和输出长度不同，不能将整轮时差归因于建会话。

## 本次验收与文件范围

- 会话 ID 与投递涉及 `execution/{ExecutionLinks,ExecutionSessions,ExecutionTurnDelivery,OfficialRunExport}.java`、`validation/RequestFields.java`、`channels/ChannelFiles.java`、`resources/SessionFiles.java` 和 `db/platform/experience.sql` 的字段说明。
- 合同涉及 `experience-directory`、`experience-reply-delta` 的 Schema、样例和测试，以及 `h5-control.ts`、`legacy/agent/sandbox.ts`。页面涉及 `studio-mobile/vite.config.ts`、`src/lib/channel.ts`、工作台 `H5Frame.tsx` 和 `api/experienceApi.ts`。

- `channels` 下的 ExperienceConsumers、ExperiencePreviewAccess、ExperiencePins、ExperienceChannelApi、GrantedExperienceExecution 处理直接授权、会话和固定配置。
- `persistence` 下的 ExperiencePreviews、ExperienceSessionDirectory、ExperienceContent、ConfigurationStore、WorkspaceQueries、PlatformSchema 负责关系映射、查询、缓存和启动结构检查。PlatformBaseline 与测试用 ProjectionFixture 加载新增脚本。
- ExperienceConsumersTest、ExperienceStorageTest 覆盖幂等、并发授权、回滚、过期、来源、成员撤销、冷缓存恢复、历史兼容和语句上限。
- 本轮定向 Maven 验证通过平台 112 项、合同 3 项，未提供独立 MySQL 迁移测试端口，跳过 1 项。平台 28 个包无循环，业务存储和工作区凭据扫描均为 0 命中。

```sh
./mvnw -o -pl studio-platform-java -am -Dstudio.build.directory="$PWD/output/experience-1226/java-unified" -Dsurefire.failIfNoSpecifiedTests=false -Dtest='Experience*Test,OfficialRunExportTest,SessionFilesTest,GatewayTurnsTest,DelegatedResourcesTest,GrantedExperienceExecutionTest,ChannelReplyStreamTest,MobileExperienceApiTest,MobileChannelApiTest,PublishedExecutionTest,WorkbenchModulesTest,PlatformMigrationTest' verify
python3 studio-deploy/check_backend_layout.py --module studio-platform-java --build-root output/experience-1226/java-unified
python3 studio-deploy/check_business_storage.py
python3 studio-deploy/check_source_secrets.py
```

### 前端和合同

Web 体验模块 77 项、H5 71 项、Node 体验合同 22 项通过，均无失败或跳过。两端类型检查通过。H5 已按现有工作台来源构建。服务实测使用原有 5180、5181 和现有 Chrome。真实手机及生产环境未验收。

```sh
node --test studio-contracts/test/experience-*.test.mjs studio-contracts/test/h5-control.test.mjs
(cd studio-mobile && pnpm test && VITE_STUDIO_PARENT_ORIGINS=http://127.0.0.1:5180 pnpm build)
(cd studio-web && pnpm exec vitest run src/features/experience && pnpm typecheck)
```

## 数据库升级与回退

1. 现有平台库只需执行一次[新增预览授权表](../../studio-platform-java/src/main/resources/db/platform/experience-preview.sql)。[会话绑定表](../../studio-platform-java/src/main/resources/db/platform/experience.sql)已存在时无需重建。新库由基线加载两个文件。应用启动仅核验结构。
2. 本次在平台测试库新增 `studio_experience_preview_access`。新版预览和对话验证通过后，核对旧表为空且无外键、视图、触发器依赖，已删除 `studio_experience_preview`。未删除绑定表、历史会话或附件。
3. 应回退至同时支持直接授权和网关会话 ID 的同协议包。仅识别 UUID 的版本无法打开新会话。退回旧票据包必须先恢复备份的旧表结构，并同步回退工作台与 H5。保留新表、会话和已受理消息。重新打开预览，不重发结果未知的消息。
