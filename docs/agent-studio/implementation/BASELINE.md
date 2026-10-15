# Agent Studio WP-00 基线清单

> 历史记录：当前 UI 基准已经切换到 20260927 交接包。本批实现与测试以 [IMPLEMENTATION-20260927.md](IMPLEMENTATION-20260927.md) 为准；下面的旧测试结果不能代替新代码回归。

初次接手日期：2026-09-22。源码基线：`main@ee23538`。下列保护清单保留接手记录；实施状态已在本轮末同步，不能将最初的“尚不存在”当作当前状态，也不表示完整 Agent Studio 已实现。

## 工作区保护

接手时存在 7 个未提交文件，归属为此前“模型实验”菜单/E2E 工作，WP-00 不修改、不重置、不代为提交：

- `apps/web/src/Sidebar.tsx`
- `apps/web/src/main.tsx`
- `apps/web/src/styles.css`
- `tests/e2e/compact-workbench.spec.ts`
- `tests/e2e/prompts-account.spec.ts`
- `tests/e2e/unified-shell.spec.ts`
- `tests/e2e/workbench.spec.ts`

固定设计副本位于 `docs/agent-studio/design-v0.3-20260921/`，共 30 个文件。该副本是后续 worktree/远程任务的施工输入；业务优先级仍为用户后续指令 > `IMPLEMENTATION-CORRECTIONS.md` > 其余设计。

R2 视觉副本位于 `docs/agent-studio/ui-r2-20260922/`，13 文件；共43项SHA-256见 `SOURCE-MANIFEST.md`。共享前端入口本轮由总集成人在保留旧改动后增量接入，详见 OWNERSHIP 的新增授权。

## 已存在

| 能力 | 代码事实 | WP-00结论 |
|---|---|---|
| Web/API/Worker | React 19 + Vite 8、Fastify 5、Node Worker/BullMQ | 保留并增量扩展 |
| 数据 | Drizzle + MySQL，现有 workspace、用户、公共模型、私有连接、模型运行表 | Agent 使用同库新增 `agent_*`，不挤入旧 runs/deployments |
| 队列 | Redis/BullMQ 已有模型 `runs` 路径 | Agent 使用独立 `agent-runs`，MySQL 为授权事实源 |
| 资产 | MinIO 私有桶、artifacts、业务会话与代理读取 | 旧入口只接受媒体；Agent 归档需新增用途合同 |
| 模型合同 | 公共模型版本、deployment 版本、参数三态 | Agent 绑定具体版本，不能动态读取最新个人默认 |
| 模型执行 | Node `packages/model-executor` | 媒体/非Agent操作保留；其 tool call 只返回数据，不是完整 ReAct 往返 |
| 身份 | users/memberships/sessions，资源带 owner | workspace 不代表同空间共享他人凭据或资产 |

## 当前新增实现与未验证范围

| 项目 | 状态 | 说明 |
|---|---|---|
| Agent 首批物理表与迁移 | PASS | 0014/0015已应用至开发及测试库；测试重复迁移通过；后续表与恢复演练仍未完成 |
| Agent 应用控制面 | PASS | Fastify注册、真实MySQL列表/创建/详情/草稿；HTTP9/9，数据库3/3 |
| Agent 执行控制面/Runtime握手/SSE | NOT RUN | 尚未完成可靠运行链路；不能以应用保存通过代替 |
| Agent JSON/Markdown/Skill 归档 | NOT RUN | 现有 allowed MIME 不覆盖 |
| AgentScope 真实模型调用 | BLOCKED | 未获得本轮凭据与预算授权 |
| AgentScope 本地 Mock 最小验证 | PASS | 精确锁2.0.8；Python15项和共享fixture本轮复跑通过 |
| 本地平台 readiness | PASS | 总集成人重启localhost:3000 API且ready；不等于Agent执行可用 |
| Docker/发布/恢复 | NOT RUN | 后续 WP-11/12 |

## 本轮测试证据

- 最终 Node unit 143项（包含6项React测试）、contract59项、lint、typecheck、build：PASS；应用 HTTP 9项包含在contract中。
- 真实 MySQL 应用集成3/3：随机独立workspace/user，覆盖并发幂等、CAS、权限、重启持久化、游标；仅清理本次测试数据。
- 最终选择执行3个Playwright文件，15/15 PASS；覆盖应用草稿、手机多成员及旧模型关键路径，非全部34项E2E。详见 `R2-IMPLEMENTATION-REPORT.md`。
- Dockerfile/服务器Compose片段已编写，包构建与配置解析通过；daemon未启动，镜像构建/部署NOT RUN。

## 安全执行边界

- 数据库增量迁移仅由总集成人在已授权开发/测试环境执行；生产未改。没有真实收费模型、公开部署或客户写工具。
- `.env*`、密钥、带签名 URL、内部地址不进入本合同包。
- Mock、Live、部署结果分开记账；未执行不写 PASS。
