# 提示词模板与账户设置实际交付报告

日期：2026-09-12。基于既有项目增量修改，未替换技术栈，未删除向量后端或历史数据。当前可访问 http://127.0.0.1:5173/ ，前端与 API 就绪检查均为 HTTP 200，独立 Worker 已启动。

## 交付内容与修改文件

| 模块 | 主要文件 | 实际变化 |
| --- | --- | --- |
| 统一布局 | `apps/web/src/WorkbenchTopbar.tsx`、`ChatTopbar.tsx`、`main.tsx`、`Sidebar.tsx`、`styles.css` | 实验页面共用紧凑工具栏；模式、资产、调试、保存实验及账户入口集中展示；不恢复重复大标题。 |
| 输入与双模型 | `FloatingComposer.tsx`、`DualConversation.tsx`、`workbench.tsx` | 输入框最大 830px、最小 56px、圆角 24px、正文 14px，textarea 最大 144px；手机保留 40px 点击热区；A/B 独立滚动和底部跟随。 |
| 模板页面 | `PromptTemplates.tsx`、`PromptTemplateEditorDialog.tsx`、`PromptTemplatePickerDialog.tsx`、`prompt-types.ts`、`prompts.css` | 真实列表、搜索筛选排序分页、卡片、编辑、复制、软删除、版本查看复制、变量填写预览和插入确认。 |
| 模板接入 | `workbench.tsx`、`DebugPanel.tsx`、`ParameterControls.tsx` | 对话、文本／视觉、图像生成／编辑、视频、TTS、A/B 系统提示词统一选择器；已有输入不静默覆盖，不自动发送。 |
| 模板后端 | `apps/api/prompt-templates.ts`、`service.ts`、`server.ts`、`packages/contracts/prompts.ts`、`packages/contracts/index.ts` | workspace 权限、expectedVersion 冲突检测、版本追加、变量纯文本替换、运行与实验快照冻结；A/B 系统模板来源显式传递。 |
| 账户 | `apps/web/src/UserMenu.tsx`、`settings.css`、`api.ts`、`apps/api/me.ts`、`auth.ts` | 头像 Popover、资料弹窗、名称修改、真实头像上传与移除、密码轮换、退出及缓存清理；修复无请求体 DELETE 的 JSON Content-Type 导致 400。 |
| 数据与存储 | `packages/database/schema.ts`、`prompt-schema.ts`、`migrations/0007_odd_sentry.sql` 及迁移元数据、`packages/domain/storage.ts` | 新模板表、兼容用户字段，复用原资产表和 StorageService，新增头像类别与路径。 |
| 功能开关与公共组件 | `features.ts`、`records.tsx`、`apps/web/vite.config.ts`、`.env.example`、`packages/ui/index.tsx`、`package.json`、`pnpm-lock.yaml` | 隐藏向量普通入口；Radix Dialog 固定 1.1.15，提供模态焦点锁定、ESC 和背景滚动约束。 |
| 验证与文档 | `tests/unit/account.test.ts`、`prompts.test.ts`、`prompt-ui.test.ts`、`web-api.test.ts`，`tests/integration/account.test.ts`、`prompts.test.ts`，`tests/e2e/prompts-account.spec.ts` 及现有 E2E，`README.md`、相关 docs | 增量测试保留原业务断言；记录真实通过、失败及安全边界。 |

Markdown 继续复用既有 `MarkdownMessage.tsx` 的 react-markdown 安全链路：不执行原始 HTML、不启用 rehype-raw、不使用 dangerouslySetInnerHTML，安全链接协议白名单及外链保护，远程图片不自动加载。数据库与导出保留原始文本。

## 数据库与 API

迁移 0007 已先在私密配置指定的授权测试库验证，再应用到独立开发库；没有生产迁移。实际库名不进入仓库。

- 新增 `prompt_templates` 和 `prompt_template_versions`，保留 workspace、创建者、软删除和不可覆盖版本；模板 ID＋版本唯一。
- `users` 新增 `display_name`、`avatar_asset_id`、`profile_session_id`、`password_changed_at`、`updated_at`，旧用户允许空名称／头像并使用界面回退。
- 原运行 snapshot JSON 保存模板 ID、版本、变量、最终内容；系统模板按 A/B 独立冻结。
- 新增 `GET/POST /api/prompt-templates`、`GET/PATCH/DELETE /api/prompt-templates/:id`、`GET /api/prompt-templates/:id/versions`。
- 新增 `GET /api/me`、`PATCH /api/me/profile`、`POST/GET/DELETE /api/me/avatar`、`POST /api/me/password`；退出复用 `POST /api/auth/logout`。

完整字段、查询参数、权限和启动方式见 [增量交接说明](PROMPTS-ACCOUNT.md)。

## 头像与向量边界

头像实际使用私有 `studio` 桶，Key 规则为：

```text
{environment}/accounts/{userId}/sessions/{profileSessionId}/{YYYY}/{MM}/{DD}/avatars/{assetId}.webp
```

