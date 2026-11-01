# Agent 模型、厂商异步任务与提示词模板交付记录

> 状态更新（2026-09-27）：按用户要求撤下独立的“厂商异步任务”功能。入口、弹窗、API 注册、专用 Worker、批处理传输适配器及导入脚本已删除；下文异步任务章节和命令仅为历史记录，不再代表当前产品能力。0018 迁移、表映射和历史快照类型保留，不 DROP 表、不清空数据。AgentScope 后台执行、普通模型调用、图像/视频查单和归档、提示词模板均保留。

日期：2026-09-27。状态：**代码及本地回归完成一批，十家厂商全能力接入未全部完成；没有 Live 或服务器部署 PASS。**

## 1. 两类异步的边界

AgentScope 的 async 模型调用、SSE 和工具循环可以使用普通在线推理 API；不要求厂商提供 Batch。厂商 Batch／Background 是独立的提交、查询、取消与结果任务协议，不能拿它替代 Agent 工具循环。

- AgentScope 保留锁定的 2.0.8，实际构造 Agent 并调用正式执行入口。
- 本批正式 SDK 适配：OpenAI Chat、OpenAI Responses、Anthropic Messages。
- Qwen／DeepSeek／MiMo／Kimi 的已核实 OpenAI Chat 路径使用保留 thinking 内容的 formatter，工具往返第二次请求保留 reasoning_content。
- 原生 Gemini Agent 模型适配未接入；公共 Google 语言模型走原有 OpenAI 兼容路径。不能把原生 Batch 已实现误解为原生 Agent 工具适配已完成。
- Batch 不执行 Skills、MCP 或自动工具循环，提交含 tools 的请求会明确拒绝。
- 模型配置中展示后台／流式及工具支持状态；“已配置”不是账户调用权限或 Live 验证结果。

## 2. 已落地功能

### Agent 和模型请求

- 新增 Responses 流式解析、独立请求体、instructions、max_output_tokens、reasoning.effort、原始 usage；完整 URL 不重复追加。
- Anthropic 原生鉴权和 Messages 请求结构，必须显式配置 max_tokens；不注入猜测的统一输出上限。
- 继续使用固定 IP 的受控传输，禁用未审批跳转、SDK 自动重试；不向返回的任意 URL 转发密钥。
- 公共模型工具能力仍由数据库参数契约定义，不由页面复选框强开。
- 编译冻结适配器、参数方言与凭据指纹；目录升级不修改历史 Run。
- 修复 Agent Run 并发幂等：权限检查已建立 MySQL RR 快照，等待用户锁后普通 SELECT 仍看不到刚提交的运行。改为锁定当前读；并发三次提交返回同一 Run／Session／Outbox。

### 厂商异步任务

已实现 5 个受控适配器：openai-batch、openai-background、anthropic-batch、glm-async、gemini-batch。

- 数据库存储任务、冻结配置、上游 ID、状态、租约 epoch、原始状态及结果资产引用。
- MySQL 待处理状态是持久投递意图，BullMQ 独立 model-tasks 队列；扫描可重新投递未消费任务。
- 同键同请求只创建一次；同键不同请求返回冲突。提交超时／进程崩溃后的不确定任务进入 submit_unknown，禁止重新生成。
- 查单失败保留上游 ID 和错误，不重新提交生成；归档失败仅重试结果下载与入库。
- 取消只在协议支持时提供，申请取消不当作上游已取消。GLM 已提交任务不展示远端取消。
- 私有 JSONL 资产保存逐条结果及原始 usage；账号／空间隔离；撤销空间成员后不再允许查询历史私有任务。
- 旧凭据轮换后不自动用新密钥查旧任务；旧 epoch 不能覆盖接管实例的状态。
- 最大 100 条文字请求，每条最多 16000 字符；Background／GLM 每任务只能一条。结果 HTTP 读取限制 8 MiB，超限明确失败，不伪装完整归档。
- 不兼容的个人参数明确报错，不静默丢弃。

