# Java 页面与执行链增量验收（2026-11-01）

本报告覆盖 `studio-v2` 的本轮增量，不代表 G0—G8 全部迁移完成。原 Node API、Worker、Python 平台未启动；未推送 Git，未部署公网，未调用 Live 模型厂商。

## 工程与数据归属

| 工程 | 本轮实际增量 | 写入权威 |
|---|---|---|
| studio-platform-java | 旧 Agent 页面兼容、固定配置/资源版本、模型单/双对话及 SSE、正式发布与回滚、账户/空间/资源接口集成 | 隔离 MySQL 的平台配置、账户、资源、模型操场运行、发布指针；Agent Run 只映射/读取 |
| studio-agent-java | 官方 2.0.4 ModelProvider、固定 DNS 传输、模型观测 Middleware、官方 Service 适配补丁 | 官方完整 CP/DP/RT PostgreSQL 管理 Agent 会话、Run、事件及租约；没有平台自写 ReAct |
| studio-mcp | Java SDK 远程连接、真实发现/调用、服务端只读审批、绑定级消费授权、调用账本 | 独立网关的绑定及调用记录；管理令牌不下发 Agent |
| studio-web | 沿用原工作台、模型单/双对话、Agent 配置/调试、发布回退；独立 Debug | HTTP 适配与展示，不写兄弟工程私有表 |
| studio-contracts | Agent 固定配置及旧资源兼容 Schema、正反例、Java/TS 验证 | 语言无关合同，无共享 ORM |
| studio-deploy | 独立服务启动、不可变 JAR 副本、受控模型/MCP、数据库独立升级工具 | 仅本地进程管理，不执行历史远程部署脚本 |

平台 Agent 配置 → 编译固定依赖 → 官方 Workspace/Agent 注册 → 官方会话执行 → 官方模型 SPI → 独立 Java MCP 消费接口 → 官方事件 → 页面/Debug。
模型操场则使用 Java 平台独立的模型对话业务，不冒充 Agent Run。

## 本轮关键文件

- 平台：`AgentApplicationsApi`、`LegacyDefinitions`、`LegacyExecutionProjection`、`ExecutionLinks`、`OfficialServiceClient`、`DefinitionCompiler`、`ExecutionResources`、`InternalModelAccess`、`PlatformMcpBindings`。
- 模型对话：`ModelApi`、`ModelConversations`、`ModelProvider`、`ModelUsage`；发布：`AgentPublications`、`PublicationApi`。
- Agent 扩展：`PinnedModelProvider`、`PinnedModelTransport`、`ModelEvidenceMiddleware`、`patches/0004-model-evidence.patch`。
- MCP：`ServiceCapabilities`、`McpService`，管理与消费身份分离。
- 页面与探针：`studio-web/tests/agent-java-live.mjs`、`model-java-live.mjs`、`model-idle-live.mjs`、`agent-publication-live.mjs`、`agent-java-recover.mjs`。

依赖精确版本见各工程 pom/package lock 与 `studio-agent-java/components.lock.json`。本轮使用已有锁定的 JDK 23 / Maven 3.9.11；没有浮动 latest 镜像。

## 数据库变化

仅在已获授权的隔离 `agent_studio_v2_test` 执行：V004 新增六张模型操场表，V005 新增三张发布表。迁移前停止新平台，分别备份原 17/23 张表，校验备份哈希、可读取性和记录数。未执行恢复演练，不能声称恢复已验收。备份和连接配置在私有 `.local/v2-runtime`，不加入 Git。

V004/V005 步骤与回退分别见 `studio-platform-java/docs/model-playground-migration.md` 和 `agent-publication-migration.md`。没有删除旧表或旧对象，没有迁移生产数据。官方 DP 日常启动仅 validate，不自动更新表。

## 已执行的验证

