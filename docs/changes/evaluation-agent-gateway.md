# 评测统一使用 Agent 执行网关

## 调用边界

早期独立评测支持用模型模拟目标、再用独立模型打分。这两条路径无法证明实际发布版本及内置机评助手参与了任务，现已移除。平台统一校验工作空间、发布版本和模型部署，由 Agent 执行网关管理真实会话。执行过程中需要模型推理时，沿用执行侧已有的模型网关。

| 操作 | 执行及结果 |
|---|---|
| 生成种子、扩写 | 平台通过执行网关调用内置种子助手。扩写使用人工校对后的种子 |
| 执行评测 | 只对已确认的数据版本创建任务。候选与可选基线使用各自固定的发布版本。被测智能体只收到问题 |
| 真实机评 | 内置评测助手在独立会话中读取问题、标准、预期和实际执行记录。平台按尝试提交被测与机评的运行标识和证据 |
| 计算报告 | 评测服务验证逐条记录、运行确定性规则并汇总。不持有模型调用身份，缺失机评记录时拒绝报告 |
| 离线实验 | 仅支持本地模拟和 Trace 回放。离线的语义评分为本地估算，带有 `heuristic_fallback` 标记，不调用智能体或模型 |

## 统一执行入口复查

- 种子生成和扩写使用同一个内置种子助手，机评使用独立的评测助手。`EvaluationAgent` 通过 `ExecutionLinks.builderRuntime` 固定角色和模型，`BuilderRuntime` 在内置会话上调用 `ExecutionLinks.send` 和 `followTurn`。提交前的私有会话校验只读一次，不用于等待回复。
- 候选、基线和旧批次共用 `EvaluationTarget`。按工作空间和发布者核验发布记录及内容摘要，通过 `lookupPublished` 和 `openPublished` 取得绑定版本的会话，使用 `TurnSession.sendPublished` 和 `followTurn` 接管原连接。版本注册和重启后的恢复由执行包管理，评测侧不注册新副本。
- 旧批次曾在提交后通过历史接口读取运行结果。现由 `AgentTestingApi` 持久化受理回执，`AgentBatchResult` 只保存断言状态、运行标识、失败原因和工具名。查询新批次直接读取这些字段。原始回答和网关帧不写入批次回执。升级前已有的批次仍可显式读取历史，查询不会重新派发。
- `WorkbenchConfiguration` 和 `WorkbenchModules` 把平台的评测超时、响应上限和隔离要求传给批次入口。无需新增配置或表结构。回退时先停止批次提交，核对在途回执，保留原幂等键，使用匹配的执行包和平台制品。

## 兼容与部署

- 平台与执行网关需同时支持[网关事件推送协议](../../studio-contracts/docs/gateway-event-socket.md)。两端使用一致的内部 `STUDIO_AGENT_EVENT_WS_PORT`。移除评测端对运行时事件的 HTTP 定时轮询和 `STUDIO_EVAL_POLL_INTERVAL_MS`。浏览器仍按原任务编号查状态。
- 候选与基线各提交一次。用回执中的 `runId` 和 `studio.beforeSequence` 订阅，断线从最后消费的序号续订。收到终态后核对请求、会话、输入、运行与版本。超时、续订失败、事件不匹配或累计证据超出平台评测响应上限时保留未知状态，不将部分回答交给机评助手。旧版批次创建入口也要求受控执行网关。
- 工作台继续使用 [评测接口](../../studio-contracts/docs/evaluation-access.md)。真实任务使用 `/api/eval/v1/generations`、保存评测集、`/approvals` 和 `/jobs`。已有可用评测集可直接确认版本再提交任务。
- 离线 `POST /api/eval/v1/experiments` 的顶层参数、候选和基线遵循同一份 [offline_experiment 契约](../../studio-contracts/schemas/evaluation-agent.v1.schema.json)。省略目标仍按本地模拟处理。传入 `openai_compatible`、模型地址、模型名、密钥或提示词覆盖均返回 400。历史报告仍可读取。
- 一起更新共享契约、平台和评测制品。复用平台现有执行网关地址、凭据和受控会话模式 `execution` 或 `required`，要求整会话隔离时不得降级。原生直连模式或缺少网关配置会在执行前返回 `EVALUATION_RUNTIME_UNAVAILABLE`。请求派发后结果不明时查原回执，禁止自动重发或改用模拟评分。
- 保留[平台配置](../../studio-platform-java/src/main/resources/application.yaml)中的助手提示词和执行预算。移除评测进程独立模型与评分客户端配置，启动器和 Compose 不再向它传递模型网关令牌。平台与执行侧的模型网关配置保持有效。无需修改业务表。
- 回退时先暂停新任务并核对在途回执，成套回退匹配版本。维持评测服务无模型凭据及旧模型入口禁用的限制，无法保证时暂停真实评测。