### 提示词资源

- 左侧资源区独立“提示词模板”入口，模型管理不再内嵌提示词 Tab。
- 增加 agent、skill 场景；查询、创建、变量渲染、预览沿用真实提示词 API。
- 接入首页 Agent 草稿系统提示词、成员系统提示词及 Skill 包 SKILL.md；已有内容需要确认替换或追加，插入后恢复输入焦点。
- 不自动保存、不自动调用模型、不执行 Skill 脚本。
- 语言模型聊天输入框不恢复提示词按钮。
- 这里的 Agent／Skills 模板指可复用提示词内容，不等同于完整应用版本或可执行 Skill 包导入。

## 3. 全目录覆盖矩阵

以下列出当前种子目录的全部 34 条模型记录，用于审查覆盖，不是前端运行时清单，也不是目标数据库已经升级的证明。生产 API 仍从数据库读取版本化配置。“语言推理适配”仅表示受控协议入口适用，逐型号账户权限未验证。媒体行不新增文字 Batch，原有图像／视频执行路径保留。

| 厂商 | 模型 | AgentScope 范围 | 本批厂商异步配置 | Live |
|---|---|---|---|---|
| Qwen · 百炼 | `qwen3.8-max` | 语言推理适配；工具已配置 | `openai-batch` | 未执行 |
| Qwen · 百炼 | `qwen3.7-plus` | 语言推理适配；工具已配置 | `openai-batch` | 未执行 |
| Qwen · 百炼 | `qwen3.7-flash` | 语言推理适配；工具已配置 | `openai-batch` | 未执行 |
| Qwen · 百炼 | `qwen-image-3.0-pro` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Qwen · 百炼 | `qwen-image-3.0` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Qwen · 百炼 | `wan2.7-t2v` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| DeepSeek | `deepseek-v4-pro` | 语言推理适配；工具已配置 | 未新增（媒体沿用原执行器） | 未执行 |
| DeepSeek | `deepseek-v4-flash` | 语言推理适配；工具待核实 | 未新增（媒体沿用原执行器） | 未执行 |
| GLM · 智谱 | `glm-5.2` | 语言推理适配；工具待核实 | `glm-async` | 未执行 |
| GLM · 智谱 | `glm-image` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| GLM · 智谱 | `cogview-4-250304` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| GLM · 智谱 | `cogvideox-3` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Xiaomi · MiMo | `mimo-v2.5-pro` | 语言推理适配；工具已配置 | 未新增（媒体沿用原执行器） | 未执行 |
| Xiaomi · MiMo | `mimo-v2.5` | 语言推理适配；工具已配置 | 未新增（媒体沿用原执行器） | 未执行 |
| OpenAI | `gpt-6-astra` | 语言推理适配；工具已配置 | `openai-batch`、`openai-background` | 未执行 |
| OpenAI | `gpt-5.6-sol` | 语言推理适配；工具已配置 | `openai-batch`、`openai-background` | 未执行 |
| OpenAI | `gpt-5.6-luna` | 语言推理适配；工具已配置 | `openai-batch`、`openai-background` | 未执行 |
| OpenAI | `gpt-image-2.5-sunburst` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Google · Gemini | `gemini-3.8-flash` | 语言推理适配；工具待核实 | `gemini-batch` | 未执行 |
| Google · Gemini | `gemini-3.5-flash-lite` | 语言推理适配；工具待核实 | 未新增（媒体沿用原执行器） | 未执行 |
| Google · Gemini | `gemini-3.1-flash-image` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Google · Gemini | `gemini-3-pro-image` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Google · Gemini | `veo-3.1-generate-preview` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| Anthropic · Claude | `claude-opus-5` | 语言推理适配；工具已配置 | `anthropic-batch` | 未执行 |
| Anthropic · Claude | `claude-sonnet-5` | 语言推理适配；工具已配置 | `anthropic-batch` | 未执行 |
| Anthropic · Claude | `claude-haiku-4-5-20251001` | 语言推理适配；工具已配置 | `anthropic-batch` | 未执行 |
| Kimi · 月之暗面 | `kimi-k3` | 语言推理适配；工具已配置 | 未新增（媒体沿用原执行器） | 未执行 |
| Kimi · 月之暗面 | `kimi-k2.7-code` | 语言推理适配；工具待核实 | 未新增（媒体沿用原执行器） | 未执行 |
| Kimi · 月之暗面 | `kimi-k2.6` | 语言推理适配；工具已配置 | 未新增（媒体沿用原执行器） | 未执行 |
| MiniMax | `MiniMax-M3` | 语言推理适配；工具待核实 | 未新增（媒体沿用原执行器） | 未执行 |
| MiniMax | `MiniMax-M2.7` | 语言推理适配；工具待核实 | 未新增（媒体沿用原执行器） | 未执行 |
| MiniMax | `image-01` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| MiniMax | `MiniMax-Hailuo-2.3` | 媒体；不接 Agent 语言入口 | 未新增（媒体沿用原执行器） | 未执行 |
| 豆包 · 火山方舟 | `doubao-seed-2-0-lite-260428` | 语言推理适配；工具待核实 | 未新增（媒体沿用原执行器） | 未执行 |

