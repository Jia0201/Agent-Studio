# 工作台统一输入与 Markdown 增量改版验收

日期：2026-09-12。范围为前端结构、样式、交互及相应测试。保留前一轮组件和业务状态，未修改后端源码、数据模型、模型调用、SSE、MinIO 与用量逻辑。

使用 frontend-design Skill 校准公共组件、正文层次和紧凑间距，沿用既有黑白灰规范；使用 Playwright Skill 补充浏览器尺寸与交互证据。

## 交付结果

- 登录页标题与 ∴ 使用左右布局，Logo 为 32px，表单仍居中。
- 对话、文本／视觉、Embedding、Rerank 查询统一使用 FloatingComposer。Rerank 候选文档仍为独立字段；媒体操场保留任务表单。
- 输入行按中心对齐，textarea 单行为 24px，等距上下内边距；随内容及输入行宽度变化增高，最大 160px。附件位于框内独立区域。
- 各操场、模型配置、历史、用量、Agent 预览删除内容区重复的大标题和静态介绍。保留字段说明、空状态、错误、运行状态、安全与 Mock 标记。
- 模型配置的页签与新增操作合并成紧凑工具栏；历史／用量的页签、刷新、导出置于顶部。
- 调试四页签及历史状态提供 hover、focus、触摸点击和 Escape 提示，正文不再长期显示参数和脱敏说明。
- 模型回答支持安全 Markdown；用户输入仍按纯文本显示。复制、导出和数据库原文保持不变。

## 假滚动实际原因

此前 FloatingComposer 已作为 flex 子项占据底部空间，但 conversation 又设置了 126px 底部 padding（移动端 116px），chat-scroll 另有 120px scroll-padding-bottom，形成重复预留。answer-body 还有 90／99px 最小高度，多轮追加的规则使实际高度难以判断。

修复后，顶部工具栏、模型栏、chat-scroll、composer 各自占位；仅 chat-scroll 为 flex:1、min-height:0 的纵向滚动容器。conversation 为 20px 4px 32px 正常间距，回答没有额外 min-height，操作栏距正文 16px。A/B grid 使用 align-items:start，比较区只处理横向溢出。

新文本到达时，只有原来距底部小于 70px 且内容实际超过容器时跟随。用户上翻后保留位置。模型 Markdown 更新前后保存并恢复当前回答内选区，避免追加文本使选择丢失。

## Markdown 与安全

使用固定版本 react-markdown 10.1.0、remark-gfm 4.0.1、remark-breaks 4.0.0。

- 不启用 rehype-raw，不使用 dangerouslySetInnerHTML；原始 HTML 显示为转义文本。
- URL 先经过 defaultUrlTransform，再仅放行 HTTP／HTTPS 与页内锚点，拒绝控制字符、javascript、data 等协议。
- 外链采用 target="_blank" 和 rel="noopener noreferrer"。
- 模型 Markdown 图片统一显示文本占位，不发起远程图像请求。原有 AssetResults 继续从受控资产接口预览。
- 代码仅显示；代码块和宽表格独立横向滚动，不撑破模型列。
- 流式使用累计文本渲染，未闭合片段有单元测试覆盖。

## CSS 清理

styles.css 按 Design tokens、基础／通用组件、Shell／Sidebar、Topbar、Chat、Floating composer、Debug、媒体、配置／记录、Login、Responsive、Reduced motion 分组。删除旧 composer、标题区、菜单编号等无对应 DOM 的规则，合并同作用域的重复选择器，并删除被后续 shorthand 覆盖的失效属性。

静态解析核验：483 条规则，同作用域重复选择器 0；响应式断点统一为 1100px、840px，减少动态效果规则集中于末尾。Markdown 样式独立置于 markdown.css，明确覆盖纯文本 white-space 规则。

## 修改文件

- apps/web/src/main.tsx
- apps/web/src/workbench.tsx
- apps/web/src/FloatingComposer.tsx
- apps/web/src/DebugPanel.tsx
- apps/web/src/HelpTooltip.tsx
- apps/web/src/configuration.tsx
- apps/web/src/records.tsx
- apps/web/src/styles.css
- apps/web/src/MarkdownMessage.tsx（新增）
- apps/web/src/markdown.css（新增）
- package.json、pnpm-lock.yaml
- tests/e2e/compact-workbench.spec.ts（新增）
- tests/e2e/workbench.spec.ts
- tests/e2e/login.spec.ts
- tests/unit/markdown.test.ts（新增）
- docs/KNOWN-ISSUES.md、本报告

已检查 ChatTopbar.tsx、Sidebar.tsx、packages/ui/index.tsx；沿用上一轮实现与公共组件。

## 实际执行结果

| 命令 | 状态 | 证据 |
| --- | --- | --- |
| pnpm lint | PASS | 最终执行退出码 0 |
| pnpm typecheck | PASS | 最终执行退出码 0 |
| pnpm test:unit | PASS | 4 文件、90 测试；output/vitest/results.json |
| pnpm test:e2e | FAIL | 最终完整运行 14 PASS、1 FAIL、0 skipped；223.4 秒 |
| pnpm build | PASS | 最终执行退出码 0；CSS 39.30 KB，页面主包 90.01 KB；无 500 KB 警告 |

E2E：[HTML 报告](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/html/index.html)、[原始 JSON](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/results.json)。

新增四组前端验收均通过。保留的业务用例中，“双流一侧失败仍保留另一侧结果和独立重试”在最后的全部停止步骤失败，不能将整套 E2E 标记为通过。

渲染／尺寸验收使用明确的浏览器 Mock；真实业务回归使用本地 Mock 厂商和已授权测试 MySQL／Redis／MinIO，不代表付费真实厂商 API 联调通过。

