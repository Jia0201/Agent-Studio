# 内置助手续聊、资源查询和统一观测

关联[决策 0005](../decisions/0005-builder-conversation.md)。本次取代[先前的首页逐轮重建方式](2026-12-27-builtin-agent-compatibility.md)，保留旧会话的草稿迁移。

## 行为

- 首页模型选择旁可打开右侧历史栏。按页读取本人在当前空间的会话，选中后恢复草稿，实际发送时沿用原 chat。索引、历史和 Debug 不读取底座的聊天记录。草稿通过已有 [WebSocket 合同](../../studio-contracts/docs/gateway-event-socket.md) 单独传入。
- 登录用户可见的 Skills、MCP、提示词模板和对话模型按需查询。返回总量、名称、发布状态或可用标识。模板目录没有可靠的内置来源标记。助手按现有通用迭代上限执行，文件授权独立生效。详见[创建助手接口](../../studio-contracts/docs/agent-builder.md)。
- Debug 直接读取本人已保存的轮次和步骤。成功提交后，首页通过现有观测服务提供脱敏问答预览。须已配置空间观测和正文采集，评测集按实际可用的预览选取样本，不补造缺失内容。其他助手上报运行元数据。工具入参、原始结果、配置提案、附件和私有推理均不随问答导出。
- 卡片支持澄清及继续调整，收到回执后展示实际 Skill 步骤。Skill 提案保留近期对话、点名材料和用户确认流程。两者按本次编辑对话固定底座会话，后续轮次只补充当前稿件及本轮材料。重新打开编辑器或改用另一模型时开始新会话。生成与扩写在同一个评测向导内续聊，裁判在同一任务内按候选和基线分组分别续聊，匹配规则传给裁判，平台判定阈值。报告分别列明候选、基线和裁判的证据。
- 平台沿用创建会话、操作快照和底座的持久化机制。首页的 runtimeBinding 只存在服务端快照，不随响应返回。卡片、Skill、评测用 [BuilderConversations](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/BuilderConversations.java) 保存和恢复服务端回执。原请求不带业务会话 ID 时沿用单次模式。本次未增加数据库表、缓存或服务。

## 验证与回退

在 project 验证以下路径。

- `./mvnw -o -pl studio-agent-java -am -Dtest=BuilderTurnContextTest,GatewayTurnContractTest -Dsurefire.failIfNoSpecifiedTests=false test` 通过。覆盖挂载声明、跨轮草稿位置和网关合同。
- `pnpm -C studio-web typecheck` 通过。运行 `pnpm -C studio-web exec vitest run BuilderHistory BuilderReply BuilderApi BuilderSession BuilderTraceMining DebugSessionHistory SkillBuilderPage CardGuideEditor SeedWorkflow --maxWorkers=2`，143 项通过。卡片手动编辑一项超过默认 5 秒，使用 `-t 无模型可从空白定义字段 --testTimeout=20000` 单独复测通过，耗时约 7.6 秒。
- 平台 83 项、网关 4 项、合同 1 项定向测试通过，两个模块重复执行的合同只计一次。平台测试覆盖会话存储、受控网关套接字、同会话两次发送、目录权限及观测脱敏。平台命令如下。

```sh
./mvnw -o -pl studio-platform-java -am '-Dtest=BuilderDraftContextTest,BuilderIsolatedRuntimeTest#queuedFollowupSendsTheLatestDraftSeparatelyAndOnlyOnce+gatewayProgressAndCleanupPersistBeforeReplay+cardGatewayFailureDoesNotFallbackOrResubmit+cardCreationAndRefinementEachUseOnePrivateGatewayTurn+startupPreloadsThreeBuildersAndFirstCardOnlyOpensChat+cardDesign*,BuilderSkillCatalogTest,BuilderRuntimeTest,BuilderRunRecordsTest,AgentBuilderTest,GatewayTurnContractTest,WorkspaceToolsTest,DebugSessionHistoryTest,AgentModelRolesTest,BuilderTurnContextTest,SkillBuilderApiTest,A2uiCardsApiTest,EvaluationContextTest,OfficialRunExportTest#builderSharesTheValidatedReplyOnlyAndKeepsItsRealRun' -Dsurefire.failIfNoSpecifiedTests=false test
```

### 卡片、Skill 和评测的续聊验证

下列平台用例分两批运行，主批 70 项与 SkillBuilderFilesTest 4 项均通过。可合并复跑。

