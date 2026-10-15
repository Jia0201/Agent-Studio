# AgentScope 正式链路纠偏实施报告

> 以下为 2026-09-22 历史证据。20260927 的代码增量、测试环境事件及尚未通过项见 [本批实施记录](IMPLEMENTATION-20260927.md)；历史 PASS 不自动沿用到本批。

日期：2026-09-22。这是增量实现及实际验证记录，不是整个 Agent Studio 完工声明。

## 本轮结果与边界

保留 React/Fastify/Node Worker/MySQL/Redis/MinIO、模型实验、公共模型目录、个人参数及已有 0014/0015。没有重建数据库、执行新迁移、调用收费模型、提交/推送 Git 或部署生产。

现在的正式路径为：React 保存草稿 → API 编译不可变应用版本/成员/模型绑定 → Run/Session/Outbox 事务 → 独立 `agent-runs` BullMQ 消费者 → claim/epoch → Python 持久登记 → 授权快照 → 真实 AgentScope `Agent`/`OpenAIChatModel`/`Toolkit`/`reply_stream` → 实际工具/资源调用 → 事件持久 ACK → finish 终态 → React SSE/补读。

Node 不执行 ReAct 推理循环。Python 的内存任务集合仅管理进程生命周期；重复登记、租约、幂等、终态以 MySQL 为准。返回 202 只表示受理。

模型端验证使用本地受控 HTTP 服务；模型 SDK、AgentScope、API、MySQL、Redis、Worker、Python 进程、MCP HTTP 传输与 Chrome 都运行真实代码。**这不是 Live 厂商联调，也不是 Docker 部署通过。**

## 实际修改文件

| 范围 | 文件 |
|---|---|
| R0 合同 | `packages/contracts/agent/executions.ts`、`execution-wire.ts`、`applications.ts`、`schemas/agent-*.schema.json`、`fixtures/agent-execution.json` |
| R1/R2 控制面 | `packages/domain/agent-execution-repository.ts`、`agent-runtime-auth.ts`、`agent-application-repository.ts`；`apps/api/agents/executions.ts`、`server.ts`、`auth.ts` |
| 调度 | `apps/worker/agent-engine.ts`、`apps/worker/main.ts`、`packages/domain/env.ts`、`.env.example` |
| AgentScope 正式执行 | `apps/agent-runtime/src/ai_studio_agent_runtime/` 下 `app.py`、`runtime.py`、`factory.py`、`execution_contracts.py`、`execution_client.py`、`control_plane.py`、`resources.py`、`tool_identity.py` 等；对应 Python 测试 |
| R3 持久资源 | `packages/domain/agent-runtime-resources.ts`、`apps/api/agents/resources.ts` |
| R4 React | `apps/web/src/features/agents/AgentStudioRoute.tsx`、`useAgentDebug.ts`、`ConversationWorkspace.tsx`、`ExecutionEvidence.tsx`、`MemberConfiguration.tsx`、`ResourceBinding.tsx`、`RuntimeResources.tsx`、`types.ts`、`agents.css` 及组件测试 |
| R5 版本 | `packages/domain/agent-release-repository.ts`、`apps/api/agents/releases.ts` |
| 验证 | `tests/fixtures/agent-model-server.ts`、`tests/integration/agent-production-path.test.ts`、`agent-executions.test.ts`、新增执行合同/授权测试及环境兼容测试 |
| 交付 | `apps/agent-runtime/Dockerfile`、`README.md`；`deploy/agent-studio/compose.runtime.yaml`、`runtime.env.example`、`RUNBOOK.md`；本报告及部署基线 |

未列入本轮修改的既有脏工作区内容保留，不据 `git diff` 将此前成果冒算成本轮成果。

## 关键行为

- 参数按现有公共定义/个人默认解析并冻结；成员系统提示词独立覆盖，空串明确不发送，合法 `temperature:0` 保留。未知适配器/参数/工具能力拒绝，不静默放宽。
- 当前 Agent 工厂接通 OpenAI Chat 兼容路径；不能据此宣称旧模型实验的所有协议均已适配为 Agent 模型。
- Runtime 启动需要独立提供构建身份，register 与 Run 期望摘要核对；源码测试身份明确是测试值，不充当实际 Docker 镜像摘要。
- Outbox、claim 和租约对账按环境及 Redis namespace 隔离；旧无 namespace 的待投递项不自动领取，需确认归属后处理。
- 受理未知/租约失效不重复生成；连接 SSE 关闭不等于取消；明确用户取消与中断/未知分开，保留部分输出。
- 事件来源 ID 幂等、每 Run 大整数递增序列、父 span/因果信封及模型绑定持久化；只有控制面 finish 写 Run 终态。
- 实际请求在模型适配边界采集，保存失败阻止后续发送。返回的原始 usage 单独记录，不填造零值。
- Skill 是固定版本指令型包，经真实临时文件/loader 加载，未支持脚本；MCP 接真实 JSON 响应 Streamable HTTP 只读工具，允许列表、版本 hash、网络地址校验和操作账本均生效。
- MCP 同操作成功重放读取持久结果，上游离线不阻断读取；未知结果与同键异参拒绝，不再自动调用。不是对所有外部工具副作用的通用 exactly-once 承诺。
- 记忆通过框架 middleware 从 MySQL 读取已绑定成员资源，注入与读写事件分开；默认只读，明确授权才 CAS 追加回复。当前是显式绑定记忆，不宣称语义检索。
- 安全完成后的 AgentState 带 session/member/应用版本/框架版本/schema/hash 持久化；新进程可恢复。未知、失败、未决工具来源不恢复执行。超过 256KB 明确失败，尚未接大检查点 MinIO 归档。
- 顺序模板传递上一成员结果；并行模板最后成员汇总；主管模板第一成员规划、其他成员执行、主管汇总。失败不伪造汇总成功。
- 私有发布固定已成功运行的应用版本、执行身份和构建摘要；部署指针 CAS，回滚创建新指针版本；observed 状态仍 `not_checked`，不伪装公网或容器健康。