## 新增 23 项前端验收对应证据

证据简称：C1=统一输入框测试；C2=短回复测试；C3=Markdown测试；C4=流式阅读测试；L=登录测试；W=原有 workbench.spec.ts。

| 项 | 验收内容 | 状态 | 证据 |
| --- | --- | --- | --- |
| 1 | 登录 Logo 位于标题右侧 | PASS | L boundingBox |
| 2 | 390px 登录不溢出 | PASS | L scrollWidth 与 boundingBox |
| 3 | 对话、文本／视觉、Embedding 统一输入框 | PASS | C1，各页面真实组件 |
| 4 | 媒体页保留任务表单 | PASS | C1、W 多模态运行 |
| 5 | 单行文字垂直居中 | PASS | C1 中心差 0px、行高／高度 24px |
| 6 | 多行增高及上限内部滚动 | PASS | C1 3行>=72px，20行=160px且scrollHeight>clientHeight |
| 7 | 中文输入法 Enter 不提交 | PASS | C1 composition／isComposing，值保持且无回答 |
| 8 | 短回复无假滚动 | PASS | C2 四视口 scrollHeight=clientHeight |
| 9 | 正文与操作按钮无异常空白 | PASS | C2 间距 15–17px |
| 10 | 长回答实际溢出后才滚动 | PASS | C2／C3 |
| 11 | 输入框不遮挡末条回复 | PASS | C2／C3 容器与composer几何边界 |
| 12 | 上翻后流式不拉回底部 | PASS | C4 内容增长>30字符，scrollTop保持100 |
| 13 | 非聊天页无重复标题和介绍区 | PASS | C1 |
| 14 | 模型配置不重复大标题 | PASS | C1、W 配置页工具栏 |
| 15 | 调试说明不长期占位 | PASS | C2、DebugPanel |
| 16 | Tooltip hover／focus／触摸／Escape | PASS | C2 |
| 17 | Markdown 标题／强调／列表／表格／引用／代码 | PASS | C3、8项 Markdown 单元测试 |
| 18 | HTML／事件／危险协议不可执行 | PASS | C3 DOM／网络／dialog断言、单元测试 |
| 19 | 表格、代码不撑破列 | PASS | C3 宽表／长代码横向溢出，页面不溢出 |
| 20 | 双模型短列不被长列拉高 | PASS | C3 短列<180px，操作栏紧邻 |
| 21 | 1440／1280／840／390核心操作 | PASS | C2／C3、W 响应式与200%缩放 |
| 22 | 调试打开仍能输入并保持Markdown布局 | PASS | C2／C3、W 调试展开期间发送 |
| 23 | 减少动态效果下弹层／侧栏正常 | PASS | C3、W |

尺寸附件记录：

| 视口宽度 | scrollHeight | clientHeight | scrollTop |
| --- | --- | --- | --- |
| 1440 | 698 | 698 | 0 |
| 1280 | 698 | 698 | 0 |
| 840 | 704 | 704 | 0 |
| 390 | 704 | 704 | 0 |

## 关键截图

- [首页 1440px](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/compact-workbench-短回复没有假滚动，正文与操作栏紧邻，四种视口可操作/首页-1440.png)
- [首页 390px](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/compact-workbench-短回复没有假滚动，正文与操作栏紧邻，四种视口可操作/首页-390.png)
- [文本／视觉](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/compact-workbench-统一输入框：居中、自适应高度、中文输入法、四种文本操作和页面工具栏/文本视觉.png)
- [向量](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/compact-workbench-统一输入框：居中、自适应高度、中文输入法、四种文本操作和页面工具栏/向量.png)
- [模型配置](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/compact-workbench-统一输入框：居中、自适应高度、中文输入法、四种文本操作和页面工具栏/模型配置.png)
- [调试与 Markdown](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/compact-workbench-Markdown-格式和安全边界，长短双列及调试布局/调试与Markdown.png)
- [登录](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/login--AUTH-01-AUTH-09-UI-02-中文登录、验证码刷新、密码显隐与真实退出/登录页.png)

## 未解决事项及失败记录

1. 最终 E2E 的 B 分支取消请求返回 HTTP 500，A 返回 HTTP 200。B 最终为 succeeded 而非 cancelled，原断言正确报 FAIL。
   - B：POST /api/runs/960d37b3-3ee8-40d2-8ca0-36b9f1ea7d15/cancel → 500。
   - A：POST /api/runs/dd1c67b5-3c09-4517-9089-733d521e8a0b/cancel → 200。
   - [脱敏 Trace](/Users/ahs/project/Agents/AI-Studio/studio/output/playwright/2026-09-12T08-41-35-839Z/artifacts/workbench--CHAT-05-CHAT-06-DEBUG-04-双流一侧失败仍保留另一侧结果和独立重试/trace.zip)。
   - 服务端具体异常原因尚未定位。本轮按前端范围交付，没有修改后端取消流程，也没有放宽断言或连续重跑掩盖失败。
2. 08:35 的回归曾出现 Worker 排队延迟：一条记录创建于 08:36:37 UTC，08:37:25 UTC 才开始执行，最终成功。原因尚未定位；随后独立回归的长对话与流式测试通过。
3. 原 V1 的其他待办继续以 KNOWN-ISSUES.md 为准，本轮不宣称整个产品已验收或真实厂商已联调。

首轮 CSS 指令缺分号、Tooltip Escape 回焦重新打开、输入宽度监听循环以及 Markdown white-space 继承冲突均已修复。早期失败报告保留在各自时间戳目录，未删除。
