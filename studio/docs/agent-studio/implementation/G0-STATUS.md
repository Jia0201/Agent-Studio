# G0 复核结果

**最新施工顺序：[AgentScope底座落地修改令](AGENTSCOPE-CORE-CORRECTION.md)。** 当前记录仍是历史范围内的证据；下一批先完成真实运行纵向链路R0～R4，再继续R5及其余工作包。不能把import、HTTP准入、Mock测试或应用CRUD当作Agent底座完成。

复核日期：2026-09-22。已存在事件/启动合同版本：`agent-contract/0.1.0`。复核基于当前未提交工作树，不能以之前的绿灯替代当前集成证据。

## 判定

**G0 全量门槛尚未通过。** 之前的“PASS（合同与本地 Mock 范围）”描述过宽：两个机器 schema 与本地框架测试，不能覆盖应用定义、全部内部 API、部署与跨进程执行合同。已有框架小验证确实通过，已冻结部分可以继续增量实现；缺口按接口分批收敛，不阻止独立 UI 与存储开发。

| 检查项 | 状态 | 本轮证据与边界 |
|---|---|---|
| 建设包版本化副本 | PASS | 30 个文件与源逐字节一致，`SOURCE-MANIFEST.md` |
| R2 视觉交接副本 | PASS | `docs/agent-studio/ui-r2-20260922/`，13 个文件，SHA-256 清单；以 index.html 为主 |
| 原始脏改保护 | PASS | 复核未 reset、提交或覆盖其他工作流文件 |
| AgentScope 精确依赖 | PASS | pyproject/uv.lock：Python 3.12、AgentScope 2.0.8 |
| AgentScope 最小功能测试 | PASS | `uv run --frozen pytest -q`：15 passed，1 弃用警告，2.45s；仅本地受控 Mock/Fake Control Plane |
| Python 共用 fixture | PASS | `uv run --frozen python ../../packages/contracts/agent/validate_fixtures.py` |
| 七份文字合同 | PASS | 文件均存在并完成复核；存在未机器化字段，不等于实现就绪 |
| 全量机器合同 | FAIL | 初查仅 event/run-start；本轮追加 applications.ts 草稿合同；资源/记忆/资产内部请求响应与错误字段仍未完整统一 |
| 六类跨服务场景 fixture | FAIL | 现有场景 JSON 是静态状态与断言；不包含全部内部协议请求响应，也不证明 MySQL 并发提交/接管通过 |
| 应用列表/创建/草稿 API | PASS | Fastify 已注册真实 MySQL repository；HTTP contract 9/9，真实 MySQL 集成 3/3；仅覆盖应用草稿，不含 Agent 执行 |
| 测试库迁移与重复执行 | PASS | 已执行至 0015，重复 `migrate --test` 通过；含持久应用创建幂等表 |
| 开发库迁移 | PASS | 总集成人执行 `pnpm db:migrate`，已安全升级至 0015；生产未改 |
| 生产迁移 | NOT RUN | 本轮未执行 |
| Node 单元/合同/构建 | PASS | 最终 unit 143 项（含6项React）、contract 59 项；lint、typecheck、build通过 |
| 本地 API 启动 | PASS | localhost:3000 已重启且 ready；readiness 不证明 Agent 可执行 |
| 浏览器端到端 | PASS | 最终选定3文件15/15通过；应用持久化、hash、手机多成员和旧模型关键路径；其余19项本轮未运行，不代表Agent执行通过 |
| AgentScope Live | BLOCKED | 缺本轮调用范围与费用授权；本地 Mock 不证明真实厂商 |
| Docker/故障恢复/发布 | NOT RUN | 无完整可运行闭环与部署证据 |

## 当前可实施的合同范围

- C1–C6 的原则约束、事件信封及启动描述继续有效；新增或修改机器字段需更新契约测试和 Python 对应模型。
- 应用列表/创建/详情/草稿字段合同见 `APPLICATION-API-CONTRACT.md`，已接入本地 API 与真实 MySQL；部署上线及完整运行另行验收。
- 已有 Map 仓储仅服务领域测试，不得用于生产列表、创建成功或重启恢复声明。
- R2 要求全局导航、应用内配置/调试/测试/发布与资源管理；把原旧侧栏内塞一个空页不构成 WP-07 验收。

## 下一批执行边界

1. WP-03 应用持久 API、所有权、幂等与草稿 CAS 已通过首批验证，浏览器首批验收通过；下一步是 compile、冻结版本和可靠运行握手。
2. WP-00/03/04 为内部 claim/register/snapshot/events/finish/operations 固定完整请求响应 schema 与错误映射；统一 leaseEpoch 序列化类型。
3. WP-01 继续数据库强制约束与获准隔离库迁移验证；保留已存在旧业务数据。
4. WP-02/05/06 对接真实 repository、授权和内部服务；独立 Mock 通过不能宣称 MinIO 或记忆已集成。
5. WP-07 按 R2 全 16 页映射推进正式 React 页面；未接通功能明确状态，不伪造运行数据。
6. WP-08～12 仍在最终范围，见 `WP-COVERAGE.md`，不以应用列表/创建完成替代整套交付。
