# Agent Studio · 技术架构与软件设计

版本：v0.3 · 2026-09-21 · 设计评审稿，非已实现说明

**2026-09-22补充：** 前端确定使用现有React/Vite；MySQL、Redis、MinIO直接复用当前实例/环境配置。具体底座、现有表映射和元数据增量以 [FOUNDATION.md](FOUNDATION.md) / [METADATA.md](METADATA.md) 的v0.4补充为准。本文§9逻辑表不是对当前schema的精确映射，不应直接据此创建重复projects或重用旧deployments/runs。原Canva架构图尚未同步此细化。

配套：[PRD](PRD.md) · [需求—原型映射](TRACEABILITY.md) · [架构图阅读页](architecture-gallery.html) · [交付入口](README.md)

## 1. 设计结论与证据边界

Agent Studio 保留独立模型操场，增加配置驱动的 Agent 操场。两者共享模型厂商、凭据和资源基础设施，但产品工作流分开。Agent 操场包含多个成员、按角色绑定的模型、多个 Skills/MCP、上下文与记忆检查、外部 Agent 接入和版本发布。

建议沿用 React + Fastify + Node Worker，把 AgentScope 2.0 封装成 Python 执行服务。允许 Docker/Compose 部署。平台管理定义、版本、项目边界和可观测数据；AgentScope 承担实际 Agent 运行机制，不另造一套 ReAct、上下文压缩和长期记忆算法。

### 1.1 已确认事实

- 用户确认采用 AgentScope、项目空间、多 Agent、Docker、模型操场独立、无新增商业多租户体系。
- 当前本地 Studio 文档与代码显示 React/Vite、Fastify、Node Worker、Redis/BullMQ、MySQL、私有对象存储，不是只有 React 前端。
- 本地审阅的 AgentScope Python 源码版本是 **2.0.8**。存在 ReAct Agent、Toolkit、Skills/MCP、上下文处理、事件、追踪中间件、记忆扩展和工作区相关机制。
- 已有模型参数设计包含后端参数合同和继承/厂商默认/自定义语义。应复用合同，而不是给所有模型硬塞 temperature、top-p、top-k。
- Jev 文档描述的是以 state/questions 输入返回结构化判断的接口，不是通用文本生成 API，不应冒充 OpenAI Chat Completions。

### 1.2 本稿提出的设计，不代表框架原生已全部实现

- Python 为建议首选语言；若选择 Java，需要重新核对该实现的能力和扩展点，不能把 Python 的审阅结论直接迁移过去。
- 平台配置编译器、项目权限、版本冻结、逐调用快照、增强外部接入协议、发布状态是平台需要补建的部分。
- AgentScope 单个 Agent 构造入口有一个主模型；平台“多模型”通过多成员、角色节点及受支持的扩展实现，不等于随意往原生构造器传一个模型数组。
- 独立压缩模型、准确的最终请求采集点、暂停恢复和多成员故障恢复，必须先做源码级小验证；不能仅凭 UI 控件承诺可用。
- 原型的订单、模型名、概率、耗时、测试分数均是展示数据；本轮未执行真实模型、业务工具或集成测试。

## 2. 架构图目录

图中文字以“建议”“可选”标注未决设计；连接线表示职责与数据流，不表示部署时所有模块必须拆成独立进程。

| 编号 | 视图 | 主要回答的问题 | 对应原型 |
|---|---|---|---|
| A01 | [系统边界](diagrams/A01-system-context.svg) | 谁使用平台，平台与外部系统的边界在哪里 | V01、V12、V13 |
| A02 | [服务分层](diagrams/A02-containers.svg) | 控制面、执行面、数据面如何分工 | V03–V16 |
| A03 | [多 Agent 执行](diagrams/A03-multi-agent.svg) | 不同成员、模型、工具如何协作 | V03–V05 |
| A04 | [上下文与记忆](diagrams/A04-context-memory.svg) | 实际发给模型什么，记忆如何参与 | V08、V09 |
| A05 | [可观测链路](diagrams/A05-observability.svg) | 怎样收集、关联、持久化和重放真实事件 | V07、V08、V13 |
| A06 | [逻辑数据关系](diagrams/A06-data-model.svg) | 配置、运行、资源、快照如何关联 | V01–V16 |
| A07 | [Docker 部署](diagrams/A07-docker.svg) | 服务、存储、网络、执行隔离如何部署 | V15、V16 |
| A08 | [生命周期](diagrams/A08-lifecycle.svg) | 定义版本、服务部署、运行状态如何区分 | V05、V15 |