## 规范复查

复查按 [API](../../spce/06-API接口设计规范.md)、[配置](../../spce/08-环境配置管理规范.md)、[质量](../../spce/12-测试与质量规范.md) 和 [Java 后端](../../spce/18-后端开发规范.md) 执行。

| 位置 | 修复及验收条件 |
|---|---|
| `studio-contracts` 的 `evaluation-agent.v1.schema.json`、样例和契约测试 | 离线请求的顶层字段、候选和基线使用统一规则。提供有效请求、非法类型、零值、越界和模型覆盖样例 |
| 平台 `EvaluationApi`，评测服务 `ExperimentEngine`、`RunnerEngine`、`EvalApiException`、`EvalHttpHandler` | 禁止将未知字段转发到评测服务。非法次数不自动改为一次或二十次。拒绝请求时返回稳定错误码，不读取 Trace、不保存报告 |
| 平台 `EvaluationAgent`、`EvaluationAgentIntegrationTest`、`EvaluationAgentTest` | 同时核对网关事件外层和载荷中的运行标识。冲突保留未知状态，禁止用于评分。模拟网关分别验证提交、断线后只读续订和凭据边界 |
| `studio-deploy/run_backend.py`、`test_backend_profiles.py`、`EvalYamlConfigurationTest`、`EvaluationApiTest` | 平台和评测分别声明允许的配置名。新增评测配置项需同步维护所属服务，未登记项不向进程传递。默认值仍由 YAML 提供。测试凭据在运行时生成，失败断言只报告字段名 |
| 工作台 `features/agents/eval/client.ts`、`AgentEvaluationRun.tsx`、`shared/api/workbenchServices.ts`、`WorkbenchServices.test.tsx` | 区分离线实验与真实机评的参数，基线配置与版本一起提交。对无效目标、无效参数和网关不可用分别给出操作提示，不能自动重发 |

## 本次执行网关验收

在仓库根执行，使用 JDK 23 和本机 Maven 缓存。构建目录与运行中的平台隔离。

```sh
mkdir -p output
BUILD_ROOT=$(mktemp -d "$PWD/output/eval-turn-review.XXXXXX")
./mvnw -pl studio-platform-java -am -fae \
  -Dtest='Evaluation*Test,AgentTestingApiTest,PlatformEvaluationPropertiesTest,WorkbenchModulesTest,GatewayTurnsTest,BuilderRuntimeTest,BuilderIsolatedRuntimeTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Dstudio.build.directory="$BUILD_ROOT" verify
python3 -B studio-deploy/check_backend_layout.py --build-root "$BUILD_ROOT" --module studio-platform-java
python3 -B studio-deploy/check_business_storage.py
python3 -B studio-deploy/check_source_secrets.py --include-dist
```

根 Maven 定向构建通过，100 项测试通过，失败、错误和跳过均为 0。平台 28 个主包没有循环依赖，业务表和凭据扫描无发现。

