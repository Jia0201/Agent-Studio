# Agent Studio 验收证据矩阵

日期：2026-09-22。合同版本：`agent-contract/0.1.0`。

本矩阵从 G0 起持续更新。状态只允许 `PASS`、`FAIL`、`BLOCKED`、`NOT RUN`、`N/A`。页面存在、HTTP 200、Mock 成功或文档写完都不能单独证明业务验收通过。Mock、Live、迁移与部署证据必须分开记录。

| 验收项 | 工作包 | 当前状态 | 必要证据 |
|---|---|---|---|
| AC-01 两个项目同名应用不串用 | WP-03/12 | NOT RUN | 服务端所有权测试、数据库记录与 API 响应 |
| AC-02 桌面筛选和卡片不挤成竖排 | WP-07/12 | PASS | 本轮应用列表1280/1440/390截图及尺寸断言；最终agent-r2-acceptance-final |
| AC-03 双击创建只生成一个应用 | WP-03/07/12 | NOT RUN | 幂等键、并发接口测试、数据库计数 |
| AC-04 多 Agent 可逐成员修改模型与资源 | WP-03/04/05/07 | NOT RUN | 冻结版本、成员绑定及 UI/API 证据 |
| AC-05 两成员不同模型真实生效 | WP-04/12 | BLOCKED | Mock 合同后仍需获授权 Live 请求快照 |
| AC-06 并行部分失败按策略汇总且记忆不泄露 | WP-04/06/12 | NOT RUN | 故障注入、上下文和记忆注入证据 |
| AC-07 温度 0 进入实际请求 | WP-04/07/12 | NOT RUN | adapter 发送边界的最终请求快照 |
| AC-08 多 Skill/MCP 绑定与实际使用分别可查 | WP-05/08/12 | NOT RUN | 资源绑定、加载、调用事件与查询投影 |
| AC-09 SSE 断线重连不重复回答或工具 | WP-03/08/12 | NOT RUN | sequence 补读与重复批次故障测试 |
| AC-10 旧 Run 快照与新草稿可对照 | WP-03/07/08 | NOT RUN | 不可变版本、草稿 revision 与历史查询 |
| AC-11 网页/手机切换 10 次不增加模型调用 | WP-07/12 | NOT RUN | 同 Session/Run 与模型调用计数 |
| AC-12 手机与 Web 消息顺序一致 | WP-07/08/12 | NOT RUN | 同一 event_sequence 的双视图 E2E |
| AC-13 并行路径可同时查看 | WP-04/08/12 | NOT RUN | 多成员事件树和时间轴 |
| AC-14 重复事件不重复计用量 | WP-03/08/12 | NOT RUN | source_event_id 去重与 usage 唯一来源 |
| AC-15 相邻调用上下文差异与实际请求一致 | WP-04/06/08 | NOT RUN | final_request 发送边界捕获与差异视图 |
| AC-16 压缩辅助调用独立记录用量 | WP-04/06/08 | NOT RUN | 辅助 model_call、usage 与关联事件 |
| AC-17 未注入记忆不进入模型上下文 | WP-06/12 | NOT RUN | 候选/选中/注入事件及最终请求 |
| AC-18 不同项目同关键词记忆不泄露 | WP-06/12 | NOT RUN | 跨 workspace/owner 拒绝与隔离查询 |
| AC-19 Skill v4 不改已发布 v3 | WP-05/09/12 | NOT RUN | 资源版本、release manifest 与旧 Run |
| AC-20 恶意 Skill 包不越界或自动执行 | WP-02/05/12 | NOT RUN | 路径、软链、解压上限与脚本禁用测试 |
| AC-21 两 MCP 同名工具仍正确路由 | WP-05/12 | NOT RUN | 连接命名空间与实际调用事件 |
| AC-22 拒绝需确认写工具后无业务写入 | WP-03/05/12 | NOT RUN | operation ledger 与可控业务 fixture |
| AC-23 厂商默认省略字段且 A/B 参数隔离 | WP-04/07/12 | NOT RUN | 最终上游请求与双分支快照 |
| AC-24 结构化决策不伪造字段 | WP-04/07/12 | NOT RUN | schema 契约与原始响应快照 |
| AC-25 外部 Agent 只报最终答案时不伪造链路 | WP-10/08/12 | NOT RUN | 来源完整性与缺失状态 |
| AC-26 接入令牌不能上报其他项目 Run | WP-10/12 | NOT RUN | scope 认证与跨项目拒绝测试 |
| AC-27 草稿修改不让旧报告冒充新版本 | WP-09/12 | NOT RUN | 测试报告固定候选/基线版本 |
| AC-28 失败成员可定位上下文和工具证据 | WP-08/12 | NOT RUN | 失败 Run 钻取、请求、工具与上下文 |
| AC-29 回滚只影响新 Run，历史版本不变 | WP-09/11/12 | NOT RUN | 发布切换、旧/新 Run 版本核对 |
| AC-30 服务重启后版本与关键记录可恢复 | WP-03/04/11/12 | NOT RUN | 重启、接管、检查点与持久化证据 |
| AC-31 项目 B 不能读取 A 的快照与密钥 | WP-03/08/12 | NOT RUN | 所有权和 grant 跨项目拒绝测试 |
| AC-32 关闭采集显示“未采集” | WP-06/07/08 | NOT RUN | 采集策略、完整性状态与 UI E2E |

## C1–C6 与旧能力回归

| 范围 | 当前状态 | 首要证据 |
|---|---|---|
| C1 草稿/发布共用不可变执行版本 | NOT RUN | compile 事务、hash、权限重验、旧 Run 对照 |
| C2 Agent 归档与旧资产兼容 | NOT RUN | JSON/MD/Skill 包、旧媒体/头像/Range 回归 |
| C3 Agent 产物幂等身份 | NOT RUN | 同键重放、摘要冲突、跨 Run 同名 |
| C4 每 Run 有序事件 | PASS（静态合同） | `agent-contract/0.1.0` schema/fixture；并发与断线仍 NOT RUN |
| C5 接管/取消/副作用账本 | NOT RUN | epoch fencing、unknown 对账、迟到结果 |
| C6 模型/记忆真实适配 | NOT RUN | Python本地Mock/合同15项通过；正式HTTP尚未执行Agent，持久记忆未接；Live仍BLOCKED |
| 旧语言/视觉/媒体模型操场 | NOT RUN | 现有 unit/contract/integration/E2E 全量回归 |
| 登录、个人连接、私有资产与用量 | NOT RUN | 现有账户、权限、存储和统计回归 |

2026-09-22补充：选择的旧浏览器关键路径11项与应用4项共15/15通过，不等于上述全量旧功能验收。AC-03已证明后端并发幂等及按钮忙态，未单独执行浏览器双击；AC-04已证明手机多成员提示词持久隔离，但资源完整绑定未接。AC-01数据库用例是同workspace的两个owner，不冒充两个项目验收。

## 更新规则

每条转为 PASS 时必须记录：源码提交或工作树摘要、合同版本、环境、命令、时间、证据路径、Mock/Live 类型。后续失败不得用更早的绿灯覆盖。
