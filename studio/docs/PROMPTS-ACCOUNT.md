# 提示词模板与账户设置增量交接

更新日期：2026-09-12。本文记录本轮实现、启动和数据边界，不代替最终验收报告；测试结果以主任务汇总的实际输出为准。

## 启动与迁移

技术栈保持 React／Vite、Fastify、Drizzle／MySQL、Redis／BullMQ、MinIO 和 SSE。继续使用已有远程开发与测试服务，不安装 Docker、本地 MySQL、Redis 或 MinIO。

迁移 `0007` 已在私密配置指定的授权测试库和独立开发库应用。新增模板表及用户兼容字段，不删除旧表、旧用户、向量运行或既有资产；没有执行生产迁移。实际库名不进入仓库。新环境按正常迁移流程启动，不要手动重复执行单段 SQL：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project/studio
pnpm install --frozen-lockfile
pnpm env:check
pnpm db:migrate
pnpm dev
```

本机访问 `http://127.0.0.1:5173`。`.env.local` 和 `.env.test` 保持私密，不用示例覆盖，不将密码或存储密钥粘贴到文档。测试库单独执行 `pnpm exec tsx scripts/cli.ts migrate --test`；测试站点使用 `pnpm test:stack`，不能把开发与测试账号混用。

### 数据变更

- `prompt_templates`：workspace、创建者、名称／描述／内容、分类、场景、变量、标签、当前版本、创建／更新时间、软删除时间。建立 workspace＋删除状态／分类／更新时间及创建者索引。
- `prompt_template_versions`：完整版本内容、分类／标签／变量／场景、创建者和时间；`template_id + version` 唯一。
- `users`：新增 `display_name`、`avatar_asset_id`、`profile_session_id`、`password_changed_at`、`updated_at`。旧用户名称和头像允许为空，界面以手机号后四位和文字头像兼容。
- `business_sessions.kind` 支持持久的 `profile` 资料业务会话；头像继续复用 `artifacts`，不新增重复职责的资产表。
- 模板运行来源放入已有 `runs.snapshot` JSON，不改写历史原文或用量结构。

MySQL DDL 可能隐式提交。若迁移中断，先核对迁移日志与实际表／索引，再补缺失项；不得清库重建。部署生产前仍需备份、确认和单独验证，不把本轮开发／测试迁移当成生产授权。

## 提示词模板

菜单第二项为“提示词模板”，入口 `/prompts`，兼容现有导航。列表支持搜索、分类、适用场景、排序和游标分页；模板可新建、查看、编辑、复制、软删除，版本可查看和复制。删除只影响当前列表，不删除历史版本或运行快照。

模板变量只识别 `{{variableName}}`，变量名为 `[a-zA-Z_][a-zA-Z0-9_]*`。每项可设置显示名称、说明、必填及默认值；替换为纯文本，不执行 JavaScript、不递归解释变量值、不使用 `eval`。模板内容按 UTF-8 限制为 50KB，名称最多 120 字符、描述最多 500 字符。不要在模板中保存 API Key、密码等敏感信息。

### 输入接入位置

- 对话、文本／视觉：悬浮输入框左侧“+”菜单中的“提示词模板”。
- 图像生成、图像编辑、视频生成、TTS：自然语言提示词／文本字段的模板入口，保留各自专用参数布局。
- 调试面板：A、B 各自系统提示词的“选择模板”。
- ASR 文件上传和纯参数控件不机械接入模板。

含变量的模板先填写变量、查看渲染预览；已有输入不静默覆盖，提供光标插入或替换，系统提示词提供追加或替换。插入后允许继续编辑，不自动发送。输入模板和 A／B 系统模板分开记录。

提交协议使用 `promptTemplate: {templateId, templateVersion, variables}`；系统模板使用 `variants[].systemPromptTemplate`。后端核对当前 workspace、模板版本、适用场景及必填变量，冻结 `promptTemplateId`、`promptTemplateVersion`、`promptTemplateVariables`、`renderedPrompt`；系统来源保存在 `systemPromptTemplate` 对象。`renderedPrompt` 保留用户插入后继续编辑的实际最终输入。模板后续更改或删除不修改已保存运行和实验快照。

| API | 用途 |
| --- | --- |
| `GET /api/prompt-templates` | `search/category/operation/cursor/limit/sort`；返回 `items/nextCursor`，排序值 `updated/created/name` |
| `POST /api/prompt-templates` | 新建模板和第 1 版；复制模板也使用新建接口 |
| `GET /api/prompt-templates/:id` | 当前详情、`usageCount` 和 `canEdit` |
| `PATCH /api/prompt-templates/:id` | 传 `expectedVersion`，行锁检测冲突，保存新版本 |
| `DELETE /api/prompt-templates/:id` | 软删除，不影响运行历史 |
| `GET /api/prompt-templates/:id/versions` | 查看历史版本；软删除后仍保留版本 |