## AT-01～AT-08 验收

| 条目 | 本轮证据 | 结论与剩余边界 |
|---|---|---|
| AT-01 | 真实 API→MySQL→Outbox→BullMQ→独立 Python→AgentScope；专门注入 factory 不支持参数，Run failed 且上游请求数不增加 | 受控 HTTP 正式路径通过；Live 未验证 |
| AT-02 | 同一 Agent model→application_context→tool result→model；第二轮实际 HTTP 请求含本次工具结果，事件/调用关联 | 受控 HTTP 正式路径通过；真实业务写工具未开放 |
| AT-03 | Chrome 编辑/保存系统提示词，新 Run 新版本且实际请求变化；旧事件/快照不变；独立成员模型和 temperature 0/0.7 进入上游请求 | 已验证这些配置路径；成员页专用数值覆盖编辑仍未实现，使用模型个人默认 |
| AT-04 | 三种模板均经正式队列/独立 Python，模型 A/B 分别调用，前一结果进入后续请求；Python 框架测试覆盖并发失败取消 | 核心协作通过；复杂图路由、预算策略未完成 |
| AT-05 | 固定 Skill loader；实际本地 MCP 服务收到调用、结果进入第二轮；后端测试拒绝未授权/未绑定并验证重放 | 基础只读路径通过；脚本、附件型 Skill、stdio/SSE 型 MCP、写工具尚未支持 |
| AT-06 | 实际 finalRequest、成员记忆读取/注入/CAS 写回；终止并重启 Python，同会话恢复 AgentState 与持久记忆 | 部分通过；压缩辅助模型生产链及其用量/前后快照、MinIO 大检查点仍 NOT RUN |
| AT-07 | MySQL/HTTP SSE 重连补读、重复事件、旧 epoch、取消/完成冲突、未知结果、MCP 离线幂等；真实进程安全边界恢复 | 部分通过；网络分区/硬杀各阶段和未知外部副作用完整故障矩阵未完成 |
| AT-08 | 固定个人发布与部署指针/回滚接口；Compose 静态解析通过 | Docker 实际构建/启动/发布调用 BLOCKED：daemon 不可连接；不得以源码测试替代 |

测试数量及最终执行证据见本报告末尾“最终命令结果”。

## 明确未完成

1. Live 模型及外部业务服务：本轮无测试模型、次数及费用授权，未执行。
2. Docker 真正部署、健康、回滚/备份恢复演练：daemon 不可连接，未擅自启动或安装。
3. 压缩辅助调用生产接线、预算、多协议 Agent 模型、完整测试集/版本对比、外部 Agent 接入及全部 WP 工作包未完成。
4. 文件资产型 Skill/附属资源、脚本隔离、stdio MCP、写工具审批和大检查点 MinIO 持久化未开放；没有本地目录正式存储降级。
5. 客户端“提交结果未知”在当前组件内保留原幂等键；跨页面刷新尚无持久待确认提交清单，不能保证刷新后继续核对尚未拿到 Run ID 的提交。
6. 本轮小正文事件/结果保存在现有 MySQL 版本资源中；没有宣称完成原规划的大事件对象归档、保留期与清理治理。

## 运行与部署

现有模型实验不依赖 Agent Runtime，默认 `AGENT_RUNTIME_ENABLED=false`。启用需要为 API/Worker 配置 URL、内部认证密钥、控制面签名密钥及实际构建摘要；Runtime 仅取得内部认证密钥、控制面 URL 和摘要，不取得数据库/Redis/MinIO 管理凭据。详见 `deploy/agent-studio/RUNBOOK.md`。

所有测试只使用获准测试库的随机 workspace/user、独立 Redis namespace；精确清理本轮数据及队列。无真实厂商密钥、数据库地址或签名 URL 写入本报告/示例。

## 最终命令结果

最终回归正在收敛，以下位置保存机器证据：

- `output/agent-core/production-vitest.json`：正式路径集成，包含真实 Chrome。
- `output/agent-core/production-path.json`：Run ID、终态、事件类型与受控模型请求数。
- `output/vitest/agent-executions-mcp-final.json`：控制面/发布/HTTP SSE/MCP 账本 7/7。
- `output/playwright/agent-core/`：网页、手机预览、更新请求和上下文截图。

过程中保留过失败记录：Fastify 字面冒号路由冲突、快照传输字段不一致、并行套件争用 4319、浏览器第二次输入被清空（开发热更新/状态竞态正在排查）和默认关闭时空环境项校验问题；均非通过结果，不删除断言粉饰。
