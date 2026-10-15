# R2 首批实现与 AgentScope 边界报告

日期：2026-09-22。基于当前未提交工作树；未提交、推送、生产迁移或公网部署。

## 可使用范围

本地入口：`http://127.0.0.1:5173/#agent`，需登录。Web、API、Worker已启动；API readiness 的 MySQL、Redis、storage 均为 true，这不证明 Agent 执行链已接通。

- R2 全局导航、应用列表、三列创建向导、编排与成员编辑已替换此前空壳入口。
- 列表、创建、详情和草稿保存使用真实 MySQL，非前端静态列表或 Map 仓储。
- 草稿支持 revision CAS、并发创建幂等、所有权检查、未保存修改确认；刷新、模型实验往返和手机多成员编辑已验证。
- 模型实验原业务保留。其他 Agent 工作区虽已有结构与入口，但真实运行、资源、测试、发布等尚未接线，不能按完整功能验收。

## 主要文件

| 范围 | 文件或目录 | 内容 |
|---|---|---|
| 全局入口 | `apps/web/src/main.tsx`、`AgentSidebar.tsx`、`styles.css` | R2导航、hash恢复、挂载状态保留、手机菜单与固定用户区 |
| Agent前端 | `apps/web/src/features/agents/` | 应用、创建、编排、成员与后续工作区；仅已接通功能可真实操作 |
| HTTP | `apps/api/agents/applications.ts`、`apps/api/server.ts` | 应用API注册、认证和错误映射 |
| 合同/仓储 | `packages/contracts/agent/`、`packages/domain/agent-application*.ts` | 类型合同、MySQL事务、所有权、幂等、CAS |
| 数据库 | `packages/database/agent-schema.ts`、`schema.ts`、`index.ts`、迁移0014/0015及meta | Agent表、创建幂等表、迁移串行锁 |
| 资产与控制面基础 | `packages/domain/agent-asset*.ts`、`agent-control-plane.ts` | 领域边界和本地测试；执行持久化、真实资产接线尚未完成 |
| Python | `apps/agent-runtime/` | AgentScope精确依赖、最小测试、内部合同与服务准入；不是已完成执行服务 |
| 部署 | `deploy/agent-studio/`、Runtime Dockerfile | 受限容器与Compose片段；未构建/部署镜像 |
| 验证 | 新增Agent unit/contract/integration/E2E、`compact-workbench.spec.ts`、Vitest/package/ESLint配置 | 公共测试入口包含6项React测试；忽略第三方venv与不可变设计快照，不排除业务源码 |
| 交接 | `docs/agent-studio/` | 43份源文件哈希、版本化设计副本、合同、工作包和验收矩阵 |

接手前7个脏文件清单见 `BASELINE.md`，原有改动保留，不能将所有工作树变更都算作本轮新增。

## API 与数据

- `GET /api/agent-applications`：所有权范围列表、筛选、分页。
- `POST /api/agent-applications`：`Idempotency-Key`，同键同内容复用应用，不同内容409。
- `GET /api/agent-applications/:id`：应用与草稿、ETag。
- `PATCH /api/agent-applications/:id/draft`：`If-Match` revision，缺失428、冲突409。

0014新增16张Agent表；0015新增 `agent_application_creation_keys`。已在授权开发库和测试库执行至0015，测试库重复迁移通过，生产未改。应用草稿目前已使用真实仓储，但不能因执行相关表已存在就声称执行链可用。

## 本轮修复的问题

1. 原应用页静态空列表未接API：改为真实持久列表/创建/保存。
2. 无页签页面仍使用三行grid，制造大片空白：Shell按是否有页签使用两行或三行。
3. hash跳转丢失application、同应用重开及挂载时序：统一路由同步并保留应用归属。
4. 全局导航绕过未保存确认：注册草稿导航守卫，模型操场往返仍保留上下文。
5. 手机筛选文字竖排、操作裁切、侧栏按钮消失：调整控件组与热区，逐尺寸检查。
6. 手机无法选成员：增加受控成员选择器，分别编辑/保存/刷新保持隔离；成员ID使用已有UUID兼容帮助函数。