同 workspace 成员可查看，创建者或管理员可修改／删除；跨 workspace 返回 404。`usageCount` 按引用模板的运行记录计数，A／B 各自的运行分别计算，不是收费次数或 Token 用量。

预览复用安全 Markdown 链路：禁止原始 HTML 执行，安全链接协议白名单，外链 `noopener noreferrer`，不直接加载模型返回的任意远程图片。数据库仍保留原始文本。

## 用户入口、资料与安全

顶部头像和侧边栏用户入口共用账户菜单，先显示 Popover，再进入“个人设置”或“修改密码”。资料中手机号只读，角色和工作空间仅展示，不提供尚未实现的租户、账单或邮箱设置。

| API | 用途 |
| --- | --- |
| `GET /api/me` | 当前资料、私有头像代理地址、角色、workspace |
| `PATCH /api/me/profile` | 修改显示名称 |
| `POST /api/me/avatar` | 上传、处理和替换头像 |
| `GET /api/me/avatar` | 逐次鉴权读取当前用户头像 |
| `DELETE /api/me/avatar` | 移除当前资料引用、恢复文字头像 |
| `POST /api/me/password` | 验证当前密码、修改密码并轮换会话 |
| `POST /api/auth/logout` | 复用现有退出接口，不另造注销接口 |

头像仅接收真实 PNG、JPEG、WebP，最大 5MB；服务端检测实际类型并与声明核对，使用 sharp 解码、限像素、裁剪为 256×256 WebP，不保留 EXIF 等元数据。上传、对象校验成功后才更新用户引用，失败不会丢失旧头像。

私有 `studio` 桶头像路径为：

```text
{environment}/accounts/{userId}/sessions/{profileSessionId}/{YYYY}/{MM}/{DD}/avatars/{assetId}.webp
```

`profileSessionId` 是用户固定的持久资料业务会话，不是登录 Cookie；`userId`、`assetId` 为内部不可变 ID。头像日期按创建记录时的 Asia/Shanghai 确定；数据库 `storageDate` 仍保存 `YYYY-MM-DD`，时间戳统一 UTC。普通图片、视频等仍使用原有 `YYYY-MM-DD/category` 路径，不能批量改名或搬迁旧对象。读取按数据库保存的 Key，浏览器仅获得同源鉴权代理地址，不持有 MinIO 凭据或永久公开 URL。

更换或移除头像不会自动物理删除旧私有资产：旧对象及元数据受控保留，仍计入相应资产容量。当前没有旧头像自动回滚按钮；需要恢复时先核对归属、ready 状态和对象完整性，再经明确确认恢复引用。不能凭文件名猜测资产，也不能因此清理整个资料前缀。未来保留期限、批量清理与审计策略需另外确认。

修改密码要求当前密码正确、新密码 12–128 字符且不同于当前密码，继续使用 Argon2id；接口按账号限流。成功撤销旧登录会话并创建新当前会话、轮换 Cookie，其他设备需重新登录。密码、哈希、请求体不进入普通日志。退出接口失败必须保留错误反馈，不能伪装退出成功。

## 暂时隐藏向量

`.env.example` 提供 `VITE_ENABLE_VECTOR=false`。只有显式设置 `true` 才恢复普通向量实验入口；这是 Vite 前端构建开关，变更后需重启开发服务或重新构建。

默认侧栏不显示向量，直接进入旧向量路由转回对话；旧 Embedding／Rerank 历史仍可查看、导出，重新运行／重放入口禁用并提示未开放。向量后端、模型配置能力、数据库记录和旧结果没有删除。该开关是产品入口控制，不替代后端鉴权。

## 验证与未完成边界

新增测试见 `tests/unit/prompts.test.ts`、`tests/integration/prompts.test.ts` 及本轮账户和浏览器测试。先定向验证新增协议和交互，再运行主任务要求的完整回归；不要将历史多轮回归脚本当成每次小改动的必跑项。本文不填写尚未汇总的最终通过数量。

本轮没有执行生产部署、Git 推送、PR、桶全局策略修改、共享数据清理或未经批准的收费厂商 API 调用。真实 MySQL／Redis／MinIO 联调不等于真实厂商模型验收。

上轮双模型“全部停止”出现的取消接口 HTTP 500 根因尚未确定，不能随本轮界面或模板改造标为已修复。另经只读检查发现 Worker 终态与 `cancel_requested` 之间存在竞争窗口；是否修复及回归结果以主任务最终报告为准。已知失败历史仍保留在 `WORKBENCH-COMPACT-REPORT.md` 和 `KNOWN-ISSUES.md`。
