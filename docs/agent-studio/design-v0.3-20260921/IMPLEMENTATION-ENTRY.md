# Agent Studio 整体建设入口与执行交接

## 最新修改入口：先打通真实AgentScope底座

先读 [AGENTSCOPE-CORE-CORRECTION.md](../implementation/AGENTSCOPE-CORE-CORRECTION.md)。它补充当前实施优先级与AT-01～08验收，保留本稿React/Fastify/Node/现有存储方向及C1～C6。下一批按R0～R5推进，不停留在框架安装、局部测试和准入骨架。对话中“改用AgentScope原生服务替换平台控制面”的建议已撤回，不用于施工。

R2视觉资料现已位于 [仓库UI副本](../ui-r2-20260922/index.html)，以index.html、DESIGN-SYSTEM.md和INTERACTION-FLOWS.md为视觉/交互依据；下面“UI仍待交付”和“文档未复制入仓库”等为早期交接状态，不代表当前事实。现有进度查看 [G0-STATUS](../implementation/G0-STATUS.md)，历史测试不是本轮重新验证。

日期：2026-09-22。用途：交给新的开发 Agent，从现有项目增量建设完整 Agent Studio。

**这是施工入口和任务合同，不是已经实现、迁移或部署成功的声明。** 本轮仅编写交接资料。不要因有 PRD 或表名就认为相关功能已经存在。

## 1. 先读什么，以谁为准

按下列顺序阅读；仅承担单个工作包时再阅读其引用的详细章节。

1. 本文件：建设范围、现有代码入口、里程碑和协作纪律。
2. [IMPLEMENTATION-CORRECTIONS.md](IMPLEMENTATION-CORRECTIONS.md)：上一轮审计发现的问题、必须采用的修正规则、合同冻结门槛。
3. [WORK-PACKAGES.md](WORK-PACKAGES.md)：WP-00～WP-12 的责任、前置依赖、产物及验收。
4. [FOUNDATION.md](FOUNDATION.md)、[METADATA.md](METADATA.md)：现有基础设施并入和逻辑数据设计，必须结合第2项阅读。
5. [PRD.md](PRD.md)、[TRACEABILITY.md](TRACEABILITY.md)：V01～V16页面、FR需求、AC验收，不重复建设另一套需求。
6. [ARCHITECTURE.md](ARCHITECTURE.md)：运行、上下文、记忆、外部接入与发布的整体职责；其中泛化存储/表名已被补充文档覆盖。
7. [AGENT-START-PROMPTS.md](AGENT-START-PROMPTS.md)：可直接复制的新会话指令。

优先级：用户后续明确指令 > 本建设入口及审计修正规则 > v0.4 FOUNDATION/METADATA > v0.3 PRD/ARCHITECTURE > 原型图 > 旧设计。

本包不把全部物理DDL与接口细节伪装成已完成：这些是 WP-00、WP-01 的明确产物，G0门槛通过前不得各自猜接口。产品行为冲突交集成负责人裁定并记录，不能默默删需求。

### UI参考