- `EvaluationAgentIntegrationTest` 和 `EvaluationGatewayFixture` 在两种隔离模式分别预注册候选和基线，用不同的聊天和运行会话标识验证种子、扩写、候选、基线、两次机评。每种模式均提交 6 次，候选断线后只读续订 1 次，未重复注册，未通过 HTTP 等待回复。
- `AgentTestingApiTest`、`EvaluationBatchFixture` 和 `EvaluationAgentTest` 覆盖未接入网关时拒绝派发、终态前不能判通过、无展示字段的历史版本、混入其他运行的增量、同键并发、重启后读取和历史兼容。结果未知不自动重发。
- 测试使用本机回环网关和隔离数据库，未连接真实模型、重启共享服务、构建容器、打开浏览器或部署。本轮没有修改前端和独立评测服务。

## 上次跨模块验收

在仓库根执行，构建产物写入独立目录。Maven 验证只选择受影响的模块和用例。

```sh
mkdir -p output
BUILD_ROOT=$(mktemp -d "$PWD/output/evaluation-verify.XXXXXX")
./mvnw -pl studio-platform-java,studio-eval-java -am -fae \
  -Dtest='Evaluation*Test,PlatformEvaluationPropertiesTest,AgentTestingApiTest,WorkbenchModulesTest,Eval*Test,TrustedEvaluationPeerTest,SecurityDefensesTest,ExperimentEngineTest,ObservationTraceReaderTest' \
  -Dsurefire.failIfNoSpecifiedTests=false -Dstudio.build.directory="$BUILD_ROOT" verify
python3 -B studio-deploy/check_backend_layout.py --build-root "$BUILD_ROOT" --module studio-platform-java --module studio-eval-java
python3 -B studio-deploy/check_business_storage.py
python3 -B studio-deploy/check_source_secrets.py --include-dist
(cd studio-deploy && python3 -B -m unittest test_backend_profiles test_local_stack test_preview_environment test_source_secrets)
node --test studio-contracts/test/evaluation-agent.test.mjs
(cd studio-web && pnpm exec vitest run --reporter=default src/features/eval)
(cd studio-web && pnpm build --outDir "$BUILD_ROOT/web-dist")
(cd studio-web && pnpm test --maxWorkers=3)
```

平台 54 项、评测服务 58 项、共享契约 6 项、启动配置与凭据防护 50 项、工作台评测专项 66 项均通过，无失败或跳过。两个 Java 模块均无包循环，业务表和凭据扫描无发现。工作台类型检查和生产构建通过，独立构建产物也已扫描。

工作台全量测试未通过。边界检查 15 项通过，Vitest 共 1,035 项，通过 1,029 项，失败 6 项，无跳过。上述 66 项评测用例在全量中也全部通过。对 6 项失败分别使用当前代码和 `df4fcef` 的评测前端源码单独复跑，其他模块保持工作区版本。两次均只选这 6 项，另外 48 项按名称过滤。

| 测试文件 | 全量失败 | 两次单独复跑 |
|---|---:|---|
| `playground/__tests__/SubmissionInteractions.test.tsx` | 5 | 两组均失败。涉及流式预览、游标和提交后核对，替换评测代码后仍可复现 |
| `studio/__tests__/BuilderQueue.test.tsx` | 1 | 两组均通过。手选模型与回执不一致时的拒绝用例在全量测试中失败，原因待确认 |

集成测试使用本机临时回环网关与隔离测试库。在两种会话模式下分别完成种子、扩写、候选、基线和两次机评。测试在候选执行中途断开连接，验证客户端只续订原会话，六次提交没有增加，派发后没有 HTTP 事件查询。另覆盖归属校验、参考答案隔离、无网关拒绝、回执重放及非法离线目标。

本轮没有启动共享服务，未进行真实模型、浏览器或容器构建验收，未部署。部署后用测试空间已确认版本核对各环节的实际运行记录，确认离线实验没有增加模型请求。

页面、评测标准、过程与结果双评、多轮任务及版本验收见 [评测中心待办](evaluation-backlog.md)。