## 3. 组件职责与可信边界

### 3.1 Web：React 产品界面

保留模型操场；新增应用编排、配置表单、网页/手机模拟对话、调用树、上下文检查、记忆操作、测试、发布。界面只编辑定义、发起命令、读取真实投影，不在浏览器执行 Agent，也不推断不存在的调用事件。

模型、参数合同、能力、工具 schema 来自后端；前端不维护另一套厂商模型常量。组件须区分未提供、尚未到达、已过期、已脱敏和真的为空。权限校验不能只靠隐藏按钮。

### 3.2 Fastify：控制面

职责：项目与资源归属、配置 CRUD、草稿并发版本、编译校验、发布指针、运行命令、外部连接登记、事件鉴权、查询和 SSE。

首版可以把配置管理、事件接收、查询投影放同一个 API 部署单元，通过模块边界隔离。没有必要先拆十几个微服务。数据库事务不能跨模型网络请求长时间占用。

### 3.3 Node Worker：调度，不替代 AgentScope

继续消费已有 BullMQ。创建或领取 Run 后，携带内部身份和幂等键调用 Python Runtime 的受保护 HTTP 接口。负责调度重试、租约、失联对账、资产归档等后台任务。

不要求 Python 读取 BullMQ 的私有 Redis 数据结构；避免 Node 与 Python 各自运行一套互相竞争的执行状态机。Run 真正开始、等待、完成等状态以运行端确认事件为依据。

### 3.4 Python Agent Runtime：执行面

职责：把不可变应用快照编译为 AgentScope 对象，创建本次运行的成员实例，执行协作模板与 ReAct 循环，接入 Toolkit、Skills、MCP、记忆、上下文策略，报告事件。

平台定义是发布事实来源。首版不同时启用 AgentScope 自带 App 配置存储作为第二个可独立修改的配置中心。如果后续复用其服务端，应写明平台 application/member/session ID 到框架 ID 的映射与单向同步规则。

单 Agent 是成员数为 1 的特例。一个成员定义可以在同一 Run 中产生多个实例，必须区分 member_definition_id 和 agent_instance_id。

### 3.5 模型与操作适配层

逻辑上统一“合同校验、凭据解析、操作映射、调用记录”，部署上不强制每个 token 经由 Node/Python 来回转发。M0 阶段在以下两种路径中确定每类调用的唯一负责方：

1. 复用现有服务端模型网关：Python 使用内部客户端，网关维护厂商请求与参数映射；网关必须完整支持需要的流、工具调用和错误语义。
2. 运行端使用 AgentScope 原生模型适配器：平台提供只读模型合同/密钥解析服务，Python 捕获最终请求与原始响应事件；避免重复实现另一套厂商目录。

优先复用已可靠工作的路径；不可在同一次调用中两层都重试、都计费、都统计为独立成功。工具调用模型、视觉模型、图片/视频操作、决策接口分别适配，URL 不能简单统一为一个 `/chat/completions`。

## 4. 配置驱动的应用定义与编译

### 4.1 应用版本结构

建议定义包含：schema_version、project_id、application_id、version_id、业务目标、协作模板、成员定义、显式节点/边、资源版本绑定、预算、错误策略、记忆策略、输入输出 schema。

每个成员包含：稳定 member_key、角色/名称、system_prompt、模型角色绑定、Skill 版本集合、MCP 服务及工具允许列表、上下文策略、记忆范围、最大执行轮数、超时和工具执行策略。

模型角色可为主推理、汇总、决策、回退；压缩模型仅在适配路径经验证后启用。不同角色可同模型，也可不同模型。每种角色的参数合同独立校验，不能以“厂商兼容”代替具体模型/操作/模式兼容。

