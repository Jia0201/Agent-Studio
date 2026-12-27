# 首页创建助手的消息队列与底座切换

## 行为

- 首页在「草稿」右侧恢复创建助手模型选择，取代 12 月 22 日隐藏入口的做法。优先使用当前空间的个人默认模型。手选结果仅随本次首条消息提交，直接发送与入队均使用 builderDeploymentId。新建会话重新读取默认值，已有会话和目标 Agent 各自保留原配置。
- 服务端按租户、空间、用户和创建会话保存消息与本轮附件，复用 V3 操作表和有序值存储。首条消息入队成功即写入会话地址。入队前输入框保留原文，回执丢失时用原键核对。每个会话最多 20 条，包含执行中的消息。未发送的输入不进入队列。
- 刷新或切换会话后，首页为仍有任务的会话显示继续入口。离开时已受理的请求继续执行。回到原会话后先读最新草稿和队列，正在执行时只订阅原请求的终态，批准或拒绝待确认变更后继续。明确失败时暂停，手动重试使用新键，仍排在原位置。
- 同一会话用行锁串行领取队首，派发键由消息标识确定。操作回执、草稿版本和出队在同一事务提交。成功或移除后清理暂存数据并保留去重记录。队列读取只返回附件名。未升级平台继续使用原有页面临时队列，联调需同时更新平台和工作台。
- 应用底座支持手动选择及对话提案。应用共用同一底座。明确目标后，助手按[创建协议](../../studio-contracts/docs/agent-builder.md)生成增量，智能确认及逐步确认下等待用户批准。更换底座时清除旧的专用压缩参数，保留兼容的模型和成员。创建助手自身继续使用原底座，个人默认模型不变。
- 成员职责独占一行，支持多行编辑。上下文压缩与执行限制在同一区域显示，窄屏分行。

## 创建助手执行步骤

旧版把会话校验、隔离和提交回执排进聊天记录，多次模型请求只显示一次。新版聊天区按本轮根运行的事件显示模型调用、工具调用及其返回、后续循环和回复。模型请求进行中显示「正在思考」，有可见回复片段时显示「正在接收回复」。不输出模型内部推理、参数、工具输出正文或会话标识。

- 协议在 [agent-builder.md](../../studio-contracts/docs/agent-builder.md)、`agent-builder.v1.schema.json`、`agent-builder-steps.json` 和 `agent-builder.test.mjs`。真实执行步骤随进度帧发送，无需另加请求头。不从草稿推测调用或轮次。
- 平台通过 `AgentBuilderApi` 和 `BuilderEventStream` 接入，`BuilderRunRecords` 保留原权限检查与回收凭证，`BuilderAgentSteps` 只投影已授权的根事件。同一命令每次只发送新增步骤，终态与草稿共用原有事务。没有新表、外部请求或后台任务。
- 工作台的 `session.ts`、`replyStream.ts` 按会话请求和校验步骤，十进制字符串序号在单轮内去重。相同序号内容冲突时核对原请求。连接中断后等待终态快照，期间不推断活动或重发。展示由 `BuilderWorkspace.tsx`、`BuilderRecords.tsx` 和 `builder.css` 负责。
- 回归覆盖 `BuilderRunRecordsTest.java`、`BuilderApi.test.tsx` 和 `builderHarness.tsx`。两端与协议使用同一批[步骤样例](../../studio-contracts/fixtures/agent-builder-steps.json)，包括超过 JavaScript 安全整数范围的相邻序号、未知工具和额外私密字段。

## 首页逐字回复与执行网关

- `AgentBuilderApi` 在取得本次执行资格后校验网关的会话范围、内部认证和 WebSocket 推送配置。首发、续聊和排队派发共用 `BuilderRuntime.generateAgent`。缺少[事件通道](../../studio-contracts/docs/gateway-event-socket.md)时拒绝生成，禁止直连底座、模型或退回 HTTP 轮询。读历史、改草稿与已完成请求回放不创建运行。
- `replyStream.ts` 校验网关派发、回复、会话回收与终态的顺序。只在收到本次派发记录后展示增量。`session.ts`、`useBuilder.ts` 和 `useBuilderQueue.ts` 对本次生成的返回值及断线后核对的同一请求使用相同的回执校验。缺少凭证时保留输入，不自动重发。
- `BuilderWorkspace.tsx` 在增量到终态之间保留同一条回复，复用 `BuilderReply` 按字素呈现，长片段加速追上。终稿修正、已完成的历史以及减少动态效果模式直接显示正文。向上滚动阅读时暂停跟随。展示不阻塞下一条入队。
- 无数据库或模型配置变更。上线需同步更新工作台、平台及执行网关，确认平台与网关的 `STUDIO_AGENT_EVENT_WS_PORT` 配置一致。

