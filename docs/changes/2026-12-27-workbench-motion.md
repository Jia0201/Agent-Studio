# 2026-12-27 工作台卡片、资源管理和对话交互

## 目录卡片

这次调整覆盖 13 个目录，其中 11 个复用[卡片操作样式](../../studio-web/src/shared/styles/card-actions.css)。桌面端按复制、编辑、删除排列已有操作，图标按钮 32 × 32 像素，间距 2 像素。右侧保留原有主操作，高 28 像素。触屏按钮最小点击区域为 40 × 40 像素。只有主按钮自身悬停或获得键盘焦点时才变深。

Agent 广场卡片仅保留右侧「打开应用」，管理操作在 Agent 操场。AI 对话首页按历史版本 `6eda193` 恢复标题下方的操作栏。左侧为「编辑首页」和仅已发布首页可用的「体验」，删除图标靠右。上方手机预览继续使用统一样式。

每个目录保留原有权限和特有操作。只读提示词可复制，保存副本后获得新 ID。带时间的卡片将时间放在最左，操作按钮靠右排列，删除紧邻已有主入口。Skills、MCP、工具和提示词显示创建时间。工具类型位于名称下方，版本号位于右上角。模型管理沿用历史样式，左侧为默认设置，右侧为文字编辑和红色删除。知识库保留文档导入。

| 目录 | 工作台源文件，路径相对 `studio-web/src/features/` |
| --- | --- |
| Agent 广场、Agent 操场、应用模板 | `studio/StudioDirectory.tsx`、`agents/components/ApplicationList.tsx`、`studio/TemplatesPage.tsx` |
| 智能体验、AI 对话首页、卡片配置 | `experience/ExperienceList.tsx`、`experience/MobileHomePage.tsx`、`experience/CardsPage.tsx` |
| Skills、MCP 管理、工具 | `resources/SkillDirectory.tsx`、`resources/McpDirectory.tsx`、`resources/tools/ToolsPage.tsx` |
| 提示词模板、模型管理、知识服务、评测模板 | `prompts/PromptTemplates.tsx`、`settings/Configuration.tsx`、`knowledge/KnowledgeItems.tsx`、`eval/EvalTemplatesPanel.tsx` |

## 工作流和数据边界

- **资源迁移**　MCP、工具和卡片支持跨页选择、JSON 批量导出和导入。每批最多 100 份配置，合计不超过 32 MB。先校验文件，再逐项创建草稿。中途失败时已成功的草稿仍保留，重试前应核对已完成的数量。Skills 的批量导出为一个 ZIP，解压后可单独导入其中的每个 ZIP，内包合计上限 64 MB。跨空间使用需重新绑定托管凭据，分享文件前还需检查自写脚本和文本。
- **MCP**　详情默认打开配置，点「进入调试」切换到独立请求和响应视图。返回配置时保留当前编辑。卡片的检测行只展示连接状态，检测时间可悬停查看。调试按值组装参数，保留必填校验和有效的零值、布尔值。保存草稿为黑底白字，发送请求为浅灰底黑字。
- **Skills 与删除**　创建时间来自服务端最早持久化记录，目录预取与翻页共用该字段。编辑可取消，取消恢复已保存内容。Skills、MCP 和工具在确认后由平台校验权限和引用。Skills 删除使用草稿与发布版本组合校验和幂等键，引用冲突时保留资源。未保存的构建器编辑不构成持久化引用。
- **提示词**　[通用模板](../../studio-contracts/docs/prompt-templates.md)使用独立编辑页，顶部切换名称与描述、正文、版本记录。目录右上角展示版本，底部直接展示操作图标。
- **卡片设计与手机预览**　点击卡片进入编辑页。缩小模板选择器和标题栏，保留三栏标题，预览随可用空间调整，点选样式后定位到可滚动的设置区。移除业务分类、交互记录和输入框下方的按键说明。AI 对话首页与智能体验共用静止手机预览、状态栏和裁切方式。
- **对话与导航**　对话页快捷话术直接发送。工作台首页的示例只填入输入框，模板入口打开模板目录，待编辑内容可从历史入口恢复。侧栏移除当前应用并隐藏滚动条，保留滚动。目录筛选靠左、操作靠右，移除常驻刷新和操场排序下拉。模型调试在窄屏使用抽屉。租户与空间表单按内容确定弹窗高度。
- **异常**　服务读取失败优先显示内容区的统一错误与重试入口。对启动失败、页面渲染失败和开发时热更新失败提供可恢复提示。Vite 开发错误遮罩关闭，开发者仍可在终端排查具体错误。

## 配套改动

