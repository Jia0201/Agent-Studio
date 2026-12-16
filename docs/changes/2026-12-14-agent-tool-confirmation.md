# 团队委派确认与独立预览

## 数据和权限

首页和操场仍共用[配置修订写入流程](2026-12-14-agent-strategy-storage.md)。只有新编译的 Teams 定义在开启确认开关后将 `agent_spawn` 的官方权限策略设为 `always_ask`。模型在已经授权的成员中选人。没有委派时不提示。已固定的编译结果、旧会话和已发布版本不重写。需改变已有配置的审批策略时，保存新修订后重新编译并使用新会话。

官方 AgentScope Service 2.0.5 管理会话、工具挂起、决定事件和执行结果。平台在原有 MySQL 投递记录中按身份、会话、审批 ID 去重，摘要包含运行和决定。没有新增表、迁移或第二套运行状态。个人会话不能处理托管任务票据。运行已结束、另一次运行已开始、票据过期或身份不匹配时拒绝新决定。已有决定的同向重试只读回执，反向决定返回 409。回执缺失时保留未知状态，禁止自动重新派发。

工作台通过[工具确认合同](../../studio-contracts/docs/tool-confirmation.md)提交一次同意或拒绝。成员名称来自固定配置，确认事件不向工作台暴露原始参数预览。审批耗时计入总超时，运行扩展在等待前后检查剩余预算。工具被拒绝后，模型可以继续回答。最终状态、计划进度和调用次数都以官方事件为准。

## 2026-12-15 首页创建助手

首次实际联调发现，创建助手回复提案后，官方数据面又向模型提交了一次记忆提取请求。仅用合成会话核对，第二次请求系统提示词的 SHA-256 前 12 位为 `16165d5c5854`，与 2.0.5 的 `MemoryFlushManager.DEFAULT_FLUSH_PROMPT` 一致。该额外请求与团队委派无关。

内部创建助手改用独立定义 `studio-internal-builder-v2`。平台只允许内部创建助手通过工作区发布固定标记 `.studio-builder-no-memory-v1`，校验返回的工作区、版本和摘要。需先按锁文件构建包含 [0010 补丁](../../studio-agent-java/patches/0010-builder-no-memory-hooks.patch) 的数据面。该补丁对带标记的固定模型调用官方 `disableMemoryHooks()`，不更改普通 Agent 的记忆策略、会话记录和平台的创建历史。旧定义、历史事件和已保存数据不删除。

## 独立运行

1. 准备已完成 v3 迁移的专用 MySQL 8.0 合成目标库、独立官方服务和测试身份。官方数据面加载当前团队扩展和相同版本的 OpenAI 模型扩展。平台开启 `STUDIO_FIXED_TEAM_ENABLED=true`、`STUDIO_EXECUTION_STRATEGIES_ENABLED=true`、`STUDIO_CONFIRM_TEAM_DELEGATION=true`。默认关闭委派确认。密钥、测试用户和服务配置只保存在受限的运行目录。
2. 本次预览的工作台为 `http://localhost:5380`，使用独立主机名隔离登录 Cookie。平台监听回环 18300，官方控制面、数据面、调度器、网关使用 18301 至 18304，独立 PostgreSQL 使用 18309。仅在受控环境运行 `python3 studio-deploy/tests/controlled_strategy_model.py`，该程序在回环 18307 提供固定测试回答。禁止配置为生产模型。
3. 预览中可以从两个入口体验。首页新会话选择受控模型、逐步确认，输入「创建计划团队」，核对提案后确认并保存。这是测试模型支持的固定样例，其他输入只提示用法。也可在 Agent 操场打开「团队委派确认 · 受控测试」，进入调试后发一条消息。等待显示目标成员，点击同意或拒绝。示例运行总时限为 300 秒，运行提前结束时审批单随即失效。再次测试时新建一轮。拒绝委派后允许负责人给出结果。请在调试页右侧查看真实事件。独立端口未代理共享的观测、评测和其他运行引擎服务。
4. 回退时先处理未决审批并核对投递记录，停止独立工作台、平台、受控模型和本组官方组件。保留合成库和本组 PostgreSQL 数据目录，原预览无需切换。已固定委派确认的版本仍需兼容的运行扩展，不能只关闭开关就卸载扩展。

## 验证