## 恢复正在执行的创建会话

- 工作台在原会话上发起一次只读 `follow`，只传执行键和等待时限，不附消息、模型或草稿。切换会话时取消客户端等待。首页不再每 1.5 秒查询快照。正常派发仍由平台经 `ExecutionLinks.send` 提交一次，`followTurn` 消费执行网关同一轮事件。工作台不接收网关原始帧。
- 平台先按租户、空间、用户、会话和执行键订阅，再读持久化快照。已结束时直接返回。等待时不持有数据库连接或事务。提交或失败后唤醒同进程订阅者，其他实例提交时最迟在等待到期后重新核对一次快照。仍未结束、连接中断或回执不匹配时暂停队列，保留原键，允许手动核对。
- 先更新平台再更新工作台。回退按相反顺序。不增加数据表、运行配置或新的网关入口。恢复只返回最新快照，不回放断开期间的逐字输出。

## 首页发送开销

### 当前实现

空闲时，工作台用一次会话 POST 提交 `dispatch` 和 `enqueue`。服务端验证登录身份、空间成员、命令、附件授权和消息键。队列事务提交后发出受理回执，释放会话锁，再调用统一执行入口。执行期间发来的下一条消息只入队，轮到时按原键领取。重复请求、旧版本、等待确认和结果未知时不得越过队首。

| 首页队列操作 | SQL 执行次数 | 内容 |
|---|---:|---|
| 空闲首条 | 4 | 建会话并占用本轮、存正文、写队列项、写执行记录 |
| 空闲续聊 | 7 | 锁定会话、合并读取回执与队首及草稿引用、读取草稿、存正文、写队列项、写执行记录、标记执行中 |
| 已单独入队再领取 | 首条 ≤ 8，续聊 ≤ 9 | 分别在入队与领取时处理会话锁和队列顺序，领取时只取队首正文 |

以上仅为 H2 纯文本用例中首页持久化操作的 JDBC 执行次数。会话 POST 由工作台发往平台。首页调用方无额外的 HTTP 控制请求，未计入平台登录鉴权和共享执行层内部的 SQL、HTTP 或 WebSocket，不能用此表代替全链路实测。

- 首页将用户身份、本会话选择的模型、本轮输入和幂等标识交给 `BuilderRuntime.generateAgent`，沿用共享网关接入和授权文件通道。用户消息中不附加目录、历史或草稿。首页不直连底座，不上传工作区或注册助手。索引保留模型选择和登录后的异步预热通知，发送和收到回复不重复拉取索引。
- 执行侧负责获取授权资源和上下文。首页按提案协议接收资源 UUID 和知识库版本，保留结构校验和用户确认。首次生成后读取一次个人默认部署偏好用于新应用。草稿编辑、提案和确认不查资源目录，也不授予执行权限。保存时沿用应用配置服务的授权检查。
- 本次涉及工作台 `useBuilder.ts`、`session.ts`、`BuilderWorkspace.tsx`，平台 `AgentBuilderApi`、`BuilderProposal`、`BuilderCatalog`、`BuilderStore`、`BuilderQueue`，首页创建助手的工作流说明、命令与提案协议、样例及相关测试。未改变数据表、共享执行包、底座或 Skills 管理模块。

### 历史基线（合并入队与派发之前）

- 2026-12-26 隔离测量使用 H2 和本机回环网关。首页 5 个样本都是新会话首条消息和新注册。每次入队 6 次 JDBC 执行，派发至网关收件 36 次。共 32 读、10 写，直接引用 13 个表或视图。首次访问网关前为会话和队列 12 次、资源和权限 12 次、卡片与默认模型各 1 次。准备过程中另有资源和权限 7 次、编译快照 9 次。
- 网关控制请求包括 3 次查询、创建文件工作区、写 4 个文件、发布工作区、注册 Agent 和创建聊天。另有一次 WebSocket 业务提交。该口径未统计新聊天的事件历史校验。108.9 毫秒是到网关收件的中位数，未测模型推理或首页同会话续聊。已注册的 Agent 可按标识查回，创建助手每轮仍使用新的私有执行聊天。