- `studio-web` 的 `index.html`、`vite.config.ts`、`src/entries/workbench/`、`src/layout/StudioLayout.tsx`、`src/shared/ui/{WorkbenchErrorBoundary,BatchTransfer}.tsx`、`src/shared/lib/batchTransfer.ts` 与共享样式负责页面恢复和公共操作。
- 功能入口包括 `McpPage.tsx`、`McpWorkspaceView.tsx`、`McpDebugPage.tsx`、`SchemaForm.tsx`、`SkillFileWorkspace.tsx`、`SkillDeleteDialog.tsx`、`skillApi.ts`、`skillZip.ts`、`PromptTemplateEditor.tsx`、`CardGuideEditor.tsx`、`CardConfiguration.tsx`、`CardStyleEditor.tsx`、`CardAssistant.tsx`、`HomeCardPreview.tsx`、`StudioHome.tsx`、`playground/Workbench.tsx`、`TenantWorkspace.tsx` 及对应样式和测试。知识服务 `UploadProcessing.tsx` 补充返回类型。H5 对话入口在 `studio-mobile/src/App.tsx`。
- `studio-contracts` 同步了 Skills、MCP 删除及通用提示词的类型、Schema、样例和测试。公共时间组件为 `CardCreatedTime.tsx`。平台 Java 涉及 `PlatformOrm`、 `SkillWorkspaceRoutes`、`SkillWorkspaceApi`、`WorkspaceDirectory`、`ResourceEntry`、`ResourceHeads`、`ToolReferences`、`McpWorkspace`、`McpWorkspaceApi`、`ToolWorkspace`、`ToolWorkspaceApi`、`PromptListing`、`PromptAndAgentResources` 和对应测试。

## 验证和回退

调整卡片时间与操作位置、恢复模型管理和 AI 对话首页样式后，定向回归通过 319 项。工作台 18 个测试文件覆盖 244 项，另有 15 项模块边界检查、34 项接口契约测试和 26 项平台测试。平台测试包含 MCP 首屏预取、列表与详情、Redis 缓存和工具 HTTP 接口。前端构建及平台打包通过，凭据扫描未发现问题。

共享测试环境仅切换平台后端，健康检查返回 200。Chrome 中 10 张 MCP 与 3 张工具卡片均显示创建时间，删除按钮与右侧主入口间距为 6 像素。当前空间的提示词为只读，编辑和删除由组件测试覆盖。

下表为首轮验证记录，与上述定向回归有重叠。

| 目录 | 命令 | 结果 |
| --- | --- | --- |
| studio-web | `pnpm test:boundaries`、`pnpm exec vitest run --fileParallelism --maxWorkers=4 --testTimeout=25000 --hookTimeout=30000 --reporter=dot`、`pnpm build` | 边界 15 项、组件与逻辑 1,280 项全部通过。构建通过，部分压缩分块大于 500 kB |
| studio-mobile | `pnpm test`、`pnpm build` | 96 项全部通过，构建通过 |
| studio-contracts | `node --test test/{skill-workspace,mcp-workspaces,mcp-management,tool-configuration,legacy-resources}.test.mjs` | 68 项全部通过 |
| 项目根目录 | `./mvnw -B -ntp -o -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dstudio.test.ruff="$PWD/.local/toolchains/skill-checks/bin/ruff" -Dtest=SkillWorkspaceApiTest,SkillWorkspaceDeletionTest,WorkspaceHttpApiTest,McpWorkspaceDeleteTest,ResourceEntryTest,InternalToolAccessTest,ToolWorkspaceHttpTest,McpManagementApiTest,McpWorkspaceTest test` | JDK 23、Ruff 0.14.3，64 项全部通过，跳过 0 项 |
| 项目根目录 | `python3 -B studio-deploy/check_source_secrets.py --include-dist` | 未发现凭据，跳过 3 个二进制文件 |

Chrome 已登录环境检查了 13 个目录，其中 12 个有实际卡片。Skills 两页共 22 条均显示创建时间，4 张评测模板的右侧入口底边对齐。当前空间的应用模板目录为空，只验证了空状态。MCP 验证了配置与调试切换、窄屏排版及服务恢复。开通租户和创建空间弹窗在 643 像素高的视口内分别为 310 和 234 像素高。验收未在共享环境执行实际删除、发布或第三方工具调用，未进行手机真机验收。

回退时先恢复上一版工作台与 H5 构建，再按需切回兼容的平台包。保留历史版本和已导入草稿，避免重复导入。若平台包缺少新字段或删除接口，需同步回退相应前端入口。参见[前端开发规范](../../spce/09-前端开发规范.md)。
