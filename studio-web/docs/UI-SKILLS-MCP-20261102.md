# Skills、MCP 与智能体验页面增量

本批只修改 `studio-web`，基于 `studio-v2` / `96f2796` 的当前迁移工作区继续实现。未修改 Java、H5、MCP 服务、合同源码、数据表或生产配置，未提交或推送 Git。后端归迁移侧负责，共享 Java 实例未由页面侧启停或替换，原平台未启动。

## 代码与入口

| 入口 | 本批实现 | 主要代码 |
|---|---|---|
| `#/skills` | 无独立大标题；1920 下四列、服务端搜索/类型/分页；12/24/48；详情返回保留筛选及列表容器 | `resource-workspace/SkillsPage.tsx`、`ResourceDirectory.tsx` |
| `#/skills?resource=<id>` | 完整文件工作区，左右可调，Markdown 源码/预览；Python 行号、高亮、缩进及撤销；多文件草稿、上传冲突、JSON/ZIP 导入预览 | `SkillFileWorkspace.tsx`、`CodeEditor.tsx`、`skillFiles.ts` |
| 同上 | 保存草稿与发布分开；校验按文件/行定位；格式化候选先预览、应用后可撤销；历史只读、基于历史编辑、JSON 导出 | `SkillsPage.tsx`、`skillApi.ts` |
| `#/mcp` | 无独立大标题、数量栏、刷新按钮或默认右侧空详情；卡片/列表共享服务端过滤与分页；视图偏好保存 | `McpPage.tsx`、`ResourceDirectory.tsx` |
| `#/mcp?resource=<id>` | 独立配置/调试页面，55%/45% 可拖动；按来源、连接、工具、参数逐步展示；已有工具 Schema 只读；HTTP 多工具、嵌套 Schema、JSON Pointer 映射、凭据引用 | `McpWorkspaceView.tsx`、`SchemaForm.tsx` |
| 同上 | 固定草稿修订下发现和测试；业务错误/拒绝/未知分别展示；实际请求及返回、历史、保存示例、候选结构确认；旧结果明确标记 | `McpPage.tsx`、`mcpApi.ts` |
| 同上 | 发布与保存分开，历史固定快照只读；导出使用后端剥除凭据绑定的模板 | `McpPage.tsx`、`mcpApi.ts` |
| `#/experience` | 静态首页缩略图列表、三栏工作区、首页选择、发布/嵌入设置 | `experience/ExperiencePage.tsx`、`ExperienceList.tsx`、`ExperienceWorkspace.tsx`、`HomePicker.tsx`、`PublishDialog.tsx` |
| 同上 | 中间使用实际 H5 iframe；环境地址、短期授权握手、精确来源与 nonce 校验；会话切换 ACK；右侧数据由管理接口读取，缺失耗时显示未采集 | `experience/H5Frame.tsx`、`experienceApi.ts` |

以上路径均相对于 `src/workbench/features/studio/`。入口接线位于 `features/agents/RuntimeResources.tsx`、`AgentStudioRoute.tsx` 及 `StudioPages.tsx`。资源页删除了外层标题网格行，避免留下 57px 空行或将全部内容挤进标题行。

## 合同与写入边界

- Skills 通过正式 `@agent-studio/contracts/skill-workspace` 使用 `/api/skill-workspaces`，不把旧“归档即创建资源”接口改名为草稿。首次编辑已发布旧 Skill 保留 `expectedRevision="0"` 和 `basePublishedRevision`；修订号全程为字符串。
- 文件按 Base64 保存，编辑文本时移除旧摘要，由服务端重算。二进制不按文本解码，仅预览允许的图片或下载。大小限制来自列表/详情，不自行扩大。包在后端解析，不在浏览器执行脚本。
- 校验和格式化使用后端返回结果。Python 格式化依赖 `staticPython` 能力；Markdown 不展示格式化已支持。`scriptExecution=false` 时脚本仅可保存草稿，发布按钮不可用。附件运行能力未开放时明确提示。
- MCP 通过正式 `@agent-studio/contracts/mcp/workspace` 使用 `/api/studio/mcp-workspaces`；凭据目录为 `/api/studio/mcp-credentials`。页面只保存凭据引用，不接收、回显或导出明文密钥。
- MCP 输入表单保留字段存在性，区分必填与 null，保留 `0`、`false`、空字符串；示例与 Schema 默认值不会自动填入请求。复杂 Schema 仍由后端做权威校验。
- 工具结果未知时，已有 operationId 仅 GET 该操作；完全没有收到 operationId 时，仅 GET 原 `requestKey`。不会自动重放工具 POST，也不会创建新幂等键来“重试”。
- 调试、示例及候选结构绑定配置摘要。修改后显示旧结果，不将其当成当前验证。确认出参后由后端应用；远程 MCP 的平台补充 Schema 不覆盖上游定义。
- Experience 通过 `/api/studio/experiences` 的草稿、发布、预览票据、会话和管理证据接口。外部接入仅使用后端返回的发布 URL；预览 URL 不包含密钥或票据。新配置通过新会话生效，历史运行不换版本。
- 本批没有新增轮询；列表查询有缓存，搜索防抖，测试及未知结果核对均由明确操作触发。

## 构建、验证及证据