### 历史对照（仅优化分开入队与派发的查询）

变更限于 `persistence/BuilderQueue.java`、`persistence/BuilderStore.java`、`persistence/BuilderStoreTest.java` 和本记录。未改执行包、底座、Skills、数据库或前端协议。

- 首次创建会话时直接使用插入成功后持有的行锁，省去查会话、查重和查容量三次读取。已有会话仍先加锁，在同一条查询中核对请求摘要和有效队列容量。跨会话复用消息键由所有者范围的唯一约束拒绝，事务回滚。
- 派发时按锁定的会话修订号与当前草稿键，合并读取历史回执、队首和草稿引用。正文节点批量加载，其他队列项不随请求加载。旧修订或正在执行时只核对历史回执。首条和续聊分别保留入队、派发两个短事务，提交后才进入执行网关。
- 首页队列部分首次从 12 次 JDBC 执行降至 8 次，续聊从 13 次降至 9 次。保留持久化和幂等写入。下表分别替换优化前后的两个持久化类，其余代码和场景相同。范围从调用入队业务处理器到回环网关收到 WebSocket submit。

| 场景 | 首次访问网关前 SQL | 至网关收件 SQL | HTTP 控制请求 | 注册 | WS 提交 |
|---|---:|---:|---:|---:|---:|
| 新会话，未命中注册及编译快照 | 26 → 22 | 42 → 38 | 11 | 1 | 1 |
| 新会话，命中注册及编译快照 | 26 → 22 | 28 → 24 | 4 | 0 | 1 |
| 已有草稿续聊，命中注册及编译快照 | 26 → 22 | 28 → 24 | 4 | 0 | 1 |

每格前后各取一个 H2 隔离样本，纯文本、同一测试身份和模型配置。续聊使用预先写入的修订 1 草稿。回环网关按固定标识返回已注册的 Agent 和定义，收到提交即停止计数，不请求模型。若网关单独返回定义，还需读取定义。控制请求不包含执行聊天历史校验。注册复用是共享入口已有的行为，本次未改变。计数反映 JDBC 往返，不能推算线上延迟。

## 规范复核

- 本次按 `spce/06、09、12、15、16、17` 复查首页。修改范围为 `studio-web/src/features/studio` 下的 `StudioHome.tsx`、`HomeOverview.tsx`，`builder/` 下的 `BuilderWorkspace.tsx`、`BuilderRecords.tsx`、`BuilderEditor.tsx`、`BuilderPreview.tsx`、`replyStream.ts`、`session.ts`、`useBuilder.ts`、`useBuilderIndex.ts`、`useBuilderQueue.ts`，以及 `__tests__/` 下的 `BuilderApi.test.tsx`、`BuilderQueue.test.tsx`、`HomeOverview.test.tsx` 和 `builderHarness.tsx`。后端复核了 `AgentBuilderApi` 的网关准入和调用路径，未改动共享执行包。
- 只接收提交后、收到回复前的实时步骤和文字。收到的步骤按原始字符串序号核对终态，拒绝撤回和改写。仅终态的幂等回放仍可恢复。聊天区只展示 Agent 步骤和收到回复的时间，控制记录仍用于验证。
- 生成、队列核对和手动重新读取都检查会话与创建助手连接。核对失败保留原派发键，手动重读仍校验原执行回执。模型、卡片及首页统计复用工作台身份和空间范围，避免切换空间后读到旧缓存。
- 队列命令与普通会话命令共用字段定义。Java 与前端契约测试共用[正反例](../../studio-contracts/fixtures/agent-builder-queue.json)，入队时拒绝传入草稿、修订号或越权字段。
- 排队会话用 MyBatis-Plus 分页，首页默认每页 12 条。会话快照按消息顺序读取展示字段和附件名。派发时先核对原回执，再在会话锁内读取新任务的正文，提交事务后才调用运行服务。
- 前端将队列写入与会话目录查询拆开。入队回执丢失时，用户重试会先查询原会话。已入队或已完成的消息直接采用服务端状态，未找到时沿用原键提交。

## 验证

### 合并入队与派发