- [16页原型本地源](prototype-canva.html)、[PRD对应矩阵](TRACEABILITY.md)。
- [Canva原型](https://www.canva.com/d/p-yIwKWCkvb95TI)、[架构图](architecture-gallery.html)。
- 原型仅为旧版信息结构参考；用户将继续设计UI。新UI可调整布局与视觉，不能擅改数据、版本和运行语义。最终视觉稿未交付时做可替换组件和骨架，不以旧截图锁死最终样式。
- 页面保持中性黑白灰、紧凑、简洁；筛选/Tab/搜索在桌面同一工具栏，避免每个控件占一整行。窄屏使用明确断点，而非挤出竖排文字。原型示例数据不得进入真实运行列表。

## 2. 已确定的产品与技术边界

- 名称统一 Agent Studio；包含独立模型操场及配置驱动的 Agent 操场。
- 现有 React/Vite、Fastify、Node Worker 保留；不迁移到 Next.js，不整体重写后端。
- AgentScope 为执行底座。为避免两套并行实现，本交接**推荐以 Python 路径开工**；这是实施默认建议，不伪称用户已经排除 Java。WP-00冻结具体版本和服务包装方式；切换 Java 必须记录替代决定并重新验证。
- MySQL、Redis、MinIO直接并入；同数据库新增必要 agent_* 表，Redis增加独立Agent队列，MinIO复用私有桶。不复制用户/厂商/项目表，不新建另一套存储实例。
- 多Agent从定义与数据层支持：每个成员可分别绑定主模型、汇总/决策/备用等角色，多个Skills、多个MCP及工具允许列表。
- 多成员不是多个模型名称堆在一个表单里。资源绑定、实际加载、实际调用、实际注入分别留痕。
- 页面可编辑Agent提示词、Skills和配置；新Run使用冻结版本，历史与已发布版本不被热更新覆盖。
- 无商业多租户或组织审批中心。项目沿用workspace；保留账号权限与发布服务最小执行身份。执行前确认只作为可选工具策略。
- 调试展示实际调用、消息上下文、记忆操作、工具与Skill证据；不伪造模型隐藏思考或事后生成选择理由。
- 模型操场提示词模板仍归模型操场，不隐式同步成Agent提示词。
- Docker部署是交付范围；外部Agent基础/增强接入也是整体范围，不要求它们比最小业务闭环更早完成。

## 3. 当前工程在哪里，哪些直接保留

代码仓库：`/Users/ahs/project/Agents/AI-Studio/studio`。

本设计包位于仓库外的父目录。**集成负责人应将确认后的施工文档纳入代码仓库文档目录或提供固定版本副本，保证 worktree/远程执行者也能读到；本轮没有替你复制或提交。**

下表路径相对 `studio/`，均为已检查的现有入口。存在不等于当前环境全部测试通过。

| 模块 | 现有入口 | 改造边界 |
|---|---|---|
| 应用入口与路由 | apps/web/src/main.tsx、routes.ts、Sidebar.tsx | 保留React项目，增量接入Agent页面；指定唯一集成人修改共享入口 |
| 模型操场 | workbench.tsx、DualConversation.tsx、DebugPanel.tsx、ParameterControls.tsx（均在apps/web/src） | 保留语言/视觉/图片/音频/视频、A/B对比及调试；只补真实缺陷和统一样式 |
| 提示词/配置/历史 | apps/web/src/PromptTemplates.tsx、configuration.tsx、records.tsx | 保留数据与入口；纳入统一模型操场导航，不重复建库 |
| 厂商及参数合同 | apps/api/provider-catalog.ts、parameter-settings.ts；packages/provider-catalog/；packages/domain/parameter-settings.ts | Agent引用已有目录和版本；不在Python/React另维护可编辑主目录 |
| 模型执行 | packages/model-executor/ | 保留原模型操场路径；Agent是否复用须先验证完整工具往返，不能只看兼容协议名称 |
| API与登录 | apps/api/server.ts、service.ts、auth.ts、me.ts | 模块化增加Agent路由和内部接口；复用身份体系 |
| 数据库 | packages/database/schema.ts、prompt-schema.ts、migrations/ | 统一Drizzle迁移链，不让各Agent生成冲突序号 |
| 资产及存储 | packages/domain/assets.ts、storage.ts | 专门扩展Agent归档、引用与幂等，不绕过旧授权 |
| Worker | apps/worker/main.ts、engine.ts | 旧模型消费者保持；新增Agent消费者，禁止复制旧状态机冒充跨进程恢复 |
| 合同 | packages/contracts/ | 增加版本化Agent合同并生成/验证Python对应类型 |
| 配置和运维 | packages/domain/env.ts、scripts/cli.ts、scripts/ops.ts | 统一配置验证及迁移入口；不能直接套用旧命令猜测生产部署 |
| 测试 | tests/unit、contract、integration、e2e | 保留旧回归，增加Agent测试及故障注入 |

框架参考目录：`/Users/ahs/project/Agents/agentScope/agentscope/`；同级还存在 `agentscope-runtime/`、`agentscope-java/`。三者不是可以不加区分混用的依赖。本平台的“执行服务”是职责名称，不代表必须同时接入两个Python包；WP-00核验并锁定依赖。

### 本次只读检查的基线

- `studio` HEAD短号：`ee23538`；以接手时重新核验为准，不要求重置到此提交。
- 已有未提交修改：`apps/web/src/{Sidebar.tsx,main.tsx,styles.css}`，以及 `tests/e2e/{compact-workbench,prompts-account,unified-shell,workbench}.spec.ts`。
- 这些改动作者及是否完成未由本次认定；必须保留。不能reset、覆盖或当成自己的新增功能。
- 当前没有在本轮完成数据库迁移、真实厂商调用、Runtime接入或部署验证。

## 4. 整体建设内容指向

| 建设范围 | 主要需求/原型 | 工作包 |
|---|---|---|
| 技术合同、框架验证、数据修正 | FOUNDATION、METADATA、审计修正、ARCHITECTURE §14 | WP-00、01 |
| 资产、授权、资源版本 | V10/V11/V16，METADATA §7/8.1 | WP-02、05 |
| 应用、草稿、执行版本、Run调度 | V01～V05 | WP-03 |
| AgentScope、模型、编排和上下文/记忆适配 | V03/V04/V08/V09 | WP-04、06 |
| 新UI和保留模型操场 | V01～V16、旧模型模块 | WP-07 |
| 真实链路及上下文检查器 | V07/V08/V09 | WP-08 |
| 测试、发布、状态、调用令牌 | V14/V15 | WP-09 |
| 高低码外部Agent接入 | V13 | WP-10 |
| Docker、运维、备份与回滚 | A07、V16 | WP-11 |
| 整体联调、真实业务验证与交付证据 | 全部AC与新增故障用例 | WP-12 |

Jev/其他专门决策模型保留扩展口，不作为系统开工或上线必需依赖；其可达性、接口和费用未在本轮验证。不要借此阻塞普通规则/结构化LLM决策和多Agent建设。

## 5. 阶段顺序与完成门槛

| 阶段 | 工作 | 允许并行 | 退出门槛 |
|---|---|---|---|
| G0 合同就绪 | WP-00冻结接口、框架验证、修正逻辑模型；WP-01细化物理模型 | UI布局、测试计划、Docker方案检查可以先做，不自造业务合同 | 所有阻断设计有明确结论；共用fixture通过TS/Python解析；角色与文件所有者明确 |
| G1 底座就绪 | WP-01/02/03与WP-04服务骨架 | 数据/资产、控制面、Runtime按合同分工 | 草稿Run有冻结绑定；事件有序可重放；资产安全归档；权限与幂等测试通过 |
| G2 业务闭环 | WP-04/05/06/07/08 | UI、运行、资源、观测并行联调 | 页面创建→多成员/多模型/多工具→上下文/记忆→结果，全程真实事件；单Agent也可运行 |
| G3 可交付 | WP-09/11/12 | 发布、部署、故障测试协作 | 应用发布调用、Docker冒烟、升级回滚、旧功能回归通过；未测项不能伪装PASS |
| G4 扩展交付 | WP-10及增强评估/可选决策适配 | G2稳定后可提前开发外部基础连接 | 至少一个外部Agent基础调用和一组增强事件通过验收；声明能力与实测能力分开 |

第一条验证链可先用单Agent打通，但**G2验收必须包含多成员、多模型和多个MCP/Skills**，不得把最小切片当最终范围。

示例业务采用PRD中的售后查询/知识解答作为默认工程fixture：协调、订单查询、知识查询、汇总；可控测试业务服务使用合成数据。它不是已确认的客户业务。接入真实客户系统和写操作前另确认目标、凭据及权限。Mock证明平台合同，Live证明厂商/业务接通，两者分开报告。

## 6. 分工与合并纪律

- 先设一位集成负责人，负责合同版本、共享入口、迁移顺序、依赖升级和最终集成；不能让每个会话全仓库自由改。
- 建议同时活跃不超过四条工作流：底座/合同、Runtime、前端、测试部署。工作包是责任边界，不意味着必须新开13个会话。
- 未冻结合同前，各Agent只能做调查、fixture和被隔离的组件骨架；不能各自发明Run字段、事件格式或模型能力表。
- 优先使用隔离worktree；**worktree不会自动包含当前未提交修改**。负责人先确定可共享的基线和改动交接方式，禁止随意提交他人改动。共享目录工作时必须登记路径所有权。
- `package.json`、锁文件、数据库migration journal、`server.ts`、`main.tsx`、`routes.ts`、`Sidebar.tsx`、全局样式只由负责人或指定集成人合并。
- 每个包交付：变更文件、合同版本、迁移影响、配置项、测试命令及结果、未解决项、下一包接入说明。
- 不擅自推送、发布Release、运行生产迁移、公开服务或使用真实客户写工具。测试环境写入和付费模型调用需先明确环境、凭据和预算；无条件时报告BLOCKED，不阻止其他安全工作。
- 新增依赖须必要、锁定、核验许可证；技能不是业务依赖。建议按工作包使用doc-coauthoring、tdd、frontend-design、security-best-practices、webapp-testing等已有技能，使用前读取对应SKILL.md。

## 7. 测试、环境与部署证据

当前package.json可用静态/本地命令：`pnpm lint`、`pnpm typecheck`、`pnpm test:unit`、`pnpm test:contract`、`pnpm build`。是否执行成功以当前代码报告为准，本轮没有运行。

`test:integration`、`test:e2e`、`test:live`、`db:migrate`等命令执行前必须阅读脚本，确认隔离环境与副作用，不能因名称含test就假定安全。Python锁文件、测试及服务命令由WP-04提供，本轮不编造已存在的命令。

最终部署门槛：

1. 旧库升级测试、新安装测试（仅隔离环境）、旧功能回归均有报告。
2. 镜像可构建，服务依赖/健康检查/优雅关闭明确；Runtime无数据库/对象存储管理员密钥。
3. 现有MySQL/Redis/MinIO的网络与权限实测通过；Compose不重复声明生产存储服务。
4. 一个发布版本从网页和发布API调用成功，Run固定版本、执行身份与实际镜像。
5. Redis通知丢失、Runtime重启、归档失败、重复事件及工具结果未知均有故障验收。
6. 备份恢复与应用回滚有演练证据；不以清库/删表/清桶回滚。
7. 每个测试用PASS/FAIL/BLOCKED/NOT RUN/N/A，记录源码版本、环境、命令和证据。Mock与Live分别记账，不能合并为“全通过”。

未确定而影响上线的输入：真实业务API、可用模型凭据/预算、部署主机网络与资源、并发目标、敏感上下文采集和保留期、首个外部Agent。开发可用明确标注的工程fixture继续，但负责人必须在对应上线门槛前解决，不能自行猜测。
