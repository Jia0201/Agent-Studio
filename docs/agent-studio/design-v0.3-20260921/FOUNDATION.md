# Agent Studio 底座设计 · 现有基础设施并入版

补充版本：v0.4 · 2026-09-22 · 设计提案，未实施

**施工入口已补充：[整体建设](IMPLEMENTATION-ENTRY.md)、[审计修正](IMPLEMENTATION-CORRECTIONS.md)、[工作包](WORK-PACKAGES.md)。** 租约、资产、事件顺序等细化以审计修正为准；先通过G0合同门槛，再分包实现。本稿不表示现有服务已经完成Agent接入。

配套：[元数据设计](METADATA.md) · [原技术架构](ARCHITECTURE.md) · [PRD](PRD.md)。本补充对存储选型、项目映射和数据所有权的描述优先于v0.3中的泛化提案；不改变V01–V16页面编号。

## 1. 本次确定的边界

**直接复用当前环境已配置的 MySQL、Redis、MinIO，不新建平行实例，不换数据库，不搬迁既有数据。** 本轮只核对源码和存储文档，没有连接实际服务、读取密钥或确认线上schema；“已有”指当前代码合同，实施时须核验已部署版本。

保留现有模型操场。**用户已确认页面继续使用React：沿用当前React/Vite工程，不更换前端框架，不再建设第二套前端，也不引入Next.js/SSR作为本次改造前提。** 新增AgentScope执行服务与Agent业务模块，并入现有身份、厂商目录、凭据、参数合同、资产和审计体系。用户同意Docker，不代表需要重新容器化现有数据库。新容器连接现有服务；不得自动启动同名数据库、Redis或MinIO覆盖当前服务。

| 层 | 决定 | 不做什么 |
|---|---|---|
| Web | 沿用React应用，增加Agent工作台 | 不推翻模型操场 |
| 控制面 | 沿用Fastify API、Drizzle迁移体系 | 不让Python再维护一套可编辑应用数据库 |
| 调度 | 沿用Node Worker/BullMQ，增加Agent任务消费者 | 不让旧模型Worker消费Agent任务 |
| Agent运行 | AgentScope 2.0 Python服务为建议路径 | 不重写ReAct、上下文压缩机制 |
| MySQL | 复用当前MYSQL_DATABASE，增量新增agent_*表 | 不复制公共模型、用户、项目空间 |
| Redis | 复用当前连接、逻辑DB、环境前缀 | 不改共享Redis全局策略，不清库 |
| MinIO | 复用当前私有studio桶和AssetStore | 不公开桶，不在本地磁盘保存正式唯一副本 |
| 记忆 | 首版以MySQL记忆元数据/小正文、MinIO大正文和检查点为持久层 | 不强制新增向量库、Mem0或ReMe服务 |

Python仍是实施建议，不是用户已排除Java。若改Java，需要重新验证框架适配；三种存储的复用约束不变。

## 2. 合并后的底座结构

```mermaid
flowchart TB
  UI[React：模型操场与Agent操场] --> API[现有Fastify API / 唯一控制面]
  API --> DB[(现有MySQL：旧表 + agent元数据)]
  API --> ASSET[现有AssetStore：扩展资源类别与归属]
  ASSET --> S3[(现有MinIO：studio私有桶)]
  DB --> OUT[Node Outbox调度模块]
  OUT --> R[(现有Redis：环境前缀不变)]
  R --> MW[原runs队列 / 模型Worker]
  R --> AW[新agent-runs队列 / Agent调度Worker]
  AW --> PY[Python AgentScope Runtime]
  PY --> INTERNAL[受保护内部API：版本 / 记忆 / 事件 / 资产]
  INTERNAL --> API
  PY --> MODEL[模型与决策操作适配器]
  PY --> TOOL[隔离Skills / MCP工具]
  MW --> MODEL
```

图中“内部API”是同一Fastify代码库中的模块，不是必须独立部署的第四个后端。Runtime不直接读写公共业务表，初版也不直接持有MySQL/Redis/MinIO管理员凭据。它持有短期内部身份，通过批量事件与资源接口接入，避免TypeScript/Python双方同时维护数据库结构。

## 3. 项目、账号与公共资源

### 3.1 项目空间映射

首版将产品“项目空间”映射到已有 `workspaces.id`；传输与表字段继续使用 `workspace_id`。不再新增语义重复的projects表。若以后确实需要一个workspace下多个项目，应另做产品决策和迁移，不能现在隐式套两层。

复用users、memberships、sessions。登录session不等于业务会话；Agent多轮会话使用business_sessions归属加agent_sessions扩展。