### 4.2 参数合并与生效

优先顺序建议：本次运行显式覆盖 → 成员角色配置 → 项目模型配置 → 厂商默认。每层必须携带 inherit/provider_default/custom 模式，provider_default 表示到此停止继承并从请求中省略字段，而不是继续拿上层值。

`0`、`false`、空字符串分别按字段合同处理，不能用真假判断统一抹掉。系统提示词有自己的继承与清空语义；清空不是未设置。参数还必须受模型操作、推理模式与版本约束。不支持项要服务端拒绝或明确过滤并记录原因，不能静默“看起来已经设置”。

最终请求快照记录解析后的模型、参数来源和实际上送的值；界面配置值不等于已经发送值。

### 4.3 编译流程

解析定义 → 校验项目权限和资源可用性 → 解析并固定资源版本 → 校验模型/工具/上下文合同 → 验证协作图（入口、出口、循环限制、汇总策略）→ 生成不可变启动快照与 hash → 构造 AgentScope 对象 → 开始 Run。

定义不允许包含任意 Python/Java 代码或任意模块导入。网页配置只能选择平台支持的组件和已登记资源。定制代码以受审查插件/外部 Agent/隔离 Skill 脚本接入，而不是保存一段文本后在 API 进程 eval。

### 4.4 热更新规则

编辑只更新草稿。保存后产生新的资源/应用修订，新的调试 Run 可选择最新草稿；已启动 Run 保留自己的启动快照。发布版本固定提示词、Skill 内容、模型合同、MCP schema 与镜像引用。

用户可显式从检查点创建新 Run 验证修改，不把正在执行一半的旧版本静默替换。多成员系统要整体固定引用，避免协调 Agent 用 v3、子 Agent 读取到刚更新的 v4。

## 5. 多 Agent 执行与恢复

### 5.1 首批协作模板

主从委派、顺序执行、并行汇总三种模板覆盖初始场景；成员仍可分别编辑模型、提示词、Skills/MCP。框架层是否直接复用邀请/消息机制，由 M0 验证决定。不能只画自由连线，就承诺任意循环和动态拓扑已可运行。

委派至少记录 caller_instance、callee_instance、task_input_ref、parent_span、委派结果、错误和耗时。并行汇总定义 all_required / allow_partial / fail_fast 等策略；并行分支之间不自动共享完整上下文。

### 5.2 生命周期

Run 建议状态：queued、running、waiting_input、waiting_tool_confirmation、cancel_requested、succeeded、failed、cancelled、timed_out、unknown。原型将两个 waiting 状态合并展示，但数据库与事件保留原因。

成员失败不必直接把整个 Run 标成失败，由冻结的汇总策略决定。超时和预算由 Runtime/调度端执行，不依靠前端倒计时。用量缺失显示未知，不能记为零。多模型并发预算应有预留与结算，仍需提示厂商最终费用可能延后且有估算误差。

### 5.3 幂等与崩溃恢复

创建 Run、调度请求、外部业务副作用分别使用独立幂等键。队列至少一次投递不等于业务工具 exactly-once。对创建订单/退款等操作，优先使用业务系统幂等接口；连接中断后未确认是否成功的操作标成未知并对账，不盲目重试。

检查点保存序列化会话状态、成员实例关系、消息边界、资源版本和已完成工具引用；框架状态是否可跨进程完整恢复需实测。不能序列化活跃 socket/生成器并假设可恢复。首版允许明确“此中断只能从安全节点重新开始”，比虚假承诺任意 token 恢复更可靠。

## 6. Skills 与 MCP

Skill 分为指令内容、附属资源、可执行脚本。版本保留 manifest、文件哈希、来源、适用范围。平台能编辑、比较、禁用和绑定 Skill，但文件系统只暴露项目允许目录；不能借 Skill 管理页面浏览任意服务器路径。

指令型 Skill 记录发现、选择、加载、注入；执行型 Skill 还记录脚本版本、输入、退出码、标准输出/错误引用和产物。仅挂载不等于执行，不能所有 Skill 都展示“已使用”。

