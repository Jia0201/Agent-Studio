# 官方 Agent Service 接入与热发布（2026-09-28）

## 实现边界

这是实际服务接入，不是依赖升级。锁定 `agentscope==2.0.8`，通过官方
`agentscope.app.create_app` 创建服务，并进入 `app.state.chat_service.run`。
旧独立 `agentscope-runtime` 未引入。现有 Fastify、MySQL、BullMQ、Redis、MinIO
以及租户、空间、个人资源、API Key 体系保留。

`apps/agent-runtime` 是平台适配项目目录，不是自称官方的第三方包。
`official_service.py` 的平台代码实现官方 Storage、MessageBus、Workspace、Credential
与 custom Agent 扩展点；推理循环由官方 Agent/ChatService 执行。平台控制层继续负责
可靠准入、心跳、epoch、授权资源和应用级顺序/并行/主从编排，不再另行执行
`reply_stream` 作为生产路径。`factory.build_agent` 仅供构造/单测，不是备用执行器。

正式路径：页面调试 / 智能体验 / 测试批次 / API Key 流式入口 →
MySQL Run + Outbox → BullMQ → 内部授权接收器 → 官方 ChatService →
官方 Agent/模型/Toolkit → 持久事件 ACK / 框架状态 → SSE / React。
模型操场与外部 Agent 转发保留独立业务定位。官方服务失败不会直连模型兜底。

### 多团队与安全

- 每个应用有独立不可变配置，支持 single、sequential、parallel、supervisor；不使用服务级全局团队。
- 每次成员执行有新的实例 ID。相同工具原始 ID 按成员实例命名，重复委派不会混成一次调用。
- 会话、授权身份、应用配置和 checkpoint 来自当前 Run 授权，不信任 `X-User-ID`。
- 官方 HTTP 演示入口全部拒绝，仅开放平台内部、带运行授权的接收器。
- 官方默认 Shell、文件、动态团队、调度工具关闭；模型 SDK 隐式重试和重定向关闭。
- Redis 消息总线按测试/运行环境前缀隔离。配置不写入另一套官方默认文件数据库。
- 脚本 Skill 仍只能通过已审批的独立沙箱桥执行，不降级到宿主机。本轮未启动 Docker/gVisor 验证。

## 配置编辑、文件与版本

编排页新增 JSON 配置查看、文件导入、校验、导出，与成员表单使用同一份草稿合同。
JSON 导入只修改未保存的表单；必须显式保存与发布，不执行脚本或 HTML。

MySQL 是唯一配置来源。创建/保存草稿和发布时生成文件：

```text
data/agent-configurations/<tenant>/<workspace>/<application>/
  draft/r<revision>/
  versions/<applicationVersionId>/
    team.json
    member-<key>.json
    manifest.json
```

每个目录有团队、成员与指纹文件。目录/文件使用受限权限，路径和符号链接经过校验。
文件包含凭据引用，不包含解密后的 API Key。运行数据已被 Git 忽略。
旧未确认租户的数据使用明确的 `unassigned` 目录，不归属给首个登录者。
手动改文件不会影响运行；通过页面导入、校验、保存和发布才生效。
文件是可重建镜像：事务提交失败可能留下未引用文件，但绝不能反向当成有效数据库版本。

发布顺序：冻结草稿 → 生成/回读校验文件 → 官方服务构造验证 → 发布记录 → CAS 切换指针。
文件失败、加载失败或版本冲突不切换指针。加载回执明确记录框架版本、官方入口、
构造成员数和 `modelCallPerformed=false`，不冒充模型可用性或工具健康验证。

不需要本轮新增 Nacos。配置通知写入现有 Outbox 并由 Redis 发布；每次创建新轮次都读取
MySQL 发布指针，因此通知丢失不影响正确性。单次 Run 永久固定版本，同幂等键重试返回原 Run。
当前运行不打断，原会话下一轮使用最新发布版本。提示词/参数变更保持兼容状态；
成员结构、模型、工具结构变化重建内部状态。聊天记录仍按历史 Run 展示。
存在活动运行或未知/提交中的工具操作时，禁止跨版本重放。回滚同样只影响后续轮次。

## 图标与排查页面

- 单 Agent 名称和图标跟随成员；团队独立设置总体名称/图标，各成员保留自己的头像。
- 草稿图标用于编辑/应用列表；广场、详情、新版对话使用冻结发布配置。
- 历史聊天使用当时 Run 的成员头像/名称，旧版本没采集图标则保留回退图形。
- P08 使用运行摘要、调用实例树、同一时间轴耗时条和右侧概览/输入输出。
- 展示真实 Agent / 模型 / 工具节点，依赖边与父调用分开；未采集字段明确显示“未采集”。
- 流式分片按成员、reply、模型轮次组合为可折叠回复；SSE 重连去重。
- 保留高级原始日志、成员/调用类型/状态筛选、Run 选择、调用上下文定位、复制和脱敏 JSON 导出。
- 框架事件时间归一到 UTC，不用数据库 ACK 延迟伪造调用耗时。

## 启动、迁移和切换

本地进程使用已有远程测试 MySQL/Redis/MinIO，不启动本地数据库，不做 Docker/公网部署。
秘密继续由已有私有 `.env.test` 注入；不要将连接串或口令复制到本文或 Git。
远程/明文测试确认变量必须沿用已审核测试库名，由本地启动环境提供。

```bash
cd /Users/ahs/project/Agents/AI-Studio/studio
pnpm exec tsx scripts/agent-service-migrate.ts              # 预览
pnpm exec tsx scripts/agent-service-migrate.ts --apply      # 仅允许已审查的 0021
pnpm exec tsx scripts/cli.ts dev-test --test --official-service-cutover --cutover-application=<已核对的应用UUID>
```