```sh
./mvnw -o -pl studio-platform-java -am '-Dtest=BuilderConversationTest,BuilderRunRecordsTest,EvaluationWorkflowTest,EvaluationContextTest,EvaluationAgentIntegrationTest,SkillBuilderApiTest,SkillBuilderFilesTest,SkillBuilderRuntimeTest,SkillBuilderFileProgressTest,A2uiCardsApiTest,BuilderIsolatedRuntimeTest#queuedFollowupSendsTheLatestDraftSeparatelyAndOnlyOnce+cardCreationAndRefinementEachUseOnePrivateGatewayTurn+cardGatewayFailureDoesNotFallbackOrResubmit' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.compiler.useIncrementalCompilation=false test
```

- 受控网关验证卡片与 Skill 每段对话分别只注册一次、建会话一次、提交两轮，不轮询、不逐轮关闭。存储用例验证首发互斥、失败释放、恢复以及空间、角色和模型边界。
- 评测在 execution 和 required 两种模式下各提交 10 次消息，生成和扩写共用 1 个会话，候选和基线各用 1 个裁判会话，4 次被测试验独立，共 7 个会话。裁判可见同组历史，提示词要求只用当轮材料评分。
- 工作台卡片 38 项、Skill 61 项、评测生成 10 项定向用例及 `pnpm -C studio-web typecheck` 通过。此增量只更新平台、合同和工作台，回退时先回退工作台，已有绑定保留。

共享环境首次切换后，首页原有会话的两次调用对应同一底座会话，两轮均完成。卡片助手通过原工作台实测，首轮追问使用对象，次轮在问题未重复代号的情况下正确返回首轮代号。执行库只读核对为同一会话、两次成功运行。未发布卡片。

Skill 助手在同一工作台首轮询问要汇总的材料，第二轮只说明材料类型并要求回忆首轮项目代号，返回正确。执行库确认一个会话、两次成功运行，分别耗时 3,373 和 3,385 毫秒。未发布 Skill。

### 首页正文后的配置生成进度

实测一轮团队配置请求耗时 82,575 毫秒，平台请求线程 29 次 SQL 共 784 毫秒。底座运行 80,669 毫秒，先后写入 149 个输出增量，最后进入成功终态。原先平台只转发正文，配置生成期间界面仍显示输入光标。原会话最终正常进入待确认。

- [接口契约](../../studio-contracts/docs/agent-builder.md)增加可选草稿进度。平台识别字段和完整成员对象，不把内容、推理或不完整草稿发往页面。无额外模型请求、轮询或数据库进度表。生成时避免在正文和配置里重复展开相同的团队信息。
- 工作台在正文下展示当前配置项和已收到的成员数，按服务端回执切换到校验和同步。终态前禁用配置写入，失败保留原稿。未声明偏好的客户端沿用原事件集。
- 回退该进度功能时先撤销工作台偏好请求，再回退平台解析和事件投影。已有会话不需要迁移。此项未修改执行网关或通用运行时。

定向回归覆盖分片、非法字段、成员计数、失败时保留旧稿、老客户端兼容及一次提交。以下命令分别通过 29 项合同、57 项平台与 1 项 Java 合同、103 项工作台测试。工作台构建通过。创建和编排的原生上下文测试先验证 PATCH 命令，再按草稿读取合同还原，避免把仅供清除配置使用的空值当作已保存的值。

```sh
(cd studio-contracts && node --test test/agent-builder.test.mjs)
./mvnw -o -pl studio-platform-java -am '-Dtest=BuilderReplyFeedTest,BuilderRunRecordsTest,BuilderEventStreamTest,AgentBuilderTest,BuilderIsolatedRuntimeTest#homeDraftProgressComesFromTheOriginalGatewayStreamBeforeCompletion+gatewayPinsOwnerAndStreamsOnlyThePublicReplyBeforeCompletion+queuedFollowupSendsTheLatestDraftSeparatelyAndOnlyOnce,BuilderConversationTest,BuilderQueueContractTest,SkillBuilderRuntimeTest,A2uiCardsApiTest,EvaluationAgentIntegrationTest' -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.compiler.useIncrementalCompilation=false package
pnpm -C studio-web exec vitest run BuilderApi BuilderReply BuilderQueue BuilderRecovery --maxWorkers=1 --testTimeout=30000
pnpm -C studio-web build
```

### 现有工作台联调

沿用本机工作台、平台、执行网关、评测服务和原数据库。测试仅做对话和草稿预览，没有替用户确认、发布或保存评测集。