MCP 连接保存传输类型、地址、认证引用、健康状态；工具发现快照版本化。Agent 绑定工具允许列表，可配置超时、重试和需要执行前确认的工具。MCP schema 变化要提示重新校验发布引用，不静默增加新权限。

执行前确认是可选风险控制，不是组织审批流程。只有需要的工具触发，页面显示具体操作与参数，确认有超时和取消路径；无审批中心一级菜单。

## 7. 上下文与记忆：复用机制，补齐可观测性

### 7.1 框架复用边界

优先复用 AgentScope 上下文窗口管理、压缩、工具结果卸载和记忆扩展。平台提供策略编辑、模型窗口数据、命名空间、持久化选择、采集与审计，不复制框架内部算法。

本地 ContextConfig 可见触发比例、保留比例、缓冲比例、压缩提示词/摘要结构、工具结果长度、回退裁剪等配置。但具体默认值不是产品保证，需按选定模型和版本验证。框架已有 ReMe/Mem0 等扩展不等于必须同时部署它们；首版选一个后端，保留接口。

### 7.2 四类信息不要混在一起

1. 会话历史：用户与模型/工具交互记录。
2. 当前模型请求上下文：这一调用真正发送的消息、系统指令、工具定义和附件引用。
3. 长期记忆：跨调用或跨会话保存的内容，有命名空间和版本。
4. 压缩摘要/卸载内容：窗口管理产物，不自动等同长期记忆。

### 7.3 一次调用必须能追溯

保存 model_call_id；组装材料来源；记忆候选列表（如果后端提供）；实际选择与注入条目；压缩前后引用、触发原因和摘要；最终厂商请求；模型有效参数与合同版本；完整性/截断/脱敏信息。

适配器可能把 system 转换为其他字段、修改 tools 或过滤参数，因此最终请求捕获必须在发送前的适配边界；不能只记录 UI 表单或 Agent 内部消息对象就叫“实际请求”。

原始供应商返回的 reasoning/解释字段若存在，可按权限展示并标注来源；不承诺读取模型隐藏内部思维，也不根据最终答案反向生成“思考过程”。MCP 选择理由只有运行时确实输出或确定性路由规则留下证据时才展示。

### 7.4 隔离与并发

namespace 至少包含 project_id、scope 类型、scope_id，可按策略增加 member_key。范围可选会话、应用、项目共享；默认采用较窄范围。检索和写入必须先做服务端权限过滤，不能查完再在界面隐藏。

同一记忆条目多成员写入采用 revision/CAS 或明确合并策略，记录写入者与来源 Run。手工修改产生新 revision；已冻结运行引用仍可解释旧内容。删除/保留策略需同时覆盖记忆后端、对象快照和索引。

## 8. 事件、Trace 与数据完整性

### 8.1 平台事件合同（提案）

统一信封字段：schema_version、event_id、event_type、project_id、run_id、agent_instance_id、span_id、parent_span_id、causal_links、source、source_seq、occurred_at、received_at、payload_ref/小 payload、completeness。

project_id 由连接身份绑定，不能只相信客户端上传。source_seq 只保证单来源顺序；多来源不能用时间戳硬猜全局因果。服务器分配 ingest_seq 用于稳定分页和 SSE 重放。去重键建议为 source_connection_id + run_id + event_id。

事件族：run.*、agent.*、model.*、tool.*、skill.*、memory.*、context.*、deployment.*。业务终态和大对象落库失败需分别表达。一次外部模型成功而图片归档失败，不应重发付费模型调用。

### 8.2 框架事件映射

复用 AgentScope Reply/ModelCall/ToolCall/ToolResult、Interrupt、用户确认等事件；OTel 中间件作为跨服务追踪补充。本地源码提示压缩调用并非自动包含在普通 model call events 中，必须验证并补采压缩模型耗时与用量，防止“账单有费用、平台看不到调用”。

补采点还包括 Skill 实际加载、记忆注入、委派关系和最终厂商 payload；先验证扩展点，再决定 middleware/hook/adapter wrapper，不靠前端合成事件。

