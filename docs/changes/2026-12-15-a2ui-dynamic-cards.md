# 2026-12-15 A2UI 动态交互卡片接入与旧版静态卡片替换

## 变更目标

- 移除旧版静态键值结果卡片（`result_card` / `ExperienceCardsApi` / `ExperienceCards`），统一迁移为官方 [A2UI (Agent-to-User Interface)](https://github.com/a2ui-project/a2ui) v1.0 动态拼装交互卡片体系。
- 保持“业务数据层”与“UI 渲染层”解耦：MCP、HTTP 工具或沙箱脚本只需返回纯业务 JSON；未启用 A2UI 时由智能体以自然语言/Markdown 描述，开启成员级 `a2uiEnabled` 后由智能体动态组合官方 Basic Catalog 组件并支持 `userAction` 回传。

## 代码修改范围

1. **跨端契约（`studio-contracts`）**
   - 新增 `typescript/a2ui.ts` 并导出 `@agent-studio/contracts/a2ui`：包含 A2UI v1.0 / v0.9 协议消息解析（支持正文与 ```` ```a2ui ```` JSONL 混排、独立 JSON/JSONL、流式未闭合块渐进解析、安全路径与 URL 校验）、18 个官方 Basic Catalog 元数据、3 套互动演练预设与 `formatA2uiUserAction` 回传格式化。
   - `schemas/agent-definition.v1.schema.json` 与 `typescript/legacy/agent/applications.ts` 新增成员可选布尔开关 `a2uiEnabled`。
   - 移除旧版 `legacy-result-card.schema.json`、`experience-cards.ts` 及其夹具与测试；新增 `test/a2ui.test.mjs`。
2. **Java 平台后端（`studio-platform-java`）**
   - 新增 `A2uiCardsApi.java`：提供空间级 A2UI 主题与组件白名单（`GET/PUT /api/studio/a2ui/settings`）、可持久化的业务卡片 Few-Shot 范例 CRUD（`GET/POST/PATCH/DELETE /api/studio/a2ui/cards`）及基于 `SkillBuilderModel` 的真实模型卡片生成接口（`POST /api/studio/a2ui/cards/generate`）。
   - `LegacyDefinitions.java` 支持 `a2uiEnabled` 与 `a2uiCardIds`（最多 12 个卡片范例 UUID）校验与往返存储。
   - `DefinitionCompiler.java` 在成员启用 `a2uiEnabled` 时，自动向编译后的 `system` 提示词注入官方 A2UI v1.0 规范、当前空间的 `allowedComponents` 组件白名单，以及该成员挂载的业务卡片 Few-Shot 布局范例，覆盖 `agentscope` / `pi` / `google-adk` 全部运行时底座。
   - `StudioDirectoryApi.java` 首页卡片统计接入真实 `a2ui-card-guide` 持久化记录；移除 `ExperienceCardsApi` 及旧版 `result_card` 路由与校验。
   - 新增 `A2uiCompilationTest.java` 并更新相关测试。
3. **Web 工作台（`studio-web`）**
   - 安装官方 `@a2ui/react`（0.17.1）与 `@a2ui/web_core`（0.18.0）。
   - 新增共享组件 `src/shared/ui/A2uiMessage.tsx`、`A2uiThemeProvider`（挂载在 `StudioLayout.tsx`，全局下发空间保存的主题主色、圆角、排版密度）与 `src/shared/api/a2uiApi.ts`。
   - 接入 `ConversationWorkspace.tsx`、`AgentStudioRoute.tsx` 与 `MobileHomePage.tsx`，支持卡片按钮/表单 `onAction` 自动回传触发下一轮对话。
   - 在 `MemberConfiguration.tsx` 增加“A2UI 动态交互卡片”开关及空间业务卡片范例多选挂载（`a2uiCardIds`）。
   - 将 `/cards`（`CardsPage.tsx`）重构为 **A2UI 动态卡片范例、主题与组件白名单管理中心**：包含「业务卡片范例（真实 CRUD + 粘贴业务 JSON 由真实模型 AI 生成 + 折叠式高级 JSONL 微调 + `@a2ui/react` 交互预览与 `userAction` 监视器）」、「主题与组件白名单（品牌主色/圆角/密度 + 18 个官方组件可视化白名单 + 实时效果预览）」与「关联智能体」三个视图。
   - 移除旧 `ExperienceCards.tsx` 与 `experienceCardRequest.ts`。
4. **独立 H5 端（`studio-mobile`）**
   - 安装官方 `@a2ui/react`（0.17.1）与 `@a2ui/web_core`（0.18.0）。
   - 重构 `src/components/ResultCards.tsx` 使用官方 `MessageProcessor` + `A2uiSurface` 渲染图文混排与动态卡片，在 `App.tsx` 接入 `onAction` 自动发起后续轮次，移除 `ChannelClient.cards()` 旧接口调用。

## 验证与回退

- 验证项：
  - `studio-contracts`：`pnpm test`（Node 合同测试）与 `./mvnw -pl studio-contracts test`（Java 合同测试）
  - `studio-web`：`pnpm build`（类型检查 + Vite 构建）与 `pnpm test`（边界测试 + Vitest 单测）
  - `studio-mobile`：`pnpm build`（类型检查 + Vite 构建）与 `pnpm test`（Vitest 单测）
  - `studio-platform-java`：主代码编译通过（`studio-platform-java` 现有工作树中无关文件 `MobileHomesTest.java` 与 `AssetLibraryApiTest.java` 存在未修改的编译错误，已保持隔离未改动他人代码）。
- 回退方式：
  - 单个智能体只需在编排配置中关闭 `a2uiEnabled` 即可立即退回纯文本/Markdown 描述，无需改动任何业务数据工具。
  - 代码级回退可通过 Git 还原上述模块变更并重新执行 `pnpm install`。

## 2026-12-16 卡片保存与验证补充

- `A2uiCardsApi` 在写入事务内按租户、空间和用户查询已有设置。创建或更新卡片范例时，携带幂等键的重复请求返回原回执，同键不同内容返回冲突。该回执机制仅适用于卡片范例。沿用现有资源和回执表。
- `A2uiCardsApiTest` 与 `A2uiCompilationTest` 共 5 项通过，使用隔离测试数据。工作台 `CardsPage` 与 `A2uiMessage` 组件测试共 5 项通过，`pnpm typecheck` 通过。运行 `node --test studio-contracts/test/a2ui.test.mjs` 通过 9 项。
- 本次未连接实际 MySQL 或模型，未进行浏览器验收。需要回退本次增量时一并回退卡片接口和新增测试，保留已保存的配置与历史回执。