- `BuilderStoreTest.idleDispatchPersistsAndReservesWithoutReadingBackTheMessage` 断言首条 4 次、续聊 7 次，覆盖持久化、同键回放、跨会话冲突回滚和失败队首不可跳过。应用用例覆盖已撤销的技能不能随草稿保存。
- Maven 定向 verify 通过 58 项平台测试和 1 项合同测试。Node 创建助手协议 28 项通过。工作台 BuilderQueue、BuilderApi 和 BuilderRecovery 共 92 项通过，覆盖首发时不额外读取目录、排队、断线、刷新和切回原模型。前端依赖边界、类型检查和隔离目录构建通过。业务存储和源码敏感信息检查无发现，平台包依赖无环。
- 没有重启主程序或调用实际模型。执行侧是否能向助手提供当前会话最新草稿、资源和历史，以及共享网关的总开销，仍需在双方版本一致的运行环境核对。

### 首页入队与派发

- 首次构建遇到并行修改中的共享注册方法签名不一致。只编译首页持久化用例，在改动前复现首条 12 次、续聊 13 次超出预算。共享接口对齐后执行 `./mvnw -o -pl studio-platform-java -am -Dtest=BuilderStoreTest,AgentBuilderTest,BuilderOperationSignalsTest,BuilderEventStreamTest -Dsurefire.failIfNoSpecifiedTests=false verify`，26 通过、0 失败、0 跳过，打包通过。覆盖消息容量、幂等重放与冲突、跨会话防重、恢复、并发和事务回滚。
- `python3 studio-deploy/check_business_storage.py`、`python3 studio-deploy/check_source_secrets.py --include-dist` 均为 0 项发现。`python3 studio-deploy/check_backend_layout.py --module studio-platform-java` 无循环依赖。未连接共享 MySQL，未测试实际模型延迟或 MySQL 并发锁等待，未重启或部署主服务。

### 恢复订阅与发送链路复核

- 首页改动涉及工作台 `useBuilder.ts`、`session.ts`、`replyStream.ts`、`BuilderQueue.test.tsx`，平台 `AgentBuilderApi.java`、`BuilderOperationSignals.java`、`BuilderOperationSignalsTest.java`，以及契约 `agent-builder.md`、`agent-builder.v1.schema.json`、`agent-builder-queue.json`、`BuilderQueueContractTest.java`、`agent-builder.test.mjs` 和本记录。共享执行包仅作核对。
- 在 `studio-web` 运行 `pnpm exec vitest run src/features/studio/__tests__/Builder{Queue,Api,Recovery}.test.tsx --reporter=default --maxWorkers=1 --testTimeout=30000`，92 通过，0 失败，0 跳过。覆盖刷新、切换会话、终止订阅、失败暂停和按序派发。`pnpm test:boundaries` 15 通过，0 失败，0 跳过。`pnpm build` 通过，有分块大小警告。
- 工程根目录执行 `node --test studio-contracts/test/agent-builder.test.mjs`，27 通过，0 失败，0 跳过。`python3 studio-deploy/check_business_storage.py` 和 `python3 studio-deploy/check_source_secrets.py --include-dist` 均为 0 项问题。`python3 studio-deploy/check_backend_layout.py --module studio-platform-java` 无包循环依赖。
- `./mvnw -o -pl studio-platform-java -am -Dtest=BuilderQueueContractTest,BuilderOperationSignalsTest,BuilderEventStreamTest,BuilderStoreTest,BuilderSandboxTest -Dsurefire.failIfNoSpecifiedTests=false verify` 共 26 通过，0 失败，0 跳过，打包成功。先复现等待期内外部提交却返回结果未知，再验证到期读取持久化结果、拒绝跨用户或跨会话唤醒。
- 此次未启动独立应用服务、浏览器或真实模型，未覆盖多实例部署和代理超时，未重跑工作台全量测试。发送开销取自已有隔离样本，本次恢复改动不改变正常首发的统计。

### 本次规范复核