### 8.3 持久化与读取

配置/Run 创建采用数据库事务 + outbox，防止数据库成功而队列未投递。运行事件以批次持久化并确认；如接收端失败，运行端使用有界持久缓冲/重试，不能无限内存积累。是否允许“采集失败但业务继续”须由项目策略明确，不能无声丢失。

SSE 推送在持久化后发生，支持 Last-Event-ID。慢消费者可合并文本增量通知，但最终正文和事件结束必须可读回；页面断开不取消 Run。

外部基础接入只显示输入输出、耗时、状态等可获得数据。增强接入对每个字段声明支持/未提供/部分，平台不伪造内部上下文、记忆或工具使用。

## 9. 数据设计与数据库改造边界

以下是逻辑表提案，执行会话应先核对现有 schema，再采用复用或新增；本轮不执行 DDL。

| 实体 | 关键字段/约束 | 存储与注意点 |
|---|---|---|
| project | id、name、archived_at | 隔离边界，不新增商业 tenant 体系 |
| application | project_id、name、source、current_draft_revision | 编辑使用乐观锁 |
| application_version | application_id、version、definition_json、schema_version、hash、status | 已发布不可变，唯一应用+版本 |
| member_definition / resource_binding | version_id、member_key、model_role、resource_version_id | 小规模定义可存 JSON，但引用可校验和查询 |
| resource / resource_version | project_id、type、revision、manifest、content_hash、object_ref | Skill/MCP配置及 schema、提示词等分别版本化 |
| provider_catalog / model_catalog | 公共定义、操作、端点策略、参数合同、能力、文档核验版本 | 数据库维护，普通用户不可改公共合同 |
| project_provider / credential_ref | 目录引用或自定义、project_id、配置、密钥引用 | 公共厂商接入后才进入用户已配置列表 |
| run | project_id、application_version_id、snapshot_ref、idempotency_key、status、timestamps | 建议索引项目+创建时间、项目+状态 |
| agent_instance | run_id、member_key、parent_instance_id、state_ref | 一个成员可有多实例 |
| span / event | run_id、instance_id、parent_id、event_id、source_seq、ingest_seq、payload_ref | 唯一去重键；run+ingest_seq分页 |
| context_snapshot | model_call_id、stage、content_ref、hash、completeness | 大内容存对象，不塞普通列表接口 |
| memory_operation | run_id、span_id、namespace、item_id、revision、operation、content_ref | 区分检索/注入/写入 |
| deployment | app_version_id、runtime_image_digest、env_binding、route、desired/observed_status | 发布定义与部署事实分开 |
| external_connection | project_id、protocol、capabilities、endpoint、credential_ref、health | 支持能力必须经探测确认 |
| test_suite_version / evaluation_run | 样本版本、评测规则版本、候选版本、运行引用 | 重复测试不能漂移题集 |
| outbox / execution_lease | 事务消息、幂等键、租约版本、重试时间 | 限重试与对账，非日志垃圾桶 |

优先在现有模型目录和凭据表增加必要引用，不将公共模型全部复制到每个项目中。用户只配置凭据/端点实例与启用模型；公共能力来自目录版本，自定义模型可以拥有自定义合同并明确来源。

迁移采用新增字段/表→回填→兼容读取→切换写入→确认后清理的增量流程。保留旧模型操场历史与配置关联；不得用新应用模型覆盖原来的实验/对话数据。先备份并演练回滚，不将迁移成功等同于请求兼容。

## 10. 接口草案

路径仅为设计示例，不表示现有接口已存在。外部接口统一认证、项目校验、错误码与 request_id。

