# 文件所有者与工作包依赖

## 共享文件唯一合并者

以下路径只能由总集成负责人或其明确指定的单一集成人合并：

- `package.json`、`pnpm-lock.yaml`
- `packages/database/migrations/` 及 migration journal
- `apps/api/server.ts`
- `apps/worker/main.ts`
- `apps/web/src/main.tsx`、`routes.ts`、`Sidebar.tsx`、`styles.css`
- `packages/contracts/agent/` 的 schema 版本入口

当前 7 个未提交前端/E2E 文件保留给原任务所有者，WP-07 不得先覆盖。

## 2026-09-22 本轮增量授权

- 总集成人：R2 五组全局导航、共享 main/Sidebar/styles/API 注册及 migration journal；保留已有脏改后增量接入。
- 持久应用工作流：`packages/contracts/agent/applications.ts`、独立 application repository/Fastify route 与测试；不改其他合同入口。
- 前端工作流：`apps/web/src/features/agents/` 的 R2 页面与 API 数据接线；共享入口交总集成人。
- G0 复核工作流：本 implementation 文档与 docs 下原始设计副本/SHA-256 清单；不改业务代码、数据库或运行路由。

## 四条工作流

| 工作流 | 工作包 | 首批可开工内容 | 必须等待 |
|---|---|---|---|
| 底座后端 | WP-01/02/03 | 物理 schema、资产用途、控制面按 fixture 实现 | migration journal 单写者、G0 schema |
| Agent运行 | WP-04/05/06 | Runtime 骨架、受控 Skill/MCP fixture、平台记忆 adapter | 内部 API 和事件合同 |
| React前端 | WP-07/08 UI | R2 可替换组件骨架、页面状态矩阵 | 真实数据接入等 API 合同；不得复制演示逻辑 |
| 测试部署 | WP-09/10/11/12 | 验收矩阵、Docker 服务规格、故障 fixture | 各服务可构建产物及发布合同 |

## 依赖顺序

`WP-00 → WP-01 → (WP-02, WP-03)`；`WP-00 → WP-04`，随后 `WP-05/06`；`WP-07` 可做视觉骨架但运行接入依赖 `WP-03/04/05/06/08/09/10`；`WP-12` 从现在维护证据，G3/G4 才作最终判定。
