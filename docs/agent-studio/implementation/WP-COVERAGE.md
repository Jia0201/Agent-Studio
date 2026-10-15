# WP-00～WP-12 全量实施覆盖

**本轮优先任务：[AgentScope底座落地修改令](AGENTSCOPE-CORE-CORRECTION.md) R0～R5。** 不取消下面工作包；改为WP-03/04/02/05/06/08/07共同交付正式链路，不能各包只有局部Mock却缺总接线。AT-01～08是新增底座验收，不将下面历史PASS自动计入。

复核日期：2026-09-22。范围以版本化建设包和 R2 设计包为准。此矩阵保留全部建设范围；应用列表和创建仅为首个接通切片，不能代替 G2/G3/G4。

| 工作包 | 已有证据 | 仍需交付 | 当前验收 |
|---|---|---|---|
| WP-00 总集成 | 七份合同；事件/启动/应用草稿 schema；共用 fixture；来源 SHA-256；AgentScope 本地测试 | 资源/内部 API 全字段 schema、跨端错误和 scope 一致性、动态六场景握手 | FAIL：G0 部分冻结，整体未通过 |
| WP-01 数据 | 首批 schema/SQL 0014/0015；开发与测试均至0015；测试库重复迁移通过；应用并发持久验证3/3 | 新安装验证、完整后续表、运行态真实并发约束、迁移恢复演练 | PASS 仅首批增量迁移及应用范围；整体未完成 |
| WP-02 资产 | 用途白名单、内容校验、资产服务接口及测试代码 | 实际 repository/AssetStore 接线、受控 API、引用删除竞争、真实归档恢复 | NOT RUN：闭环未核验 |
| WP-03 控制面 | 应用列表/创建/详情/草稿已接真实MySQL及Fastify；HTTP9/9、数据库3/3；Map仅保留领域测试 | compile、冻结版本、agent outbox/Worker、claim/ACK/epoch/终态/对账 | PASS 仅应用草稿；持久执行 NOT RUN |
| WP-04 AgentScope | 精确锁 2.0.8；15 项本地测试 | 冻结版本→实际三编排模板、按成员多模型、真实内部握手、持久执行恢复 | PASS 仅本地最小验证；整体 NOT RUN |
| WP-05 Skills/MCP | 指令型 Skill 和同名 MCP 工具隔离的 Fake/Mock 测试 | 资源 CRUD/不可变版本/导入与差异/停用、真实多 MCP 连接与工具授权、受限脚本执行 | NOT RUN |
| WP-06 上下文/记忆 | 候选/注入、CAS、final_request 本地测试 | MySQL/MinIO 持久适配、来源采集、压缩与检查点、删除与保留联动 | NOT RUN |
| WP-07 React | R2全局shell、应用列表/创建/成员草稿接真实API；首批浏览器4项通过 | 其余页面逐页API、真实运行/资源/测试/发布、手机同 Session/Run | PASS仅应用草稿切片；其余结构页不算完成 |
| WP-08 观测 | 事件信封与 mapper；静态连续游标 fixture | 持久事件接收/查询/SSE、span/call/context 钻取、用量去重、大正文授权加载 | NOT RUN |
| WP-09 测试/发布 | 需求与验收映射 | 测试集版本/候选基线/真实 Run 报告、固定 release/执行身份/镜像、调用令牌/回滚 | NOT RUN |
| WP-10 外部接入 | 基础/增强身份与完整性文字边界 | HTTP/异步映射、scope 令牌、增强事件客户端、能力独立验证、未知结果对账 | NOT RUN |
| WP-11 运维 | Runtime Dockerfile、局部context白名单、服务器Compose片段/runbook；包构建与Compose解析通过 | 镜像真实构建/启动、完整服务接线/健康/排空、迁移锁、备份恢复/回滚演练 | PASS 仅包构建/配置解析；部署 NOT RUN |
| WP-12 验收 | AC-01～32/C1～C6矩阵；unit143/contract59、MySQL3、选择E2E15通过；lint/typecheck/build通过 | 真实Agent贯通业务、故障注入、全量旧功能回归、全量证据与缺陷关闭 | 首批PASS；整体验收 NOT RUN |

## 本轮实测记录

环境：本机，当前脏工作树。框架验证使用受控本地 Mock；总集成人另在已授权开发/测试库执行增量迁移，并使用随机独立 scope 验证真实 MySQL。没有付费模型调用。

- `cd apps/agent-runtime && uv run --frozen pytest -q`：PASS，15 项，2.45 秒，1 条 Starlette/anyio 弃用警告。
- `uv run --frozen python ../../packages/contracts/agent/validate_fixtures.py`：PASS。
- `pnpm exec vitest run tests/contract/agent-g0-contracts.test.ts tests/contract/agent-database-contract.test.ts tests/unit/agent-control-plane.test.ts`：PASS，3 文件 16 项；输出时间 21:28:18，1.06 秒。该命令更新了既有测试产物 `output/vitest/results.json`。
- 总集成人 `pnpm db:migrate` 已将开发库安全升级至0015；测试库 `migrate --test` 至0015且重复执行 PASS。生产未改。
- `tests/integration/agent-applications.test.ts`：真实 MySQL 3/3 PASS，随机独立 workspace/user；覆盖并发创建幂等、草稿 CAS、所有权、重启持久化和游标，已精确清理本次测试数据。
- 应用 HTTP contract 9/9 PASS；最终 `pnpm test:unit` 143项（含6项React）、`pnpm test:contract` 59项、lint/typecheck/build PASS。
- localhost:3000 API已注册应用路由、重启且ready。最终3个Playwright文件15/15 PASS；其余19项本轮未运行，详见 `R2-IMPLEMENTATION-REPORT.md`。
- 真实厂商、Agent MinIO 联调、Docker部署仍 NOT RUN/BLOCKED；应用数据库测试不证明持久运行或资产闭环。

## 页面覆盖的必要接线

| 页面 | 业务依赖 | 当前优先接线 |
|---|---|---|
| V01 应用、V02 创建 | WP-03 持久应用 API | 真实创建/重读草稿；1280/1440/390尺寸及持久化浏览器验收通过 |
| V03 编排、V04 成员 | WP-03 草稿/compile、WP-05/06 | 首批草稿可编辑；完整角色/资源/策略不得省略 |
| V05 调试、V06 手机 | WP-03/04 真实 Run 与 SSE | 同 Session/Run 双视图；不复制调用 |
| V07 链路、V08 上下文 | WP-08、WP-06、资产权限 | 仅展示实际事件和快照 |
| V09 记忆、V10 Skills、V11 MCP | WP-05/06/02 | 资源版本、CAS、所有权与实际使用证据 |
| V12 模型操场 | 既有模型链路 | 保留原能力与数据，整合 R2 导航与样式 |
| V13 外部 Agent | WP-10 | 基础/增强独立，未上报不伪造链路 |
| V14 测试集、V15 发布 | WP-09/11 | 固定版本、真实报告与可调用发布，不用离线样机状态按钮 |
| V16 设置 | WP-03/06/11 | MySQL/MinIO 持久方案，不沿用“记忆后端待选定”旧文案 |

## 完整交付条件

G2 必须多成员、多模型、多 Skills/MCP 实际生效；G3 必须包含测试/发布/运维和故障恢复；G4 包含至少一个外部基础及增强接入。每项由实际证据更新，不因首批 UI 可访问或本地测试全绿宣称整体完成。
