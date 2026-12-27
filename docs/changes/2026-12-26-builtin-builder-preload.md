# 首页、Skill 与卡片创建助手的统一预注册

原先启动预加载只覆盖常规应用，内置助手目录只承担展示。卡片助手首次运行时，平台还可能新建工作区，逐个写入 15 个技能文件、禁用记忆标记和 AGENTS.md，然后发布工作区、注册定义。这些准备操作占用了首条消息的处理时间。

## 实现与边界

- 工作台在启动时保留常规应用预加载，另外启动一个共享的 `BuilderPreloader`。按每页 24 条扫描存在有效登录会话的成员与空间，只查询成员标识和角色，跳过禁用账号、失效和已撤销的登录。不会延长登录有效期。创建助手列表和个人默认模型接口也可以触发准备，覆盖新登录和切换模型。
- 已授权的个人默认模型优先。首页和启动预加载沿用平台配置的推荐模型。未配置推荐模型时可以使用唯一可选项。无法确认模型就跳过。相同租户、空间、用户与部署在 30 秒内合并后台任务，最多记录 512 项。使用现有有界执行器，任务被拒绝或预加载失败时，正式提交仍可按需准备。各助手单独处理失败。
- `BuilderRuntime` 负责生成与实际调用一致的定义。首页按工作台的文件能力准备，Skill 根据模型协议及附件能力确定提示词与工具，卡片使用空间允许的组件。注册只包含服务端定义和内置文件。附件、用户消息、生成内容和会话状态都不进入预注册。预注册不建会话，不调用模型。
- 三个助手都使用执行网关的内联定义文件，合并注册并校验返回内容，首次未命中也无需逐文件 PUT。普通应用、评测助手及业务附件仍走各自的原有流程。
- 发送时重新核实模型访问权和运行时目录。仅在租户、空间、成员、助手身份、模型与依赖版本、完整编译定义、运行时及网关注册代次匹配时复用回执。更换模型、白名单、提示词、技能或文件能力可能需要按需注册。缓存不会授权用户或复用聊天。正式提交和事件沿用[统一网关协议](../../studio-contracts/docs/gateway-event-socket.md)。

## 内置 ID 和调用入口

平台管理员可以通过 `GET /api/agent-builder/builtin` 读取 `agents`。该请求只展示目录。下表中的 `runtimeId` 对应平台代码里的内置定义，业务使用工作台接口发起操作。

| 助手 | 目录 id | 内置 runtimeId | 注册时机 | POST 路径 |
|---|---|---|---|---|
| 首页 Agent 创建 | `agent-builder` | `studio-internal-builder-v2` | 启动与工作台预加载 | `/api/agent-builder/sessions/{uuid}` |
| Skill 创建 | `skill-builder` | `studio-internal-skill-builder-v1` | 启动与工作台预加载 | `/api/skill-builder/generate` |
| 卡片设计 | `a2ui-builder` | `studio-internal-a2ui-builder-v1` | 启动与工作台预加载 | `/api/studio/a2ui/cards/generate` |
| 种子问题生成 | `evaluation-seed` | `studio-internal-eval-seed-v1` | 生成或扩写时 | `/api/eval/v1/generations` |
| 评测 | `evaluation` | `studio-internal-eval-judge-v1` | 运行评测任务时 | `/api/eval/v1/jobs` |

客户端使用现有工作台认证、防跨站校验和 `Idempotency-Key`。同一操作重试沿用原键及请求内容。模型部署 ID 取自当前空间的授权目录。下面的请求体按平台合同填写。

1. [首页命令](../../studio-contracts/schemas/agent-builder.v1.schema.json) 首轮使用新会话 UUID、`action=start`、`revision=0`、`mode=smart`、`builderDeploymentId` 和 `input`。按工作台文件能力传 `fileAccess`。续聊沿用会话，发送 `action=message`、最新 `revision` 和 `input`。
2. [Skill 生成](../../studio-contracts/schemas/skill-builder.v1.schema.json) 传 `deploymentId` 和 `input`，可附 `history` 与 `materials`。首页和 Skill 支持 `Accept: text/event-stream`。
3. [卡片设计](../../studio-contracts/schemas/a2ui-card-generation.v1.schema.json) 传 `deploymentId` 和 `scenario`。参考图先提取 `referenceBrief`，继续调整带上 `currentJsonl` 与 `instruction`。
4. [评测任务](../../studio-contracts/schemas/evaluation-agent.v1.schema.json) 的种子阶段传 `stage=seed`、`deployment_id`、`scenario`、`criteria`、`count` 和 `materials`。扩写时改用 `stage=expand` 并附 `confirmed_seeds=true` 和 `seeds`。使用已确认测试集启动评测，传 `suite_id`、`suite_version_id`、`candidate_version_id`、`judge_deployment_id`、`trials` 和 `confirmed_run_count`，按需附基线版本。

网关的 `agentId` 是当前范围和定义派生的 UUID，不能当作全局常量。平台内部由 `BuilderRuntime` 经 `ExecutionLinks.registerBuilder` 解析或注册，再以返回的 `officialAgentId` 创建独立会话。通过 `ExecutionLinks.send` 提交一次，`followTurn` 接管同一连接。断线仅续订，结束清理会话。业务前端无需提交网关 UUID，也不能直接连接底座。

## 验证与回退

运行 `BuilderIsolatedRuntimeTest`，覆盖有无文件能力、三个助手注册、首轮卡片、网关代次变化和异常事件。检查预加载没有聊天和提交，核对正式请求的操作序列。真实验证在已有登录空间使用默认模型，按平台请求号区分运行时目录、助手定义、创建会话、历史检查及清理。单独记录网关进入底座耗时、模型调用与平台接口总耗时。参考图视觉分析在卡片生成接口之前完成。

仅需更新平台服务，沿用支持内联定义的执行网关。无表结构和用户设置变更。回退时切回原平台制品，保留网关、配置及存量注册。内联定义使用独立的注册标识版本，旧版本可按原规则查找或重新准备。