| 接口 | 目的 | 关键语义 |
|---|---|---|
| GET/POST /api/projects/:p/applications | 列表/创建 | 创建幂等，默认草稿 |
| PATCH /api/applications/:id/draft | 修改草稿 | If-Match/revision冲突返回409 |
| POST /api/applications/:id/validate | 检查定义 | 不默认执行付费调用 |
| POST /api/applications/:id/runs | 调试运行 | 参数覆盖+幂等键，返回202和run_id |
| GET /api/runs/:id/events | SSE/事件查询 | Last-Event-ID、分页、完整性 |
| GET /api/model-calls/:id/context | 上下文详情 | 分层加载、受权限约束 |
| POST /api/runs/:id/cancel | 请求取消 | 返回取消请求，不伪报已取消 |
| POST /api/tool-calls/:id/confirmation | 工具执行前确认 | 一次性令牌、参数hash、超时 |
| POST /api/applications/:id/versions | 冻结版本 | 校验、内容hash、资源版本 |
| POST /api/deployments | 发布到环境 | 镜像digest、版本、环境绑定 |
| POST /api/external-connections/:id/events | 外部增强上报 | 签名/令牌、schema、限流、去重 |
| POST /internal/runs/:id/start | Worker→Runtime | 内网认证、幂等、冻结快照引用 |

模型流式文本和内部事件不能混成不分类型的一串字符串。错误结构包含 code、stage、retryable、upstream_request_id、safe_message；密钥、完整授权头不进入错误响应。

## 11. 外部 Agent 接入分级

基础级：登记 API、认证、输入输出 schema、同步或异步模式、超时；平台观察请求/响应/耗时/错误。无法观察内部决策时明确显示不可观测。

增强级：连接方实现平台事件合同，关联 run/span，按能力提供模型调用、工具、上下文与记忆引用。允许部分实现，能力检测结果显示在 V13。普通 OpenAI 兼容对话接口不自动等于增强 Agent 协议。

控制级：在增强级之外，单独声明并验证取消、暂停、继续等控制能力；不能从“支持调用”推导“支持恢复”。协议适配可扩展，但第一版不承诺自动适配全部高低码产品。

外部连接凭据只能写入自身绑定项目；事件内容按不可信数据处理，不能成为平台运行指令。对远程 URL 做协议、DNS/IP和重定向校验，避免任意内部服务探测。

## 12. Jev 决策节点

按已审阅文档，独立适配 `/v1/systemone`，输入 state 与 questions，接收 Choice、Score、Noul 类型答案；模型版本、原始结果、分布/置信信息和 usage 原样留存。不要复用聊天框接口字段猜测其协议。

适合先验证意图路由或有限分支判定；不负责自由文本回复，不把“置信度”当正确率。阈值以项目测试集校准。低于阈值、答案越界、超时、无法判断必须有澄清/规则/其他模型回退分支。涉及精确算数、日期比较、计数等任务优先确定性代码。

发送最小必要状态，避免把所有记忆和敏感业务数据默认传给决策服务。国内可达性、数据地域、付费与 SLA 尚未验证，不能写进首版必达依赖。

## 13. Docker 发布、版本与安全

### 13.1 部署单元

建议 Compose 起步：HTTPS入口/静态Web、API、Worker、Python Runtime；Redis、MySQL、对象存储和记忆后端可托管或独立带持久卷的容器。没有首版强制 Kubernetes 或每 Agent 一个容器的要求。

一个应用发布记录引用应用版本+资源快照+runtime image digest+环境绑定。修改提示词/Skills不应强制重建运行时镜像；修改依赖或可执行插件需要新镜像/隔离包。密钥从环境安全注入或密钥服务读取，不打进镜像和导出包。

### 13.2 发布与回滚

校验 → 生成不可变版本 → 创建部署 → 健康检查/冒烟 → 切换新请求路由。回滚切换到旧部署/版本，默认只影响新 Run；正在执行的 Run 继续旧快照或显式排空。回滚不能撤销已经发生的业务副作用。

desired_status 和 observed_status 分开。已发布、健康、正在运行是三个不同事实。发布失败保留失败阶段与错误，不能把空白页面叫“已上线”。

### 13.3 最小安全边界

非特权容器、服务内网、出站白名单、受控脚本目录、CPU/内存/时间限制。默认不把宿主 Docker socket 挂到 API/Agent 容器；确需动态执行池，使用专门受限执行服务。MCP和Skill输出是不可信数据，不得越权修改系统策略。