当前初始化为 11 个精确型号建立 14 项异步配置，按公共模型版本追加；重复执行不覆盖原有启停状态。

### 尚未完成的厂商或路径

- DeepSeek、Kimi、MiniMax：本轮没有获得可直接落地到当前已收录型号的官方文字 Batch 契约，不把“未核实”标成“厂商一定不支持”。
- Xiaomi：已查到 Batch 资料，但专用地域 Base URL 和文档型号与现有 MiMo v2.5 清单不一致；没有擅自升级用户模型或猜测地址。
- 豆包：离线任务涉及 AK/SK 签名、TOS 和控制面任务 API，不是现有 Bearer API Key 加一个 URL。尚未实现此控制面适配。
- Gemini：仅内联文字 Batch；文件输入／文件结果尚未实现，文件结果返回明确错误，不下载任意来源。
- Qwen：本批 Batch 配置是北京公共兼容入口。业务空间专属域名与它不同源时不向旧公共域名转发密钥，因此该连接不会出现于任务下拉框。专属域名 Batch 尚未核实。
- GLM、Google、MiniMax、豆包及矩阵列出的其他工具待核实型号：未开放 Agent 工具执行。基础语言调用不自动代表完整工具能力。
- 自定义厂商的离线任务配置界面尚未开放；不允许仅凭用户勾选或任意 URL 进入批任务执行路径。

## 4. 数据库、API 与部署边界

新增 Drizzle 迁移：`packages/database/migrations/0018_model_async_tasks.sql`。

- `model_task_profiles`：公共模型版本绑定的异步协议配置，唯一约束“模型版本＋修订号”。
- `model_tasks`：用户任务、幂等键、冻结快照、调度状态、epoch、结果及错误；唯一约束“空间＋用户＋幂等键”。
- 不删旧表，不重建数据库，不复制凭据。模板场景存于现有 JSON 字段，无单独迁移。

新增 API（均使用现有登录和当前空间）：

- GET /api/model-tasks/catalog：已发布公共异步配置概览，不含用户凭据。
- GET /api/model-tasks/options：当前账户可执行的模型／异步配置。
- GET /api/model-tasks：当前账户任务。
- POST /api/model-tasks：收费确认后创建持久任务，202 不是生成成功。
- POST /api/model-tasks/:id/cancel：申请取消。
- POST /api/model-tasks/:id/retry-archive：只重试归档。
- GET /api/agent-model-options：扩展后台、流式、工具支持信息。

### 已执行与未执行

