# 首页 UI 对齐记录 · 2026-09-27

## 范围与依据

本批仅修正 P00 首页与 20260927 交接包的视觉及列表衔接差异，不代表 28 页和 AgentScope 全量交付。

依据为仓库冻结副本 `docs/agent-studio/handoff-20260927/03-UI/prototype.html`、`source/styles/04-home-builder.css` 及 `screenshots/P00.png`。未修改原型，也未把演示 HTML 嵌入正式应用。

## 已确认差异及修正

- 旧首页缺少 1540px 最大版心，宽屏布局横向拉伸；新增居中版心。
- Hero 间距、表单宽度、装饰定位与原型不一致；按原型恢复标题、渐淡底色、760px 输入区、快捷问题和右侧三层装饰。
- 前两张管理卡片只有导航内容，未采用统一的标题与统计层；现在从手机首页、结果卡片的既有接口统计配置和发布状态。
- 原首页精选模板为固定空占位；现在与模板中心共享查询键及真实模板列表接口，展示最多四条记录。
- 首页与模板中心共用固定版本复制弹窗：关闭恢复触发按钮焦点，失败保留名称，相同内容重试复用幂等键，不自动执行模型。
- 空输入框不再因窄屏占位文字换行而增高；输入内容可增长至 110px，快捷问题替换后恢复适当高度。
- 统计读取失败显示“—”和重试，模板读取失败显示错误，不能伪装成零统计或空列表。

## 本批修改文件

1. `apps/web/src/features/studio/StudioHome.tsx`
2. `apps/web/src/features/studio/HomeOverview.tsx`（新增）
3. `apps/web/src/features/studio/TemplateUseDialog.tsx`（新增）
4. `apps/web/src/features/studio/TemplatesPage.tsx`
5. `apps/web/src/features/studio/studio.css`
6. `tests/ui/studio-shell.spec.ts`
7. 本记录。

CSS 在原有首页及响应式分区就地整理，没有在文件底部堆叠同名覆盖。保留其他未提交的既有实现。

## 验证证据

| 检查 | 结果与范围 |
| --- | --- |
| `pnpm lint` | 通过 |
| `pnpm typecheck` | 通过；最终 `pnpm build` 也重新执行 `tsc --noEmit` |
| `pnpm test:unit` | 31 个文件、268 项通过 |
| `pnpm exec playwright test --config tests/ui/studio.playwright.config.ts` | 21 项通过；使用隔离 API fixture，不连接厂商或改写业务数据库 |
| `pnpm build` | TypeScript、Vite Web、API 与 Worker 构建通过 |
| 本地真实账号 | 用户在现有浏览器自行登录；读取真实首页、打开模板中心再返回首页，未创建业务数据或调用模型 |

页面测试覆盖 1920、1440、1280、1024、390px。前三种宽度在独立禁止联网页面中渲染冻结原型，比较 Hero 高度、输入区宽度和相对纵向位置，差异不超过 1px。不能将 `min-height:205px` 误认为所有宽度下实际高度必须等于 205px；原型实际高度还由内容决定。

新增用例同时检查输入区垂直中线、内部滚动、真实列表字段呈现、统计来源、弹窗焦点恢复、失败重试以及不自动提交运行。首次测试暴露的手机占位文字撑高与弹窗焦点恢复问题已修复，最终整组 21 项通过。

产物（测试输出目录，不作为业务配置）：

- `output/playwright/studio-ui-20260927/results.json`
- `output/playwright/studio-ui-20260927/screenshots/home-aligned-empty-{width}.png`
- `output/playwright/studio-ui-20260927/screenshots/home-aligned-template-fixture-1440.png`：仅为测试接口数据展示证据，非真实账户模板。
- `output/playwright/home-alignment-live/home-live-1440.png`：真实登录账户页面。

真实账号在检查时有一个 Agent 草稿，手机首页、结果卡片、模板和近期运行为空。模板中心也确认没有应用模板，因此保留空状态，不复制原型中的演示记录。

## 边界

- 未改数据库结构、后端执行链路及账户权限，未清库、推送或公网部署。
- 未进行 Live 厂商或 AgentScope 执行验证；本批页面测试不能作为这些能力通过的证明。
- 自动需求理解与附件解析仍未接入。本批保留“创建可编辑草稿”的真实行为及限制说明，不改成虚假的自动生成。
- 截图中统计标签按现有接口能够证明的数据展示；不把限量返回的近期运行当成全量运行或会话数量。
- 账号密码、会话令牌未写入代码、报告或截图。