0021 仅允许配置通知的 `agent_outbox.run_id` 为空，不删除数据。脚本校验历史迁移指纹，
拒绝夹带其他未审查迁移；先备份 Outbox 建表语句和数据。
本轮备份：`data/backups/official-service-1790522710144/agent-outbox.json`。

切换前停止接收旧进程的新请求并等待运行排空，关闭旧本地进程。上述显式切换选项先启动
官方服务，再按原冻结版本重新验证显式指定应用的当前发布记录；可重复传入 `--cutover-application=...`，不批量改动共享测试库的其他应用。跨构建创建新发布身份，不修改历史发布记录。
CAS 切换完成后才启动 API/Worker/Web，不重放历史任务。加载失败的应用保留原指针并报告 blocked，
不能当作已迁移成功。普通后续启动可省略 `--official-service-cutover`。

回退业务版本使用页面“回滚到上一发布”：官方构造通过后 CAS 切换，当前 Run 不变。
回退服务代码也必须先排空任务，再显式验证配置和迁移兼容性；不能双 Worker 重放相同运行。
数据库 0021 无需回滚为非空，因为配置通知行可能已存在；保留数据及历史证据。

## 验收分级

| 类别 | 证据与范围 |
| --- | --- |
| Python 官方服务单测 | 49 项通过；真实官方类，受控 HTTP transport / 内存 bus；不是远程部署 |
| TypeScript | lint、typecheck、352 项单元测试和 build 通过 |
| 接口合同 | 90 项通过；合同夹具不等于真实执行 |
| 受控正式链路 | `tests/integration/agent-production-path.test.ts`：真实官方服务独立进程、真实 BullMQ、远程测试存储、本地受控模型/MCP |
| 控制面数据库 | `agent-executions.test.ts`：实际 MySQL、SSE、epoch、未知工具和幂等；发布加载回执为明确标注的合同夹具 |
| 页面 | P08 1440/390px、折叠输出、JSON/表单同源通过；UI 数据夹具与真实 AT-03 浏览器链路分别记账 |
| Live 厂商 | NOT RUN，未授权消耗真实模型费用 |
| Docker / 公网部署 | NOT RUN，遵循本轮本地进程要求 |

正式链路报告写入 `output/agent-core/official-service-<本轮ID>.json`，逐 Run 保留
官方入口、框架版本、成员实例、调用 ID、工具结果和原始事件；测试运行报告另存 Vitest JSON。
P08 截图为 `output/playwright/studio-ui-20260927/p08-official-{desktop,mobile}.png`。

前次回归曾因远程连接超时失败，失败记录保留，不计为通过；以最终独立报告为准。
本轮不是“全部功能/部署验收已完成”：未执行的 Live、Docker、全站浏览器回归仍不得标 PASS。
Linux 沙箱安全验收和超过现有 256KB 上限的大 checkpoint 存储不在本轮验证结果之内。

### 本次最终结果与本地状态

- 正式链路 8 个用例分批全部通过，不声称一次全套无失败。
  `official-service-complete-vitest.json` 中前 6 项通过，后 2 项受 90 秒测试上限及前序未结束任务影响失败；失败报告保留。
  将三个协作模式的总时限调整为 240 秒后，`official-service-multi-final-vitest.json` 中 AT-04 和拒绝非法配置 2 项独立通过（未改变业务断言）。
- 12 项数据库/控制面用例全部通过：`official-control-plane-final-vitest.json`。包含跨构建重新加载发布身份、原 Run 不变、旧 epoch 写入拒绝、未知操作不重试和 SSE 补读。
- 真实事件证据：`official-service-ce8d554b-fb77-4e52-8025-2cf9cfc9cb4f.json` 与 `official-service-955f9fc5-3793-42ed-bc60-5ec6c709070e.json`。
- 小智应用 `02911f40-c27c-4dab-8c95-5537e0426504` 已在排空旧环境运行后切换；原冻结 v2 重新加载到官方服务，指针修订为 2。模型调用 0 次，历史任务重放 0 次。
- 此旧 v2 冻结快照没有图标字段，因此仍显示回退图形。当前草稿 d6 未被擅自发布；用户再次点击“发布智能体”后，会把草稿图标纳入新不可变版本并更新广场。历史记录不补造图标。
- 本地 Web `http://127.0.0.1:5173/` 返回 200，API `/api/ready` 返回 200，官方服务 `/health/ready` 返回 204。页面已打开，当前需重新登录；未代填验证码或发起 Live 请求。

## 主要代码入口

- `apps/agent-runtime/src/ai_studio_agent_runtime/{official_service,runtime,factory,publication,tool_identity}.py`
- `packages/domain/{agent-release-repository,agent-execution-repository,agent-runtime-resources,agent-state-compatibility,agent-config-files,agent-application-repository}.ts`
- `apps/worker/agent-engine.ts`、`apps/api/agents/studio.ts`
- `packages/contracts/agent/{applications,executions}.ts`、`packages/database/migrations/0021_agent_configuration_notifications.sql`
- `apps/web/src/features/agents/{ConfigurationJson,CallTrace,trace-projection,ReleaseWorkspace,ExecutionEvidence,AgentStudioRoute,useAgentDebug}`
- `apps/web/src/features/studio/{StudioDirectory,MobileHomePage}`
- `scripts/{local-agent-runtime,cutover-agent-service,agent-service-migrate,cli}.ts`

官方依据：[AgentScope 版本](https://pypi.org/project/agentscope/2.0.8/)、
[旧 Runtime 归档/合并公告](https://github.com/agentscope-ai/agentscope-runtime#archive-notice)。