- 在 Chrome 用 gpt-6.2-sol 生成三名子成员的演示团队。正文后实际显示“正在生成执行与协作配置 · 已收到 1 个成员配置”，完成后进入待确认。刷新后名称、主智能体描述与待确认项均可回读。Debug 可查原始提问、模型调用、配置变更摘要和最终回复。
- 此轮平台请求总长 12,920 毫秒，处理线程 31 次 SQL 合计 832 毫秒，向执行网关提交 1 次，底座运行 8,315 毫秒，产生 10 个正文与配置增量。与原截图的模型、输入和团队规模不同，不用两个样本推算提速比例。
- 再用首页助手只读查询资源，执行记录包含加载 Skill、查询 Skills、模型、提示词模板及 MCP，共 14 个步骤。切换历史并返回后追问，助手正确引用上轮最多的资源类型及数量，随后询问推荐场景。执行库确认同一会话，首轮 3 次模型请求，续聊 1 次且未重复调用工具。
- 评测中心生成 1 条种子并扩写 1 条，向导保留两条。两次运行分别为 4,559 和 3,910 毫秒，底座会话相同。一次操作中向导回到第一步，重新查看时种子仍在。空白及有种子的向导更改数量均未稳定复现回退。补充步骤、原答案和请求数断言，`pnpm -C studio-web exec vitest run SeedWorkflow --maxWorkers=1 --testTimeout=30000` 通过 10 项。
- `python3 studio-deploy/check_backend_layout.py --module studio-platform-java --build-root "$PWD/output/runs/ws-push/build"` 检查 27 个包，无环。运行 `python3 studio-deploy/check_business_storage.py`、`python3 studio-deploy/check_source_secrets.py` 及带 `--include-dist` 的检查均无发现。并行模块更新完成后，复跑平台正文、事件流及网关传输 14 项测试和 1 项 Java 合同，全部通过。

未验证项包括原截图使用的 gpt-6.3-astra 对同一需求的重复生成、真实裁判批量评分、共享评测集的实际发布和生产部署。错误分片及中断场景使用自动化测试，没有刻意中断共享服务。

部署时先升级执行网关再切平台及工作台。回退时停止新请求，回退同一组制品，保留已有快照，避免在新旧平台之间交替写入同一会话。

## 工程规范复核

按 [协作规范](../../spce/15-AI智能体协作开发规范.md) 复核内部助手、公共 Debug 摘要和评测生成接口。本次未变更执行网关协议、模型选路、数据库结构或共享服务启动配置。

### 文件与行为

- 平台 `applications/AgentBuilderApi.java`、`persistence/BuilderConversations.java` 和 `execution/BuilderRuntime.java` 校验查询参数并按原请求处理不确定的提交结果。新绑定生效、释放或到期替换时，在更新引用的事务中回收旧占位文档。详情见[会话决策](../decisions/0005-builder-conversation.md)。
- `commons/logging/ObservationText.java`、`execution/ObservedTurn.java`、`execution/BuilderObservation.java` 和 `persistence/BuilderStore.java` 共用文本过滤规则。先处理完整文本再生成历史和 Debug 标题。回放仅复制公开字段，保留原始序号，过滤副本不改变已存草稿。
- `execution/BuilderDraftProgress.java`、`BuilderReplyFeed.java`、`BuilderSandboxSession.java`、`BuilderSkillCatalog.java` 通过 SLF4J 记录安全的降级与清理信息。仅明确拒绝且会话忙时重试关闭，从 150 毫秒开始指数退避，单次间隔上限 1 秒，重试窗口 5 秒。未确认投递不重发消息。
- `evaluation/EvaluationWorkflow.java` 与工作台 `shared/api/workbenchServices.ts` 对生成助手首轮处理中和模型不匹配保留 409 和原错误码，相同请求键重放一致。
- 工作台 `features/studio/builder/replyStream.ts` 校验进度日期与会话终态。 `features/agents/lib/debugSessions.ts`、`features/records/builderDebug.ts` 共用创建助手标识。当前服务返回明确的只读原因，旧回执必须明确禁用删除才可兼容。
- 合同部分涉及 `agent-builder.v1.schema.json`、`agent-debug-sessions.v1.schema.json`，样例 `agent-builder-queries.json`、`agent-builder-steps.json`、`agent-debug-sessions-v1.json`，以及 [创建助手](../../studio-contracts/docs/agent-builder.md)、[Debug](../../studio-contracts/docs/agent-debug-sessions.md) 和 [评测](../../studio-contracts/docs/evaluation-access.md)。
- 回归文件包括 `agent-builder.test.mjs`、`BuilderProgressContractTest.java`、`DebugSessionContractTest.java`、`BuiltinAgentHttpTest.java`、`BuilderConversationTest.java`、`BuilderObservationTest.java`、`BuilderReplyFeedTest.java`、`EvaluationWorkflowTest.java`、`BuilderApi.test.tsx`、`WorkbenchServices.test.tsx`、`DebugLocatorInteractions.test.tsx` 及 `DebugSessionContract.test.tsx`。从 `BuilderIsolatedRuntimeTest.java` 提取 `BuilderGatewayStub.java`，保留 44 个展开用例。

### 复现与复核命令