| 范围 | 结果与证据 |
|---|---|
| Java 平台 | 最终 package：38 项，0 失败/错误；`studio-platform-java/target/final-publication-test.log` 与 surefire XML |
| Java MCP | 5 项通过；实际网关调用、重复提交、越权拒绝见 `evidence/dynamic-mcp-controlled-d0df614509134bd8ac0b0491929a8a17.json` |
| Agent 扩展 | 8 项通过；官方 SessionEventMapper 10 项通过，构建指纹见 `studio-agent-java/verification/model-evidence-build-20261101.json` |
| 合同 | Java 2 项、Node 25 项通过，共用兼容样例 |
| 前端 | Node 5 + Vitest 125 项通过，类型检查/构建通过；`studio-web/output/final-migration-unit-test.log`、`final-migration-build.log` |
| 不可变启动产物 | Python unittest 1 项通过，验证重新构建不能替换运行中的 JAR |
| 模型单/双对话 | 实际浏览器通过，1440×900；`studio-web/output/model-java/2026-11-01T12-49-19.234Z/`。这是该报告记录的 JAR 版本，不将它自动计作后来新 JAR 的验收 |
| 对话空闲请求 | `output/model-idle/2026-11-01T12-52-00.374Z/report.json`：终态后 10 秒无 API 请求；不是全系统数据库压力验收 |

模型和 MCP 均为明确标识的受控服务。完整 Agent Skill/MCP/Debug 与发布浏览器验收结果在本报告末尾单独记录；服务健康 200 不计为业务通过。

## 启动、验证与停用

从 `/Users/ahs/project/Agents/AI-Studio/project` 执行：

```sh
python3 studio-deploy/local_stack.py status --components platform,web,mcp,fixtures,control,scheduler,gateway,data
# 只启动尚未运行的组件，不执行表迁移
python3 studio-deploy/local_stack.py start --components platform,web,mcp,fixtures,control,scheduler,gateway,data
```

入口 `http://127.0.0.1:5180/`；使用本轮实际创建并验证登录的测试账号及用户提供的密码。页面沿用完整工作台；未迁移接口明确报错，不接旧平台兜底。

各工程构建命令见相应 README。已有锁定工具链下，先在 `studio-contracts` 执行 Maven install，再分别 package 平台/MCP/Agent 扩展；官方数据面补丁须单独构建，不能只编译插件。前端在 `studio-web` 执行 `pnpm test && pnpm build`。

```sh
cd studio-web
# 使用已授权的本地隔离栈与私有测试登录状态；会新增测试配置/记录
node tests/model-java-live.mjs
node tests/agent-java-live.mjs
node tests/agent-publication-live.mjs
```

停用新链路：先等待在途运行结束，再 `python3 studio-deploy/local_stack.py stop --components web,platform,data,scheduler,gateway,control,mcp,fixtures`。保留全部表、模型指纹、官方工作空间和证据；不清库，不自动恢复/启动旧平台。回退代码或产物不能悄悄把 Java 会话交给 Python 检查点恢复。

## 未完成与风险

- 多成员官方装配/动态委派、完整上下文/记忆策略、整次 Run 预算尚未完成。单次模型 HTTP 超时不等于总运行超时。
- 当前旧 Agent 页读取真实持久事件，每 5 秒在运行时刷新；原生逐 token SSE 尚未接入。模型操场持久 SSE 已独立实现。
- 发布后的网页/外部 API/H5 消费路由、旧会话下一轮采用新正式版本尚未接通；页面不显示虚构访问地址。独立 H5、知识产品、代码 Skill 沙箱未交付。
- Agent 适配当前支持 OpenAI Chat；模型操场的媒体、附件和其余协议未全部迁移。
- 旧业务数据及历史 ID 尚未导入新库，旧数据保留。未迁移功能不能以菜单保留代表可用。
- 冷启动 Agent 提交曾耗时约 55 秒，仍需分段优化；不能宣称全系统速度问题已解决。
- 当前本地单平台进程；跨实例的发布注册协调和模型启动恢复尚未做多实例验收。
- Live 厂商、容器部署、生产恢复均未验证。

此前 Agent 失败与恢复证据保留，恢复混写来源说明见 `studio-web/output/agent-java/RECOVERY-PROVENANCE-20261101.md`。后续恢复只 GET 同一运行，写独立时间戳/UUID证据，不覆盖原失败报告，不重发未知操作。

## 最终受控联调与 Debug 归属修正