数据库连接池按 API+Worker+Runtime+迁移/管理余量总预算配置。大上下文和文件放私有对象存储，短时访问链接受项目权限保护。建立日志/快照/附件保留期、备份与删除流程。

## 14. 测试、质量与最小落地顺序

不在没有硬件、并发量、模型延迟和数据体积的情况下承诺性能数字。测试需区分平台耗时与厂商耗时，并给出运行环境和样本量。

| 阶段 | 要验证/交付的闭环 | 退出条件 |
|---|---|---|
| M0 框架契约验证 | AgentScope模型调用、工具、Skills、上下文压缩、记忆、事件、取消；模型适配路径选择 | 每个UI能力找到真实扩展点；不支持项形成明确限制；压缩调用可观测 |
| M1 业务可运行 | 一个售后样例，协调+订单+知识成员，多模型/多工具，实际上下文检查 | V03–V11相关AC通过；并行/超时/部分失败不串状态；业务结果可由工具证据解释 |
| M2 可交付 | 测试集、冻结版本、Docker部署、入口调用、回滚、项目隔离 | V14–V16 AC通过；新旧Run版本不混用；密钥不进入快照 |
| M3 可扩展 | 外部基础/增强接入；可选Jev决策；热更新与故障恢复强化 | 不伪造第三方内部链路；候选决策对比有真实测试数据 |

必测负例：temperature=0；不支持top-k；系统提示词清空；工具schema变化；Skill被禁用；两个项目同名记忆；并行写冲突；重复事件；SSE断线；Runtime重启；模型成功但归档失败；退款工具响应未知；取消与完成竞态；公共目录升级但历史运行仍可解释。

业务演示需记录：输入 → 决策 → 委派 → 查询订单/知识 → 工具证据 → 回复 → 记忆变化 → 固定版本测试 → 发布调用。不能只演示空菜单和预填成功结果。

## 15. 待确认决定

1. Python 或 Java：本稿以已审阅 Python 2.0.8设计，建议先采用Python。
2. 首个真实业务场景与可使用的业务 API，示例售后场景尚不是客户需求。
3. 记忆后端、默认范围与保留期；敏感上下文是否允许保存完整正文。
4. 执行环境网络与资源限制、目标并发/Run体积；决定容量，不猜数据。
5. 首个外部 Agent 产品及接入协议样例；决定增强接口适配优先级。
6. Jev在部署地域的可用性与数据处理要求；未验证前不做唯一决策依赖。

## 16. 证据索引与核验方式

以下本地文件为本轮读取的源码/文档快照，不等于这些能力已在当前 Studio 集成或测试：

- [Studio实现说明](../../studio/docs/IMPLEMENTATION.md)、[存储设计](../../studio/docs/STORAGE.md)、[模型参数合同](../../studio/docs/MODEL-PARAMETERS.md)。
- [AgentScope版本](../../../agentScope/agentscope/src/agentscope/_version.py)、[功能说明](../../../agentScope/agentscope/README_zh.md)。
- [Agent配置](../../../agentScope/agentscope/src/agentscope/agent/_config.py)、[Agent执行与上下文实现](../../../agentScope/agentscope/src/agentscope/agent/_agent.py)。
- [事件定义](../../../agentScope/agentscope/src/agentscope/event/_event.py)、[追踪中间件](../../../agentScope/agentscope/src/agentscope/middleware/_tracing/_trace.py)。
- [Agent配置schema](../../../agentScope/agentscope/src/agentscope/app/_router/_schema/_agent.py)、[邀请协作实现](../../../agentScope/agentscope/src/agentscope/app/_tool/_agent_invite.py)。
- [Jev官方介绍](https://docs.typesafe.ai/introduction)、[API合同](https://docs.typesafe.ai/api)、[置信度说明](https://docs.typesafe.ai/confidence)、[Jev 1.13能力边界](https://docs.typesafe.ai/model-jaggedness/jev-1.13)。这些只支持接口和公开限制判断，不支持本平台性能、准确率或国内可达性结论。

交付状态：本稿、原型与图均为设计文件。本轮未修改业务源码、执行数据库迁移、部署服务或调用付费模型做验证。