- 已执行：在独立 Docker MySQL 8.4 的 studio_async_test 中运行全部 Drizzle 迁移、公共目录种子和本批任务配置种子；没有使用开发／服务器私密数据库执行这些测试。
- 未执行：现有开发数据库升级、服务器测试库升级、现有用户公共模型版本迁移。
- 本地 5173 的前端可热更新，但原 API／Worker 未重启到新代码；不能仅刷新浏览器就视为新后端部署完成。
- 原备份命令不覆盖新版全部表，已存在 fail-closed 保护。先按 [BACKUP-SAFETY.md](BACKUP-SAFETY.md) 完成全库／私有对象备份与恢复核验，不要绕过保护迁移有数据的库。
- 没有提交环境秘密、推送 Git 或部署公网。

### 审核完成后的升级顺序（不是本轮已执行结果）

在已备份的目标开发／测试库上，显式指定私密环境文件。服务器配置文件仍由原配置脚本产生，不修改源码：

```sh
# 目标必须是已确认的测试环境；远程测试保护按现有规则显式确认，不绕过。
AI_STUDIO_ENV_FILE=.env.server-test pnpm exec tsx scripts/cli.ts migrate --test
AI_STUDIO_ENV_FILE=.env.server-test pnpm exec tsx scripts/cli.ts catalog-seed --test
AI_STUDIO_ENV_FILE=.env.server-test pnpm exec tsx scripts/model-task-profiles.ts --test
# 审阅预览，再追加受控任务配置（不触发收费调用）
AI_STUDIO_ENV_FILE=.env.server-test pnpm exec tsx scripts/model-task-profiles.ts --test --apply
AI_STUDIO_ENV_FILE=.env.server-test pnpm exec tsx scripts/cli.ts catalog-upgrade-preview --test
# 审阅旧参数兼容性和影响范围后，才运行 catalog-upgrade-apply --test
```

已有公共模型需要显式版本更新才能取得新增工具定义；保留原连接、凭据、合法个人参数和历史快照。升级记录按原 catalog-upgrade-rollback 命令回退绑定。Batch 快照继续引用提交时配置。

随后同步 Python 锁文件依赖、重新构建并重启 API、Worker、Agent Runtime。回退时先停新任务调度；保留新表及任务记录，不运行 DROP TABLE，不把结果未知的任务导出后重新提交。

## 5. 实际测试证据

| 命令／检查 | 结果 | 证据边界 |
|---|---|---|
| pnpm lint | PASS | 静态检查 |
| pnpm typecheck | PASS | TypeScript |
| pnpm exec vitest run tests/unit tests/contract apps/web/src | 42 文件、366 PASS | 单元／本地合同，不是 Live |
| AI_STUDIO_ENV_FILE=.env.async-check pnpm exec vitest run --config tests/integration/vitest.config.ts tests/integration/model-tasks.test.ts tests/integration/agent-executions.test.ts | 15 PASS | 真实隔离 MySQL；模型和存储故障为受控夹具 |
| cd apps/agent-runtime && .venv/bin/python -m pytest -q | 47 PASS，1 依赖弃用警告 | 正式 AgentScope／SDK＋受控 HTTP，不是 Live |
| pnpm exec playwright test --config tests/ui/studio.playwright.config.ts | 23 PASS | UI＋拦截接口夹具，非真实厂商／数据库全链路 |
| pnpm build | PASS | 前端及 API／Worker 构建，不是部署成功 |
| git diff --check | PASS | 变更格式 |
| 真实 MinIO 本批归档 | NOT RUN | 本地镜像拉取失败；测试的是真实 AssetStore 与 MySQL、受控 StorageService 故障 |
| 真实 Redis／BullMQ 本批完整流转 | NOT RUN | 服务调度代码已接入；本轮只直接驱动任务处理验证状态机 |
| 十家厂商 Live | NOT RUN | 没有本次明确测试预算及完整专用凭据配置，未调用收费接口 |
| 服务器迁移／部署 | NOT RUN | 未执行 |