使用固定资料业务会话、内部用户 ID、创建记录时的上海日期分区；数据库时间戳 UTC。服务端验证实际类型和 5MB 上限，sharp 转为 256×256 WebP 并去除元数据。对象核验成功才切换头像引用，读取走同源鉴权代理。普通资产原有路径不变。

删除头像只解除资料引用，旧对象仍为私有受控资产，不宣称物理删除。本轮测试仅删除明确创建的测试对象；遗留测试模板已软删除，版本保留，没有清桶或清库。

`VITE_ENABLE_VECTOR=false` 默认隐藏菜单和普通向量路由；旧历史可查看、导出，重试／重放禁用并提示当前版本未开放。后端、模型能力及历史数据保留。

## 实际验证结果

| 命令／验证 | 最终实际结果 | 证据 |
| --- | --- | --- |
| `pnpm lint` | PASS | 最后执行退出码 0 |
| `pnpm typecheck` | PASS | 最后执行退出码 0 |
| `pnpm test:unit` | PASS，104/104，8 文件 | [Vitest JSON](../output/vitest/results.json) |
| `pnpm test:integration` | PASS，73/73，4 文件 | [完整接口 JSON](../output/integration/2026-09-12T09-46-08-370Z/results.json) |
| 系统模板分支修复专项 | PASS，3/3；与完整集成存在重叠，不累加为独立用例数 | [专项 JSON](../output/integration/prompt-branches-final/results.json) |
| `pnpm test:e2e` | **FAIL：19 PASS／1 FAIL／0 跳过** | [最终 JSON](../output/playwright/2026-09-12T09-56-36-446Z/results.json)、[HTML 报告](../output/playwright/2026-09-12T09-56-36-446Z/html/index.html) |
| `pnpm build` | PASS | 最后执行退出码 0，前端与 API／Worker 构建成功 |
| 真实收费厂商 API | NOT RUN | 未取得本轮调用授权；本轮使用明确标识的 Mock 模型，不将其当作真实厂商联调 |

完整接口使用真实授权 MySQL／Redis／MinIO。新增五条浏览器场景全部通过：模板 CRUD／版本／软删除、变量及非空插入保护、账户弹窗和四种视口、向量隐藏与输入尺寸、独立测试账户真实资料／头像／密码／退出返回隔离。密码操作使用不录制秘密的独立测试上下文。

最终失败为既有“双模型、调试内嵌分栏与运行恢复”场景：双模型完成及调试／草稿断言已通过，刷新后 `GET /api/conversations` 返回 HTTP 500，历史列表无法找到刚完成的对话。Trace 已确认接口错误，底层原因尚未定位，没有删除断言、跳过用例或重复重跑掩盖失败。

[失败 Trace](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/workbench--CHAT-03-CHAT-07-95842-UG-03-UI-03-双模型、调试内嵌分栏与运行恢复/trace.zip)

本轮早期模板删除测试曾因空请求体 JSON 头导致 400，已修正并新增单测，最终模板删除 E2E 通过。前轮取消接口 500 在本轮未复现，但未定位根因，不宣称已修复。

## 关键截图

- [首页 1440px](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/compact-workbench-短回复没有假滚动，正文与操作栏紧邻，四种视口可操作/首页-1440.png)
- [文本／视觉](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/compact-workbench-统一输入框：居中、自适应高度、中文输入法、文本操作及隐藏向量和页面工具栏/文本视觉.png)
- [模板卡片](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/prompts-account--PROMPT-UI-01-真实模板新建、搜索、变量、版本与软删除/提示词模板卡片.png)
- [个人资料与头像](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/prompts-account--ACCOUNT-UI-02-独立账号真实修改资料、头像、密码与退出返回隔离/个人资料与头像.png)
- [手机端设置](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/prompts-account--ACCOUNT-UI-01-用户菜单、设置焦点锁、密码字段与响应式/用户设置-390.png)
- [调试与 Markdown](../output/playwright/2026-09-12T09-56-36-446Z/artifacts/compact-workbench-Markdown-格式和安全边界，长短双列及调试布局/调试与Markdown.png)

## 尚未解决与风险

1. 历史列表间歇 HTTP 500 阻断全量 E2E 通过；旧取消接口 500 根因同样未排除。Worker 完成与取消的竞态窗口仍待专项修复。
2. 同账号跨页面同时上传／删除头像尚无预期版本或条件更新，先发起后完成的上传可能覆盖较新操作；单次失败保留旧头像已验证。
3. 模板历史版本列表暂未分页，尚无专用版本容量配额／写入限流；不得通过自动删除历史版本解决。
4. 旧头像保留与批量回收需单独受审计策略，不在本轮擅自清理。生产 HTTPS、专用 MinIO 最小权限凭据及真实收费厂商验证仍受原授权边界限制。

详见 [安全复核](ACCOUNT-PROMPTS-SECURITY.md) 与 [既有 V1 未完成事项](KNOWN-ISSUES.md)。本次没有推送 Git、创建 PR、发布公网或替代完整 V1 验收。