### 3.2 不扩大现有访问权限

当前provider/credential/deployment有owner_user_id，资产有account_id。复用workspace不代表同workspace成员自动可以使用他人的密钥或读资产。首版遵守现有所有者和成员权限；新Agent记录owner_user_id。共享资源是显式授权能力，不因“无多租户”而省略服务端鉴权。

公共目录对用户可见，但凭据不共享。Agent绑定已有模型配置及其版本，不复制一份厂商合同到前端。运行快照保留合同版本、最终解析值和哈希用于解释，不成为另一套可编辑目录。

服务发布必须固定执行身份和资源授权。网页操作者、API调用者、Runtime服务身份、实际使用的资源所有者分别记录；不得让发布接口通过代入某个user_id任意读取资产。

首版限定同workspace、同资源所有者；不开放跨账号共享。最小执行身份、grant与调用令牌合同见METADATA.md §8.1；Run的release、deployment、实际Runtime版本留痕见§5.1。授权撤销优先于冻结版本，不把旧权限快照当永久通行证。

## 4. Runtime与平台的分工

| 能力 | AgentScope负责 | 平台负责 |
|---|---|---|
| 执行循环 | Agent与Toolkit运行 | 配置编译、成员实例和预算边界 |
| 上下文 | 已有组装、压缩、卸载机制 | 编辑策略、采集实际请求、压缩差异与完整性标志 |
| 记忆 | 框架调用记忆能力的机制 | 持久适配、workspace/会话范围、版本、读写审计 |
| Skills/MCP | 已适配资源的实际使用 | 文件/连接管理、版本、允许列表、隔离策略 |
| 模型 | 经验证的模型适配接口 | 公共目录、账号连接、参数合同、凭据与调用记录 |
| 观测 | 原生事件/中间件 | 标准化、补充采集、MySQL索引、MinIO快照、重放 |
| 发布 | 运行指定对象 | 不可变版本、镜像引用、路由、部署状态和回滚 |

**需要实现并验证平台持久化适配器**，不能因为AgentScope有memory模块就声称它原生直接写当前MySQL表。首版结构化记忆可按明确键、标签、范围和文本条件检索；这不等于语义向量检索。若业务依赖语义召回，先评估数据量、检索质量和可选索引方案，再批准新增基础设施，不能暗中加入另一套服务。

## 5. 一次运行的完整数据流

1. API验身份、workspace和资源所有权；解析草稿/发布版本、模型配置版本、Skill/MCP版本，校验参数。
2. 生成启动快照。小定义存MySQL；大资源已有MinIO引用，必须ready。新大快照先作为pending资产归档，ready后才能将Run标为可调度。
3. 同一MySQL事务写agent_runs与agent_outbox。客户端得到run_id，而不是等待所有模型完成。
4. Node投递agent-runs队列。队列任务只带run/dispatch身份，不带密钥、完整上下文或Skill正文。
5. Agent调度Worker持有数据库租约，调用Runtime。Runtime以run_id+dispatch_revision幂等启动；重复请求返回同一执行身份。
6. Runtime获得冻结配置和按scope限定的资源访问，创建多个成员实例。模型、Skills、MCP和上下文/记忆操作分别产生事件。
7. 事件批量发给内部API，持久化到agent_events/agent_spans。大上下文正文通过AssetStore归档MinIO，表内只保存asset_id、哈希和完整性信息。
8. SSE依据MySQL持久事件游标读取/重放；Redis通知只用于降低查询延迟，不作为唯一事件来源。
9. Run终态、模型用量、业务副作用结果、资产归档状态分别记录。模型成功但归档失败只补归档，不再次调用模型。

## 6. Redis并入策略

使用现有REDIS_HOST/PORT/DB/TLS与REDIS_KEY_PREFIX配置，不在设计中抄写地址或密码。当前代码对DB范围及 `ai-studio:dev/test/prod` 前缀有校验；产品改名不强制改存储前缀。

| 用途 | 提案 | 可恢复来源 |
|---|---|---|
| 原模型任务 | 保留Queue('runs') | 原runs/attempts/outbox_events |
| Agent任务 | 增加Queue('agent-runs')，prefix仍用REDIS_KEY_PREFIX | agent_runs/agent_outbox |
| 配置缓存 | `<prefix>:agent:cfg:<workspace>:<version>:<hash>` | MySQL不可变版本 |
| 短期心跳提示 | `<prefix>:agent:heartbeat:<run>` | 数据库租约与Runtime对账 |
| SSE唤醒通知 | `<prefix>:agent:notify:<run>` | agent_events，通知丢失可重新查询 |
| 临时限流 | `<prefix>:agent:rate:<scope>:<window>` | 过期窗口；不是费用总账 |