- 先用失败用例复现终态篡改或缺失、完成后的迟到帧、缓存未分空间、模型回执不匹配。继续复现手动重读跳过校验、控制记录提前显示为执行步骤。修复后按原场景复测，覆盖慢响应切换空间和仅核对不重发。
- 编译通过。工作台 `pnpm build` 完成类型检查及生产构建，仍有分块大小警告。平台 `verify` 完成编译、测试及打包。
- 工作台复查期间执行 `pnpm test`，边界检查 15 通过，Vitest 1016 通过、17 失败、0 跳过。其中首页 5 项已在修复后通过。其余 12 项为模型网关设置 3 项、评测 3 项、操场 5 项、卡片编辑 1 项（超时）。本次只处理首页，未改动其他模块，未重跑整个工作台。
- 最终在 `studio-web` 执行 `pnpm exec vitest run src/features/studio/__tests__/Builder*.test.tsx src/features/studio/__tests__/HomeOverview.test.tsx --reporter=default --maxWorkers=1 --testTimeout=30000`，107 通过、0 失败、0 跳过。单独复核 `pnpm test:boundaries`，15 通过、0 失败、0 跳过。
- 在项目根目录执行 `node --test studio-contracts/test/agent-builder.test.mjs`，26 通过、0 失败、0 跳过。以下 Maven 命令执行 42 项，全部通过，无跳过。回环通道和隔离存储测试仅覆盖测试内的网关、会话及持久化路径。

```sh
./mvnw -o -pl studio-platform-java -am \
  -Dtest='AgentBuilderTest,BuilderStoreTest,BuilderEventStreamTest,BuilderSandboxTest,BuilderRunRecordsTest,BuilderRuntimeTest,BuilderIsolatedRuntimeTest#homeRuntimeRefusesNativeOrIncompleteGatewayBeforeRegistration+gatewayProgressAndCleanupPersistBeforeReplay+gatewayPinsOwnerAndStreamsOnlyThePublicReplyBeforeCompletion+unavailablePreviewUsesGatewayReceiptWithoutRedispatch+executionModeDispatchesAndClosesExactlyOnce' \
  -Dsurefire.failIfNoSpecifiedTests=false verify
```

- `python3 studio-deploy/check_backend_layout.py --module studio-platform-java` 检查 28 个主包，零循环依赖。运行 `python3 studio-deploy/check_business_storage.py` 和 `python3 studio-deploy/check_source_secrets.py --include-dist` 均为零发现。改动范围内源文件最长 714 行。
- 本次未启动浏览器或共享服务，未进行多尺寸截图和真实模型联调。未构建容器或部署，验证结果只覆盖当前代码与本地构建。

### 网关与逐字显示

- 新增验证覆盖 `BuilderSandboxTest`、`BuilderRuntimeTest`、`BuilderIsolatedRuntimeTest`、`BuilderRunRecordsTest` 和首页的 `BuilderApi`、`BuilderReply`、`BuilderQueue`、`BuilderRecovery`。改动前，直连配置的命令已进入模型检查，前端会接受旧的直连凭证或缺少凭证的快照，且回复整段显示。
- 前端构建、15 项边界检查和 26 项创建协议检查通过。首页回归使用单个 worker，因本机负载在命令行将超时放宽至 30 秒。首次复查暴露历史步骤被计入本轮、长回复首帧显示多个字。修正后定向复查 12 项通过，覆盖这两项、无效网关凭证、首字及终稿、切换会话与刷新后排队消息只派发一次。未运行整个工作台的单测。
- 后端定向 Maven verify 通过 22 项。回环 WebSocket 协议测试覆盖 execution、required 两种模式的单次派发、可见增量、步骤落库、回收、重放及无预览终态。拒绝原生连接与仅配置 HTTP 的入口。一次旧测试数据漏发空闲事件，已终止该轮并用包含 `session.status_idle` 的数据完成复查。存储和凭据扫描均无发现，平台包无循环依赖。
- 本轮未重启共享主服务。浏览器未能打开临时验证页，没有发送真实对话，未核验部署后的首字时间和多尺寸页面。

### 执行步骤

