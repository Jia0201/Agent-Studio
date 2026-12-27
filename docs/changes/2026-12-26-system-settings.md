# 系统设置

## 页面和操作

- [设置导航](../../studio-web/src/features/settings/StudioSettings.tsx)按个人账户和运行管理分组。选中的页面写入路由，可以刷新、前进和后退。移除「显示与动效」「本地偏好」以及工作台对旧偏好的读写。旧链接回到基本设置，保留操作系统的减少动效选项。
- [执行底座](../../studio-web/src/features/settings/RuntimeSettings.tsx)只读取运行网关发布的底座目录，展示数量、版本、可用状态及能力对比。目录不可用时提供重试。设置页不切换底座，也不修改应用或会话绑定。
- 平台管理员可以查看当前空间对话压缩和脚本沙箱的生效情况。复用 [Hooks 与 Sandbox 读取和校验](../../studio-web/src/features/settings/runtimePolicies.ts)，普通用户不请求管理接口。底座、开关、沙箱任一读取失败时，其他成功项仍可查看。
- [API Key 管理](../../studio-web/src/features/settings/AgentApiKeys.tsx)按用户和空间隔离列表及授权候选项。可以按密钥名称、智能体和状态筛选。创建时显示选中范围，同名智能体显示标识。完整密钥只在成功弹窗中显示一次，复制失败支持手动复制。撤销前列出影响范围。写入结果未知时只核对列表，不自动重发。
- 同步更新预览入口的身份信息和设置参数，预览脚本跳过当前创建助手不再支持的记忆资源。

## 内置智能体

- [目录](../../studio-web/src/features/settings/BuiltinAgents.tsx)按助手自己的 `skills` 显示名称、标识、规范、文件及可验证的来源。不展示顶部沙箱和默认模型摘要、助手版本号、会话权限面板或当前空间模型列表。旧平台没有返回挂载信息时明确提示。平台标记挂载不可用时隐藏该助手的残缺配置。
- [运行记录](../../studio-web/src/features/settings/BuiltinActivity.tsx)保留首页 Agent 创建助手最近 50 条操作，按 12、24、48 条分页。其他助手不借用首页的历史。点击「查看详情」后读取对应操作的时间、状态、结果和已记录的执行步骤。
- 新增[只读详情接口](../../studio-contracts/docs/agent-builder.md)与[响应合同](../../studio-contracts/schemas/builtin-activity.v1.schema.json)。由 [BuiltinActivityRequest](../../studio-platform-java/src/main/java/io/agentstudio/platform/applications/BuiltinActivityRequest.java) 校验平台管理员、有效成员身份及允许的查询参数。[BuilderActivity](../../studio-platform-java/src/main/java/io/agentstudio/platform/persistence/BuilderActivity.java) 按当前租户、空间、用户、会话、动作及原始时间定位操作。无记录返回 404，多条匹配返回 409。仅成功的开始或消息操作提取当次回执中的步骤。响应不包含对话原文、草稿、请求键和完整快照。

## 规范复核

- 个人资料与管理权限按用户、工作空间区分查询，切换后取消过期读取，丢弃迟到的写入回执。目录请求复用[工作台客户端](../../studio-web/src/shared/api/client.ts)的超时与取消机制。密钥列表及底座目录只缓存显示所需字段，[设置请求](../../studio-web/src/features/settings/settingsApi.ts)不将服务端错误原文带入缓存。
- 补充无权限、缺少身份、慢响应、切换工作空间、重复授权标识、字段错误、一次性密钥、挂载异常和操作详情测试。验证失败与无权限分别显示，已有输入在提交失败后保留。
- 目录与运行注册共用 [BuiltinAgent](../../studio-platform-java/src/main/java/io/agentstudio/platform/execution/BuiltinAgent.java) 和 [BuiltinDefinition](../../studio-platform-java/src/main/java/io/agentstudio/platform/compilation/BuiltinDefinition.java)。交付时需包含这两个新文件及关联的挂载目录，不能只提交调用方。目录中移除了会话权限说明，创建页的权限选择逻辑保持原样。

## 验证与回退

- 前端在 `studio-web` 执行 `pnpm test` 和 `pnpm build`。规则复核期间工作区有并行改动，第一轮全量测试在多项超时后中断。复测使用 `pnpm test --testTimeout=45000 --hookTimeout=45000 --fileParallelism --maxWorkers=2`。在 `studio-contracts` 执行 `node --test test/builtin-activity.test.mjs test/builtin-agent.test.mjs`。
- Java 使用独立构建目录。执行 `./mvnw -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=AccountsApiTest#apiKeysAreHashedScopedRevocableAndDoNotGrantAdministration,ContextCompactionApiTest,SandboxSettingsApiTest,AgentGatewaySettingsApiTest,McpGatewayPolicyApiTest,BuilderStoreTest,BuiltinActivityRequestTest,AgentBuilderTest,BuilderCatalogTest,BuiltinAgentHttpTest,BuilderSandboxTest' test`。其中 [HTTP 验收](../../studio-platform-java/src/test/java/io/agentstudio/platform/identity/BuiltinAgentHttpTest.java)使用 H2、合成账号和随机回环端口，核对首页、Skill、卡片三个助手的 1、2、5 个挂载以及单条操作的详情和失败路径。
- 浏览器使用模拟响应、合成账号及合同样例，覆盖 8 页和 320、390、1440、1920 四种屏宽、浏览器前进后退以及详情弹窗。复测确认普通成员没有请求管理接口、拒绝访问时不显示详情、单个助手挂载故障不影响其他助手。截图保存在本机 `output/playwright/settings-review/`。未使用生产账号、签发真实密钥或部署服务。
- 全量复测通过 977 项前端单元测试和 15 项边界测试。补充挂载不可用分支后单独复测了 13 项内置助手相关用例。前端构建通过，Vite 提示有压缩前大于 500 kB 的代码块。Java 相关测试 49 项、合同测试 2 项全部通过。平台 28 个主包通过 `check_backend_layout.py` 循环依赖检查。业务表与源码交付检查分别使用 `python3 studio-deploy/check_business_storage.py` 和 `python3 studio-deploy/check_source_secrets.py --include-dist`。
- 后续执行模块改动期间，一轮 Maven 主源码清单有 266 个文件，测试编译找不到新增的 `BuiltinAgent`。下一轮清单包含 268 个文件，按要求停止扩大回归。固定本次源码，使用空输出目录和 `javac --release 17` 编译两处报错测试及相关实现。以无界面模式运行 JUnit，内置身份校验、挂载及详情 HTTP 请求、访问控制、历史操作定位共 4 项通过。此前的 49 项结果对应执行模块变更前的版本。
- 无数据库迁移。前端与平台需同时更新以支持运行详情。回退时先还原本次前端与预览入口，再移除详情路由、读取实现和关联测试合同，分别重新构建。保留其他任务对助手挂载和队列的改动。回退不会恢复已撤销的密钥。