- 运行平台 JAR：`177e2cb22e965123ff36854ad72a6775b4140bdcb8d6bec32e964439bee9d213`；官方 DP：`88d14fd63a795af25fba18fbcfd39cce7b244d3cecf4993f82adcdec27462ea9`。实际 PID/不可变启动包和插件指纹记录在 Agent 报告。
- 模型单/双对话在这个平台包上重新通过：`studio-web/output/model-java/2026-11-01T13-34-29.789Z/report.json`。参数 0、实际 SSE、幂等冲突、匿名拒绝、用量与双列显示通过。
- Agent 实际 Run `bee72022-1954-40fa-b0c9-22a4da80096a`，Session `62fbe8d1-a068-3e9d-9db9-f332895790cc`：三轮官方模型调用、真实 Skill 正文读取、授权 `lookup_order` SUCCESS、最终回答均通过；`studio-web/output/agent-java/2026-11-01T13-32-55.349Z/official-evidence.json`。新会话隔离检查通过。
- 上述 Agent 脚本原报告虽然为 pass，但原独立 Debug 截图在数据返回前拍摄，**该截图不计视觉通过**。人工复核发现后，保留原件并加强断言：必须等非零事件、三条模型调用、实际请求/响应详情显示后才能截图。
- 用户最新要求已实现：Debug 放入 `#/observability/debug?run=…&session=…`，显示完整工作台且主菜单选中观测中心；Agent 运行记录仍归 Agent 操场。旧 `/java.html#/debug/:run?session=…` 重定向到新地址。返回原会话保留定位，不提交新运行。观测中心新增 Debug 定位入口。
- 同一 Run 的只读复核通过：`studio-web/output/observability-debug/2026-11-01T13-39-12.509Z/report.json`，包含 1440×900 模型请求、工具结果、返回对话，以及 390px 窄屏截图。显式 reply ID 关联模型开始/结束，缺少父 ID/Attempt/记忆证据仍显示未采集。Agent 长名称不再挤入 28px 头像格。
- 发布 v1 → v2 → 回退 v1 → 复用 v2、同键重放、异体冲突 409、匿名 401 通过：`studio-web/output/agent-publication/2026-11-01T13-27-39.812Z/report.json`。这里只验证官方 CP 固定配置注册/read-back，没有把每次发布当作 DP 实例加载或模型推理验证。文案已改为“配置注册通过”，只读截图见 `output/publication-copy-review-2026-11-01T13-33-42.390Z/`。
- 最新前端 Node 6 + Vitest 126 项（132 项）通过，类型检查/构建通过：`studio-web/output/debug-routing-tests.log`、`debug-routing-build.log`。构建有体积大于 500 kB 的 chunk 提示，未视为错误或已完成性能优化。

只读 Debug 复核命令：在 `studio-web` 执行 `node tests/observability-debug-live.mjs output/agent-java/2026-11-01T13-32-55.349Z/report.json`。新报告保存独立目录并记录原报告哈希，不覆盖原证据，不重发 turn。首次定位脚本遇到菜单/面包屑重名导致断言歧义，失败报告也保留；修正为工作台主导航范围后通过。

窄屏缩放等待布局稳定后再次只读验证通过，最终截图在 `studio-web/output/observability-debug/2026-11-01T13-40-48.042Z/`；没有重新执行 Agent。


## 后续后端增量与未通过项（2026-11-01）

最新接口接线、123项平台测试、5项Java合同、44项Node合同、新JAR指纹及回退方法见`../studio-platform-java/docs/BACKEND-INCREMENT-20261101.md`。前文各时间点的截图/测试仅属于当时产物，不代表本批验收。本批新增测试集/批次、发布消费、私有图标、Skill包归档和PNG/JPEG附件，无DDL。

远程受控联调两次未通过：官方配置注册超时502；固定配置独立会话创建成功后消息结果未知409，GET事件0项，没有重发。证据`evidence/backend-increment-20261101/`。知识服务按用户要求暂停，原平台未启动。当前只允许Codex内置浏览器；上文外部Chrome脚本为历史证据，不得再按旧命令运行。内置浏览器导航5180超时，本批视觉未验收。