- `node --test studio-contracts/test/agent-builder.test.mjs` 通过 26 项。`./mvnw -o -pl studio-platform-java -am -Dtest=BuilderRunRecordsTest,BuilderStoreTest,AgentBuilderTest -Dsurefire.failIfNoSpecifiedTests=false verify` 通过 24 项。均无失败和跳过。覆盖重复轮询、越权拒绝、并发冲突、事务回滚及重启恢复。
- `python3 studio-deploy/check_backend_layout.py --module studio-platform-java` 检查 28 个包，无循环依赖。`python3 studio-deploy/check_business_storage.py` 无告警。
- 工作台 `pnpm exec vitest run src/features/studio/__tests__/Builder*.test.tsx` 通过 93 项，无失败和跳过。异常进度保留原输入并核对原请求，失败场景由自动化测试覆盖，未故意中断共享服务。
- `pnpm build` 通过，保留 Vite 的大分块提示。`python3 studio-deploy/check_source_secrets.py --include-dist` 扫描结果为 0，本次平台包变更类复核无命中。变更范围内最长源文件 663 行。
- 全量 `pnpm test` 的边界测试通过 15 项。首轮单元测试 1000 项通过、1 项失败。并行更新的智能体验工作台接口与测试一度不匹配，更新后单跑 `experienceUi.test.tsx` 通过 2 项。全量复跑因本机负载过高中止，已完成的 10 个测试文件中 208 项通过、3 项失败，均位于 `CardGuideEditor.test.tsx`。保留原超时设置单跑该文件，11 项全部通过，未复现失败。未改动智能体验模块。两轮均未取得一次完整的全绿结果。
- 仅重启本机平台，使用现有工作台、运行网关和主浏览器。在独立创建会话选 GPT‑6.3 Astra 生成一份测试文本。实际显示模型思考、调用工具写入文件、收到工具结果、第 2 轮循环、收到回复。刷新后仍是 5 项，时间和顺序一致。1920×1080、1440×900、390×844 截图检查均无裁切。未保存应用、调整默认模型、构建容器或发布到外部环境。

### 手选模型与队列恢复

在本机主工作台使用独立测试会话，个人默认模型为 GPT‑6.2 Sol，手选 GPT‑6.3 Astra。首轮底座提案等待确认时，发送第一条补充消息并刷新。恢复后再排入一条依赖前一条回复的消息，切到使用个人默认模型的对照会话，再从首页继续原会话。原会话仍显示 GPT‑6.3 Astra，两条消息顺序未变，对照会话未收到这些消息。

拒绝测试提案后，在第一条执行、第二条排队时再次刷新。两条消息依次完成，最终刷新后队列为空。只读核对测试库，两条入队记录各对应一条成功派发回执，每次新增一个运行编号。两次创建助手绑定均为 GPT‑6.3 Astra，草稿执行模型和个人默认值均为 GPT‑6.2 Sol。没有保存或发布应用。

前端回归测试检查恢复后按原消息标识派发，后续消息和派发请求均不传模型。合同反例覆盖补充消息及派发请求试图覆盖会话模型的情况。

### 队列与底座

合同用例覆盖三种底座、未知值和越权字段。平台测试覆盖审批、拒绝、撤销、模型兼容性和压缩设置。前端用例覆盖流式首轮、连续发送、附件、暂停、回执核对及切换会话。

以下主浏览器联调记录来自规范复核前。持久化联调用主浏览器及当前个人默认 GPT‑6.2 Sol。独立会话中提出底座切换，排入一个只读问题，刷新、返回首页再继续会话后仍有一条排队消息。拒绝提案后自动回答 Google ADK。再次刷新后，两条输入各有一次记录。未保存应用或调整默认模型。

本机主工作台使用 GPT‑6.2 Sol 在独立创建会话中生成一个子智能体。首轮未结束时发送切换 Pi 的消息，随后排入只读问题。确认后助手读到 Pi 和一个子智能体。再次要求换底座，助手追问目标，选定 Google ADK 并确认，刷新后仍显示 ADK 的压缩参数。主浏览器检查了桌面和 390 像素宽的布局。验证止于创建会话，未保存、发布或运行目标应用。

## 回退

回退合并派发时，先处理完在途请求，同步恢复首页工作台、平台创建助手、内置提示和合同版本。保留持久化队列和回执，无需回滚数据库。

本次复核只涉及首页工作台。若需回退，从同一构建恢复上述首页文件，暂停异常会话的自动派发，保留平台回执并核对原键。无需调整数据库、网关或其他管理模块。

若仅逐字显示异常，可单独恢复直接显示正文。网关出现故障时暂停首页生成，保留队列与回执，按原请求键核对在途操作。保留网关限制，无需回滚数据库。

仅回退首页模型选择时，移除首页选择控件与本次会话的临时选项，恢复按默认模型发送即可。无需修改服务端队列或历史会话。

回退队列前应等待在途请求结束，处理完或由用户移除待发消息，再一起恢复平台包、工作台和命令协议。无需数据库迁移。未处理的队列记录在旧版不可见，恢复新版后可继续处理。已同步的草稿不随程序回退。