新增回归覆盖：正式 Agent 工具两轮、思考内容回传、Responses 请求参数及终态、并发幂等、跨账户访问、撤销成员资格、旧 epoch 写回、未知提交不重发、查单失败、归档失败只重试归档、原始 usage、个人参数不静默丢失、模板变量和焦点、移动弹窗确认按钮可达。

UI 截图：`output/playwright/studio-ui-20260927/screenshots/async-tasks-390.png`，内容为受控夹具，不是用户实际厂商结果。

## 6. 本批关键文件

- 前端：AgentSidebar.tsx、routes.ts、main.tsx、configuration.tsx、prompt-types.ts；新增 PromptFieldButton.tsx、ModelExecutionSupport.tsx、ModelTaskDialog.tsx；成员配置、首页草稿、SkillPackageManager 接入。
- 公共契约：packages/contracts/prompts.ts、index.ts、model-tasks.ts、agent/executions.ts 及生成的 Python wire schema。
- 模型及任务：packages/model-executor/index.ts、responses.ts、model-tasks.ts；packages/domain/model-tasks.ts、agent-model-support.ts、agent-execution-repository.ts。
- Agent Runtime：factory.py、execution_contracts.py、pyproject.toml、uv.lock 及三协议／thinking 工具回归。
- 目录：packages/provider-catalog/index.ts、agent-tools.ts、model-tasks.ts。
- API／Worker：apps/api/model-tasks.ts、server.ts、agents/studio.ts；apps/worker/model-task-engine.ts、main.ts。
- 数据：model-task-schema.ts、schema 导出、0018 迁移及元数据。
- 运维：scripts/model-task-profiles.ts、package.json 两个 db:model-tasks 命令。
- 测试：model-tasks 单元与 MySQL 集成、responses-executor 单元、Agent wire／模型支持、studio-shell UI 及 Python 适配器测试。
- 工作区还有此前大批未提交实现；以上仅为本轮增量范围，不将其他修改冒认为本次新增。

## 7. 官方核验依据

- [AgentScope 模型接口](https://doc.agentscope.io/tutorial/task_model.html)
- [OpenAI Batch](https://developers.openai.com/api/docs/guides/batch)、[Background](https://developers.openai.com/api/docs/guides/background)、[工具调用](https://developers.openai.com/api/docs/guides/function-calling)
- [百炼批量推理](https://help.aliyun.com/zh/model-studio/batch-inference)、[Function Calling](https://help.aliyun.com/zh/model-studio/qwen-function-calling)
- [Anthropic 批处理](https://platform.claude.com/docs/en/build-with-claude/batch-processing)、[工具调用](https://platform.claude.com/docs/en/agents-and-tools/tool-use/overview)
- [Gemini Batch](https://ai.google.dev/gemini-api/docs/batch-api)、[批次 API](https://ai.google.dev/api/batch-api)
- [GLM 异步补全](https://docs.bigmodel.cn/api-reference/模型-api/对话补全异步)、[查单](https://docs.bigmodel.cn/api-reference/模型-api/查询异步结果)
- [DeepSeek 工具调用](https://api-docs.deepseek.com/guides/tool_calls/)
- [MiMo 思考回传](https://mimo.mi.com/docs/en-US/usage-guide/passing-back-reasoning_content)、[Batch](https://mimo.mi.com/docs/zh-CN/quick-start/usage-guide/text-generation/batch-api)
- [Kimi 工具调用](https://platform.kimi.com/docs/guide/use-kimi-api-to-complete-tool-calls)
- [MiniMax 文字生成](https://platform.minimax.io/docs/guides/text-generation)
- [方舟 Batch](https://docs.volcengine.com/docs/ark/batch-inference?lang=zh)

文档依据不等同于账户可用性或真实联调通过；新型号、地域、专属域名与模式必须分别核实。
