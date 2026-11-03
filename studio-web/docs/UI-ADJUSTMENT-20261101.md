# 页面改造记录 · 2026-11-01

本次只修改 `studio-web`。Java、MCP、合同、独立 H5 和数据库迁移由另一工作会话负责；没有启动旧平台，没有执行数据库迁移、远程部署或 Git 推送。

## 当前操作流程

用户最新修正覆盖此前的成员侧栏方案：

- 列表打开智能体 → 只读预览。
- 预览里的画布／成员列表切换位于内容区域标题栏，使用带 Tooltip 和键盘支持的两个图标按钮。
- 点击「编排」→ 成员配置主页面，地址 `#/agents/members?application=…`。不再叠加画布和成员配置侧栏。
- 成员配置先显示名称、模型、系统提示词。头像／职责、Skills、MCP、委派授权、模型参数、上下文与运行限制、记忆按需展开。关闭的资源／参数区域不预先挂载查询。
- 保存停留原页，保留当前成员和输入。保存期间暂时禁用编辑区域，避免响应覆盖同时输入的修改。
- 调试使用已保存配置；未保存时提供「保存并调试／取消」。配置变化后开启新的调试会话，不自动发布。
- 版本保留发布和回退，在屏幕居中的弹窗中打开，内容区域独立滚动。

## 其他已实现的页面调整

| 范围 | 实现 |
|---|---|
| 模型广场 | 模态、单双模型及右侧操作合并一排；调试面板与新对话逻辑保留；媒体模态不新增不支持的双模型 |
| 密度 | 移除应用列表重复标题行，筛选与创建操作合一；卡片自适应紧凑网格，标题和字号收紧；移除只读预览徽标 |
| 名称 | 智能体标题、成员卡片、紧凑列表使用 12 个 grapheme 显示截断；统一 Tooltip；完整值继续用于保存 |
| 智能体验 | 实际独立 H5 iframe 宿主；约 393×852 屏幕；选择、加载及连接错误在手机区域显示；浏览器打开使用同一 H5 |
| H5 身份 | 精确 origin/source/nonce 校验；一次性票据通过 postMessage 传递；不放 URL、持久存储或日志；收到 connected 才显示连接成功 |
| 观测中心 | 同一工作区四标签；保持主导航选中；运行进入 Debug；URL 保存定位与筛选；访问过的标签保持挂载以保留状态 |
| 记忆 | 管理菜单、搜索入口移除；旧链接提示暂未开放；智能体已有绑定和配置继续保留 |
| 预览刷新 | Vite 排除 output、.playwright-cli、dist，避免生成测试 HTML 时触发用户预览整页刷新 |

主要文件：`src/workbench/main.tsx`、`routes.ts`、`layout-v2.css`、`NameText.tsx`、`workbench.tsx`、`ChatTopbar.tsx`、`records.tsx`；`features/agents/AgentStudioRoute.tsx`、`MemberConfiguration.tsx`、`OrchestrationWorkspace.tsx`、`ReleaseWorkspace.tsx`；`features/studio/ObservationWorkspace.tsx`、`OfficialDebug.tsx`、`H5Experience.tsx`、`MobileHomePage.tsx`、`StudioHeader.tsx`、`StudioDirectory.tsx`；`vite.config.ts`。没有修改兄弟工程的业务实现。

## 运行

工作目录：`/Users/ahs/project/Agents/AI-Studio/project/studio-web`。

```sh
pnpm install --frozen-lockfile
STUDIO_COMPAT_API_URL=http://127.0.0.1:18100 VITE_STUDIO_H5_URL=http://127.0.0.1:5181/ pnpm dev --port 5180
```

访问 `http://127.0.0.1:5180/`。账户接口由 Java 提供，使用真实登录；本预览没有启用 Mock。Java 和 H5 由迁移会话单独维护，不包含在上述前端启动命令中。

```sh
pnpm typecheck
pnpm test
pnpm build
```

停用前端：在所属 Vite 终端按 Ctrl+C。该操作不修改数据库，不停止后端、H5 或原工程。不在共享工作区执行 reset/clean；代码回退必须按本次前端文件范围处理，保护迁移会话的未提交工作。

## 验证边界和证据

非浏览器最新结果：类型检查通过；6 项证据／工程边界测试和 134 项单元／组件测试通过；生产构建通过，保留了现有大 bundle 提示。证据见 `output/ui-progressive-typecheck.log`、`ui-progressive-tests.log`、`ui-progressive-build.log`；紧凑布局这批代码的非浏览器检查也已通过，见 `output/ui-compact-typecheck.log`、`ui-compact-tests.log`、`ui-compact-build.log`。这些检查不代表浏览器交互或真实模型验收。

用户限制外部浏览器之前的最后一次受控浏览器回归为 14 项：12 通过、2 失败。失败涉及验收数据中的无效记忆 UUID，以及统计页同名文字的定位歧义；数据与定位已修正，另加保存合同校验。没有以修正代码冒充浏览器复验通过。

旧截图保存在 `output/ui-redesign/screenshots/`，全部为受控数据：

- `model-single-long-name-1920.png`、`model-dual-1920.png`、`model-debug-open-1920.png`。
- `agent-preview-1920.png`、`agent-preview-runs-1920.png`、`versions-published-1920.png`。
- `agent-debug-running-1920.png`、`agent-debug-succeeded-1920.png`、`agent-debug-failed-1920.png`。
- `observation-agents-1920.png`、`observation-debug-1920.png`、`observation-model-records-1920.png`。
- `h5-loading-1920.png`、`h5-home-1920.png`、`h5-chat-1920.png`、`h5-card-1920.png`、`h5-connection-failed-1920.png`。

**这些截图早于最后一批改动；其中旧成员侧栏设计已被用户最新要求替换，不能作为当前成员配置主页面的验收截图。H5 截图来自协议受控测试页，不是独立 H5 真实联调证据。** 初始失败记录保留于 output 下的 attempt 目录和各轮日志。

当前内置浏览器曾能列出标签，但本地页面导航、Page.getFrameTree 和截图先后超时；中间连接曾返回 Browser is not available。再次按 type:iab 有界检查，about:blank 创建并读取 AX 成功，但同一标签导航到本地工作台仍约 10 秒超时。用户要求只用内置浏览器后，没有继续运行 Chrome 回归。当前无法提供最新成员配置页和全部主页面的最终截图。

待完成的实际验收：最新成员主页面在 1920×1080 与窄屏的渲染；保存成功、409 冲突、成员切换及返回预览的状态保持；浏览器后退的未保存提示；观测四标签与筛选恢复；真实账户进入独立 H5、票据交换、首页／对话／卡片及浏览器打开。真实手机软键盘、安全区、生产嵌入许可和 Live 厂商调用尚未验证。

最新模型广场密度调整：工具栏最小高度 60→46px，操作按钮 36→32px，文字统一收紧到 13px，模型选择按钮 35→30px，选择行上下内边距 18→8px；仅修改模型工作区实际 CSS 尺寸，没有整体缩放。`pnpm build`（包含类型检查）结果见 `output/ui-model-compact-build.log`。本轮内置浏览器新标签导航再次超时，尚未取得最新截图。

卡片接口适配：ExperienceCards 请求必须带 sessionId，POST body 保持 {}，前端不上传生成文本；缓存按会话与 Run 固定。MobilePhone 已透传可选会话标识，缺失时不发无范围请求。类型检查及 11 项相关测试通过，日志为 output/ui-card-scope-*。这是保留组件的接口适配，独立 H5 的消费域卡片渲染由迁移会话继续实现；尚无本批真实业务联调结论。