## AgentScope 技术决定

执行底座是 `agentscope[service]==2.0.8`，Python3.12；本地源码位置与两个项目Git证据见 `DECISIONS.md`。安装来源为带哈希的PyPI锁包，不冒充本地Git构建。

独立的 `agentscope-runtime` 暂不作为依赖。项目自己的 `ai-studio-agent-runtime` 是服务包装，不是重新实现框架，也不等于上游独立Runtime。

测试实际调用AgentScope2.0的 `Agent`、Toolkit和Skill入口，模型为本地Mock。正式HTTP目前仅 `ExecutionRegistry.admit`，没有调用 `Agent.reply`；WP-04仍未完成。后续须把冻结版本、模型授权、生命周期、事件、资产、记忆及安全检查点接到框架，不允许自研ReAct循环代替。

## 实际验证

| 命令 | 结果 | 证据/范围 |
|---|---|---|
| `pnpm lint` | PASS | 业务源码检查 |
| `pnpm typecheck` | PASS | 当前TypeScript工作树 |
| `TEST_REPORT_FILE=output/vitest/agent-r2-unit-final.json pnpm test:unit` | PASS 143/143 | 包含6项React测试 |
| `TEST_REPORT_FILE=output/vitest/agent-r2-contracts-final.json pnpm test:contract` | PASS 59/59 | 含9项应用HTTP合同 |
| `pnpm exec vitest run --config tests/integration/vitest.config.ts tests/integration/agent-applications.test.ts` | PASS 3/3 | 真实MySQL，并发幂等/CAS/同workspace双owner/仓储重建/分页；仅清理专属测试数据 |
| `STUDIO_E2E_RUN=agent-r2-acceptance-final pnpm exec playwright test tests/e2e/agent-applications.spec.ts tests/e2e/compact-workbench.spec.ts tests/e2e/browser-compatibility.spec.ts` | PASS 15/15 | 127秒，无skip或flaky；选择3文件，非全部34项E2E |
| `pnpm build` | PASS | Vite前端及API/Worker构建 |
| `cd apps/agent-runtime && uv run --frozen pytest -q` | PASS 15/15 | 框架Mock/本地合同；1条Starlette弃用警告 |
| Python共享fixture、包构建、Compose解析 | PASS | 具体命令见Runtime VERIFICATION及部署RUNBOOK；非镜像运行 |

浏览器报告：`output/playwright/agent-r2-acceptance-final/results.json` 与 `html/`。另有既存公共厂商弹窗的Radix DialogDescription警告，不能宣称零控制台警告。

中间失败未隐藏：初轮hash归属/手机布局失败后修复；旧测试将隐藏但保留挂载的页标题计入断言，已改成可见内容判断并验证R2标题尺寸；一次契约测试与浏览器Mock端口冲突导致40项未执行，最终串行重跑59/59通过。对应早期产物保留，不能当作通过证据。

## 页面截图

目录：`output/playwright/agent-r2-20260922/`。

- `applications-1440.png`、`applications-1280.png`、`applications-390.png`
- `create-1440.png`、`create-1280.png`、`create-390.png`
- `member-1440.png`、`member-1280.png`、`member-390.png`
- `member-saved-1440.png`、`member-multi-390.png`

截图来自实际React应用与测试专属数据，不是直接展示离线HTML原型。

## 未完成与下一步

G0全量合同门槛尚未通过；完整范围继续列于 `WP-COVERAGE.md`，不在首个切片处缩减需求。

1. WP-00/03/04：完整内部机器合同、compile不可变版本、outbox/claim/epoch、真实AgentScope执行与终态对账。
2. WP-02/05/06/08：真实资产、Skills/MCP、MySQL/MinIO记忆、检查点及可追溯事件接线。
3. WP-07/09/10：其余R2页面真实API、测试集/版本对比/发布、外部高低码Agent。
4. WP-11/12：Docker镜像启动、部署/恢复/回滚演练、全量旧功能回归。
5. 未进行真实收费模型调用；真实联调缺本轮操作和费用授权。Docker daemon未启动，镜像构建/部署NOT RUN。不能用本地Mock代替这两类证据。