在仓库根目录执行。在线用例需要空闲的 18300、18307 和已启动的本机官方服务。与常驻独立预览分时执行，禁止指向其他工作台数据库。

```sh
(cd studio-contracts && npm test)
python3 -B -m unittest discover -s studio-deploy/tests -p 'test_controlled_strategy_model.py'
./mvnw -pl studio-agent-java -am package
./mvnw -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ToolDecisionContractTest,ToolConfirmationsTest,PlanProgressTest,CompiledTeamDefinitionTest,ExecutionApiTest,ManagedTurnInputTest,DebugProjectionApiTest,AgentCreationFlowTest,AgentBuilderTest,BuilderRuntimeTest,BuilderStoreTest,OfficialDefinitionTest,OfficialServiceCacheTest package
(cd studio-web && pnpm typecheck && pnpm exec vite build --outDir output/create-review/confirmation-dist)
```

在线验证前由隔离环境注入 `STUDIO_FIXTURE_MYSQL_*`、`STUDIO_APPROVAL_FIXTURE`（已迁移的合成目标库名）和 `STUDIO_APPROVAL_SERVICE`（受限的本机官方测试配置文件路径）。缺少目标库名时用例会跳过。测试会为每个场景创建新的合成身份和配置，使用测试验证码与进程内受控模型。常驻预览使用正常图形验证码。

```sh
export STUDIO_APPROVAL_WEB="$PWD/studio-web"
export STUDIO_FLOW_DIST=output/create-review/confirmation-dist
for decision in approve reject; do
  STUDIO_FLOW_DECISION="$decision" ./mvnw -pl studio-platform-java -am \
    -Dsurefire.failIfNoSpecifiedTests=false -Dtest=OfficialApprovalFlowTest test || exit 1
done
STUDIO_APPROVAL_ORIGIN=home-web ./mvnw -pl studio-platform-java -am \
  -Dsurefire.failIfNoSpecifiedTests=false -Dtest=OfficialApprovalFlowTest test
```

## 本机隔离验证记录

- 受控模型在本机提供固定流式响应。官方控制面、网关、数据面、调度器、PostgreSQL 和 MySQL 8.0 均为真实服务。默认用例通过平台 HTTP 接口发起编译和首轮运行。首页浏览器用例由页面完成提案确认、草稿保存、编译和首次发送，依据提交回执定位运行。两种入口的委派确认均由浏览器提交。审批前团队只调用两次模型。确认后运行 ID 保持不变，只有一条决定事件。
- 同意委派后成员执行一次，共 5 次模型请求、27 条事件。拒绝后成员没有执行，共 4 次模型请求、22 条事件。两条路径均实测进度从 0/1 到 1/1。相同决定返回已有回执，相反决定返回 409。审批过期和执行超时后的迟到批准通过独立运行扩展测试，均没有触发成员调用。
- 安装 0010 后，使用与常驻预览相同的 Python 受控模型复测首页。提案阶段只有 1 次模型请求。确认并保存后刷新页面，核对创建会话、应用草稿、成员名称与职责和共享进度开关。进入调试后浏览器只提交一次消息，官方响应返回输入事件序号。后续 5 次运行模型请求不含创建助手。批准后记录 27 条事件，计划完成。拒绝路径另在安装 0010 前用操场配置验证。
- Chromium 使用 1440×900、100% 缩放。截图在本机 `studio-web/output/create-review/` 下，`mysql-builder-proposal-1440.png` 和 `mysql-builder-saved-1440.png` 分别对应提案和保存刷新，`mysql-approval-before-1440.png`、`mysql-approval-success-1440.png`、`mysql-rejection-success-1440.png` 分别对应审批、批准后结果和拒绝后结果。独立工作台登录页面和验证码通过匿名浏览器检查，浏览器业务测试使用独立测试身份和临时工作台代理。
- 最终平台构建通过 53 项定向测试和 1 项 Java 合同测试。另有 Node 合同 229 项、执行扩展 39 项、受控模型 11 项和 6 项受控浏览器用例通过。独立预览使用 Spring Boot 打包产物，工作台首页、验证码、平台健康检查和官方四组件均返回 200。未登录访问账户和资源返回 401。

本次验证针对个人对话。未验收真实厂商、托管任务审批、进程崩溃恢复、外部写工具、生产切换和 Docker。