Node `v24.18.0`、pnpm `10.32.0`。CodeMirror 7 个直接依赖锁定确切版本，编辑器按需加载；DOM 测试依赖 `jsdom@26.1.0`，兼容工程声明的 Node 版本范围。

```sh
cd /Users/ahs/project/Agents/AI-Studio/project/studio-web
pnpm install --frozen-lockfile
pnpm typecheck
pnpm test
pnpm build
```

本批证据文件：

- `output/resources-ui-typecheck.log`
- `output/resources-ui-tests.log`
- `output/resources-ui-build.log`
- `output/resources-ui-interactions.log`
- `output/workbench-tests.json`
- `output/resources-ui-files.json`：对应源码和依赖文件摘要。

最终资源工作区检查实际结果：`pnpm typecheck` 通过；`pnpm test` 的 6 项 Node 测试及 14 个文件、185 项 Vitest 全通过；`pnpm build` 通过。含最新首次保存与当前文件保留修改，不能拿前一轮 180 项结果替代。

`output/workbench-tests.json` 会被后续定向测试更新；本批 185 项的完整证据以 `output/resources-ui-tests.log` 为准。后续 Debug 接线另见 [DEBUG-LOCATOR-20261102.md](DEBUG-LOCATOR-20261102.md)，不把其定向结果混称为资源整批回归。

单元测试覆盖文件路径/二进制、旧摘要移除、跨语言合同的调用参数、大字符串修订、首次旧版本编辑、0 值/空值、上游只读、未知结果核对、预览来源/握手消息和耗时缺失。受控 DOM 测试覆盖首次保存保留工作区与焦点、Skills 保存保留文件、保存冲突保留输入、两种未知结果不再 POST。

这些测试使用明确的受控 fixture，不证明真实 MCP、HTTP API、模型或 H5 联调成功。构建仍有大于 500kB 的分块警告，编辑器已拆为按需加载块；没有把警告隐藏。

## 当前未验收项

1. 迁移侧尚未在共享 Java 实例加载本批新路由；页面对旧实例的 404/503 不应视为空数据或成功。加载服务需遵守用户最新授权约束，由迁移侧负责申请和操作。
2. 实际 Java → MCP SDK / HTTP 工具 → 示例/候选 → 发布 → Agent 固定版本消费，需要共同联调，不能以本批前端 fixture 测试替代。
3. 实际 H5 的授权、会话恢复、首页/卡片、对外发布及客户身份/嵌入源策略需联调。工作台没有另写一套手机聊天来替代 H5。
4. 内置浏览器导航到 5180 超时，随后 `Page.getFrameTree` 与截图接口也超时。当前 Vite URL 的 HTTP 响应为 200，但无法据此证明页面渲染正确。本批没有可交付的新截图，未完成 1920×1080、100% 缩放视觉验收；真实手机浏览器也未验收。未启动本地 Chrome，未把旧截图当新证据。
5. Scripts 无可用执行边界时不能运行；Ruff 未配置、附件运行能力缺失等按实际 capability 展示，不伪装成已执行。

## 预览与回退

当前复用已启动的 `http://127.0.0.1:5180/`，无需再启动第二份。前端单独启动命令如下，仅在确认当前端口未运行且需要恢复前端时使用；不启动 Java、数据库、Worker 或旧平台：

```sh
STUDIO_COMPAT_API_URL=http://127.0.0.1:18100 \
VITE_STUDIO_H5_URL=http://127.0.0.1:5181/ pnpm dev --port 5180
```

静态部署可撤回本批前端产物并恢复上一份已验证产物；本批无数据库迁移可回退。旧 `studio/` 源码和旧接口继续保留，不通过回退脚本自动启动。旧 Skills/MCP 页面源文件暂留兼容参考，当前业务导航只接新工作区。

## 追加：Agent 广场卡片缩小

入口 `http://127.0.0.1:5180/#/explore/agents`。只给列表添加 `studio-agent-gallery` 作用域，在 `StudioDirectory.tsx` 和 `studio.css` 中把桌面卡片改为四列、间距 14px、内边距 16px、最小高度 210px、图标 36px、标题 14px。1200/980/640px 以下依次为三列、两列、一列。

保留原名称、用途、发布状态、成员数量、版本说明、打开应用、搜索筛选和分页；没有改模板中心共享卡片，也没有把整页缩放。沿用现有 Vite HMR，不重启前端或 Java。构建证据为 `output/agent-gallery-compact-build.log`；内置浏览器仍不可用，视觉效果未验收，未提供替代或伪造截图。

## 追加：Skill 编译总预算

`limits.maxDefinitionBytes` 为可选后端限额。在文件限制提示附近独立展示“Agent／团队编译总预算”，说明覆盖全部 Skill 定义 JSON、Base64 文件内容和团队清单；未返回该字段时不自行填充。原单文件、单包限制保持使用 `maxFileBytes`、`maxTotalBytes`，将原“总计”文字明确为“单包”，不会把 8 MiB 当作单包上传额度。

类型检查和构建均通过，证据为 `output/skill-definition-budget-typecheck.log` 和 `output/skill-definition-budget-build.log`。此追加仅更新限额提示，未重复运行前一批 185 项测试，也没有重启服务；该提示的最新浏览器渲染仍未验收。