修复前，三类占位释放各残留 3 个节点，两个评测冲突均返回 422。非法查询被接受，内部 ID 未通过 Debug 契约，缺少部分降级警告。复核时另发现长数字序号被误脱敏、公共校验包与持久层相互依赖，已分离协议元数据与正文的处理，并将无业务依赖的过滤器移到公共日志包。

```sh
./mvnw -o -pl studio-platform-java -am "-Dstudio.build.directory=$PWD/output/runs/ws-push/build" \
  '-Dtest=DebugSessionContractTest,BuilderProgressContractTest,BuilderQueueContractTest,BuiltinAgentContractTest,AgentBuilderTest,BuilderRuntimeTest,BuilderConversationTest,BuilderIsolatedRuntimeTest,BuilderStoreTest,BuilderObservationTest,BuilderDraftContextTest,BuilderReplyFeedTest,BuilderEventStreamTest,BuilderRunRecordsTest,BuilderSkillCatalogTest,BuilderSandboxTest,BuiltinAgentHttpTest,OfficialRunExportTest,DebugSessionHistoryTest,EvaluationWorkflowTest,EvaluationContextTest,EvaluationAgentIntegrationTest,SkillBuilderRuntimeTest,WorkbenchModulesTest' \
  -Dsurefire.failIfNoSpecifiedTests=false verify
(cd studio-contracts && node --test --test-concurrency=2 test/*.test.mjs)
pnpm -C studio-web test:boundaries
pnpm -C studio-web test:unit --maxWorkers=3 --testTimeout=30000
pnpm -C studio-web exec vitest run src/features/agents/__tests__/DebugSessionContract.test.tsx src/features/records/__tests__/DebugLocatorInteractions.test.tsx src/features/agents/__tests__/DebugSessionHistory.test.tsx --maxWorkers=1 --testTimeout=30000
pnpm -C studio-web build
python3 studio-deploy/check_backend_layout.py --module studio-platform-java --build-root "$PWD/output/runs/ws-push/build"
python3 studio-deploy/check_business_storage.py
python3 studio-deploy/check_source_secrets.py --include-dist
```

### 验证结果与边界

- 使用工程已有 Maven Wrapper、依赖和输出目录。最初拆分测试桩时发现一处旧类引用，已改为新类。单独执行 `surefire:test` 没有得到上游模块制品，改用完整反应堆执行测试。并行变更期间，平台曾因知识库 `validateFile` 实现尚未到位而无法编译，源文件同步后从当前工作树重新构建。最终 Maven verify 通过平台 149 项、Java 契约 4 项，失败、错误和跳过均为 0。平台结果含网关测试桩的 44 项。复核打包产物中存在会话绑定、Debug 及公共过滤类。
- `(cd studio-contracts && node --test test/agent-builder.test.mjs test/agent-debug-sessions.test.mjs test/skill-builder.test.mjs)` 通过 47 项，失败和跳过均为 0。全量 Node 契约通过 425 项，失败 1 项，跳过 0 项。知识库的 `editChunk` 正例未提供必填字段 `chunkRevision`。
- 工作台类型检查、生产构建及 15 项边界检查通过。全量 Vitest 在新增 Debug 合同用例前启动，通过 1132 项、失败 16 项、跳过 0 项。新增用例和两份 Debug 套件另跑 31 项，通过 31 项，失败和跳过均为 0。全量与定向数字有重叠。
- 用 `pnpm -C studio-web exec vitest run src/features/agents/__tests__/ReleaseWorkspace.test.tsx src/features/resources/__tests__/ToolsPage.test.tsx src/features/knowledge/Knowledge.test.tsx --reporter=default --maxWorkers=1 --testTimeout=30000` 复跑，50 项通过、15 项失败、0 跳过。版本对比原先断言时仍在加载，复跑全部通过。工具页仍有 1 项未找到 PUT 选项，知识库有 14 项涉及编辑、检索、权限等交互。未修改这些模块。
- `jdeps` 覆盖平台 27 个包，未发现循环。业务存储检查未发现违规，源码和工作台产物扫描覆盖 2323 份文本、跳过 3 个二进制文件，未发现凭据。核对清单中的 40 个文件，无尾随空白或超过 800 行的文件。平台测试类路径仅有 Logback 作为 SLF4J 提供方，另有第三方 Log4j API 未找到提供方的启动提示，未改共享依赖。
- 本轮只覆盖源码、受控 HTTP 和 WebSocket 测试、事务及构建检查。未切换共享服务，未重跑真实模型或不同视口的浏览器验收。既有孤立占位文档未批量清理。提交结果未确认时保留会话可能留下待核实的资源，切勿重发原消息或按时间批量删除会话。回退时保持请求键和绑定数据不变，按原制品配套回退工作台、平台及契约。