表中的自定义key不用于手工读写BullMQ内部key。jobId使用agent_outbox的UUID；重试策略与旧Worker分开。TTL必须分类配置：配置缓存可淘汰；心跳提示失效需对账；队列本体由BullMQ管理，禁止统一EXPIRE。

可靠执行租约以MySQL中的lease_epoch/lease_until为准，Redis锁不是唯一防重保证。Redis重启后可以重投“确认尚未开始”的任务；已提交且上游结果未知的副作用不自动重做。共享Redis的maxmemory、持久化、连接容量和ACL需要上线前只读审计；不默认调整全局设置。

## 7. MinIO并入策略

保留当前 `studio` 私有桶、已有对象Key、同源后端鉴权代理与Range读取。当前不是预签名GET方案；本补充不要求切换签名URL或修改桶CORS。

继续使用：

```text
{environment}/accounts/{accountId}/sessions/{businessSessionId}/{YYYY-MM-DD}/{category}/{assetId}.{ext}
```

在MySQL中关联workspace、Agent应用、Run、Span，不为了增加Agent语义改写已有对象路径。新增category建议 `agent_configs`、`agent_contexts`、`agent_skills`、`agent_memory`、`agent_checkpoints`、`agent_reports`；均在当前category列长度内，但仍需同步更新服务端枚举、MIME校验、访问策略、配额、UI分类，不能只把字符串写进表。

Skill资源也建立持久business_session作为资产归属，不复用登录session，不凭空捏造模型run/attempt。项目级资源的会话由创建者持有；共享与发布使用另外的资源授权，不能把accountId设为workspaceId绕过现有校验。

资源内容由API代理读取；Runtime通过受保护的内部资产接口获取。大文件流式处理，内容hash用于校验，不跨账号自动去重。归档状态沿用pending/uploading/ready及失败恢复机制，新增元数据引用只有ready才可使用。

MySQL和MinIO无跨系统事务：写对象成功但数据库更新失败，通过已记录Key/大小/SHA-256对账；不能“无记录直接ready”。清理遵循精确引用与保留期，禁止清桶、FLUSHDB或递归删除共享前缀。

## 8. Docker和运维并入

Compose仅增加或容器化Web/API/Worker/Runtime等应用服务，通过环境注入指向现有三种基础设施。现有服务如果已经由Compose管理，应接入原网络而不是重复创建。外部基础设施的实际地址、证书、网络路径、资源容量实施时验证；不读取或复制真实密钥到文档。

执行Skill脚本时需要单独受限沙箱。Runtime容器不等于安全沙箱；API/Runtime不默认挂宿主Docker socket。框架工作目录只是受控缓存：检查点/Skill归档/长期记忆正式内容进入已有持久层。

连接池总量=API实例数×池大小+Worker实例数×池大小+迁移/运维余量；Python首版通过内部API，不额外直接开一套数据库池。不能因新增服务把现有数据库连接耗尽。

## 9. 交付与验收顺序

1. 只读核对已部署schema、迁移历史、队列前缀、桶配置和授权；本轮尚未做。
2. 按METADATA.md新增Agent表和必要扩展，禁止改旧模型表含义；采用现有Drizzle迁移链。
3. 打通一个Agent启动→一次模型→一次工具→上下文快照→记忆写入→结果读取的完整链路。
4. 验证多成员、多模型、热更新冻结、跨账号/跨workspace拒绝、幂等与故障对账。
5. 验证Redis丢失可恢复待调度项，MinIO失败不重复模型调用，Runtime重启不混用版本。
6. 完成Docker应用服务部署与已有基础设施连通测试，不把“有连接字符串”当验收通过。

验收硬条件：旧模型操场请求/历史/资产不回归；新任务不会被旧Worker误消费；无新增必需数据库/缓存/对象存储实例；没有修改共享Redis全局设置或MinIO桶策略。

## 10. 本轮依据

已读取的代码和说明：[schema.ts](../../studio/packages/database/schema.ts)、[prompt-schema.ts](../../studio/packages/database/prompt-schema.ts)、[数据库连接](../../studio/packages/database/index.ts)、[环境合同](../../studio/packages/domain/env.ts)、[Worker](../../studio/apps/worker/engine.ts)、[存储说明](../../studio/docs/STORAGE.md)。这是源码级设计核对，不是现网状态证明。
