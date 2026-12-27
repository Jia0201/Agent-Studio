# studio-contracts

工作台列表默认每页 12 条，可选 12、24、48。调整每页数量时回到首屏并清除旧游标。页码列表用 `page` 和 `pageSize`，提示词模板与[附件库](docs/asset-analysis-v1.md)用 `limit`（默认 12，范围 1 到 100）和上一页返回的 `nextCursor` 作为 `cursor`。

`/api/studio/resource-entry` 预取 Skills、MCP 各自的第一页，返回的 `items` 最多 12 条，`total` 为各自可见总数。[Skills](typescript/skill-workspace.ts) 与[模型管理](docs/deployment-directory.md)兼容显式传入的 10、20、50、100 条参数。无参全量目录及后台批量读取不受页面条数限制。

[Agent 操场列表](docs/agent-directory.md)支持分页、按名称或业务目标搜索、按名称或更新时间排序。应用列表还可按来源和发布状态筛选。

2026-12-22 [AI 对话首页与智能体验列表](docs/experience-directory.md)支持按名称和发布状态筛选后分页。

2026-12-20 新增[卡片库、草稿和空间发布](docs/a2ui-card-library.md)，覆盖名称搜索、分类和状态筛选、分页与可用版本。

2026-12-19 新增[卡片设计助手与单卡视觉扩展](docs/a2ui-card-generation.md)，包含生成、修改、只读核对和跨端图表数据。

Agent 操场和 Agent 广场的[历史会话](docs/agent-debug-sessions.md)支持分页、最近一轮链路标识和会话软删除。个人调试和当前发布版本的广场会话分别查询。[个人 Debug 执行详情](docs/debug-execution-details.md)定义模型、工具和成员事件的可选正文、读取范围及兼容规则。

工作台的[评测访问与链路导入](docs/evaluation-access.md)和[观测签名读取](docs/observability-access.md)共用当前登录会话。服务间凭据只由后端管理。

2026-12-16 增加工作台私有外部 Agent 连接草稿。[配置与回执](schemas/external-agent-connection.v1.schema.json)、[TypeScript 类型](typescript/external-agent-connections.ts)和[共享正反例](fixtures/external-agent-connections.json)描述的是接入外部服务时保存的配置。已发布应用对外提供的对话 API 另见下文。

工作台登录后使用 `/api/studio/external-agent-connections`，作用域来自当前会话。仅根路径 GET 支持[分页查询参数](docs/agent-directory.md)。写操作沿用工作台的来源和 CSRF 检查。

| 方法及相对路径 | 结果 |
|---|---|
| GET 根路径、GET `/{id}` | 本人当前租户与空间的草稿列表或单条详情 |
| POST `/validate` | 仅检查配置，返回 `networkTested=false` |
| POST 根路径 | 创建连接草稿，返回 201 与首个修订 |
| PATCH `/{id}` | 提交完整配置。用单个 `If-Match` 传当前修订号的十进制正整数，冲突返回 409 |
| GET `/{id}/versions`、GET `/{id}/versions/{revision}` | 按修订号倒序返回历史列表，或返回指定修订 |

创建、修改须提供单个 `Idempotency-Key`，取值为 1 到 64 位字母、数字、下划线或短横线。同一用户在同一租户、空间及操作下复用该键，内容相同返回原回执，内容不同返回 409。只接收凭据别名，禁止填写密钥。保存后为 `draft`，连接、身份验证和能力均为 `not_tested`，`executionEnabled=false`。

2026-12-16 新增[已发布智能体对话 API](docs/external-agent-v1.md)。[合同](schemas/external-agent.v1.schema.json)和[共享正反例](fixtures/external-agent-v1.json)覆盖默认 SSE、非流式 JSON、幂等重连和文件元数据。

2026-12-15 新增[仅执行时隔离](docs/execution-isolation-v1.md)，平台和网关默认采用 execution。[会话模式正反例](fixtures/execution-isolation-v1.json)覆盖两种受控模式的回执和会话 ID 校验。

2026-12-15 新增[个人 Agent 对话的 Python 分析工具](docs/agent-python-v1.md)。[执行和预览协议](schemas/agent-python-execution.v1.schema.json)及[共享样例](fixtures/agent-python-execution.json)覆盖按轮授权与单次确认，文件沿用[会话附件](docs/sandbox-files-v1.md)。

[独立知识服务与平台回调](docs/knowledge-internal-v1.md)约定了内部身份、文件和模型调用范围。

2026-12-15 新增 [工作台知识库](docs/knowledge-v1.md)和[模型单轮知识上下文](docs/model-knowledge.md)。[知识库契约](schemas/knowledge.v1.schema.json)与[正反例](fixtures/knowledge-v1.json)由 Java 和 Node 共同验证。

2026-12-15 增加 [Skill 智能创建和草稿试运行](docs/skill-builder.md)，覆盖助手生成、物料、修订校验和原请求核对。共享样例由 [skill-builder.test.mjs](test/skill-builder.test.mjs) 校验。

2026-12-15 增加在线[隔离网关](docs/isolated-gateway-v1.md)、[会话节点](docs/session-sandbox-v1.md)和[获批脚本执行](docs/skill-sandbox-execute-v1.md)协议。共享 Schema 与正反例由 [sandbox-protocols.test.mjs](test/sandbox-protocols.test.mjs) 校验。生产节点使用 runsc，本机 runc 测试须显式启用。

2026-12-14 新增 [session-probe/v1](schemas/session-probe.v1.schema.json) 和[共享用例](fixtures/session-probe.json)。仅限隔离节点与离线测试进程之间的标准输入输出。请求包含版本、底座、会话摘要和随机挑战，响应包含版本、底座、相同会话摘要、轮数和两轮历史摘要。每个进程只收一个请求，单向上限 4096 字节。禁止透传身份、对话、凭据、工具和启动参数。该摘要用于检查历史与响应对应关系，不提供身份认证或远程证明。详见[协议与验收](../docs/changes/2026-12-14-session-sandbox.md)。

2026-11-02 增量：现有合同已增加体验应用/消费者、Skill 草稿文件与校验、MCP 工作区及固定团队。Node 119 项和 Java 11 个测试方法通过，Java 方法内消费共享正反例；详细边界见 `../docs/history/2026-11/EXPERIENCE-WORKSPACE-INCREMENT-20261102.md` 与 `../docs/history/2026-11/SKILL-REFERENCE-INCREMENT-20261102.md`。这不是在线服务或 Live 厂商验收。Java 可用 `-Dstudio.build.directory=<绝对目录>` 隔离构建输出，默认仍为 `target`。

以下保留初始 G1 范围说明，旧测试数和待办不作为当前验收结论。

Agent Studio 的独立合同项目。包含 G1 MCP binding、Agent definition JSON Schema 与兼容样例，
以及独立工作台需要的 legacy TypeScript 合同；不代表运行、身份、发布和 H5 合同已经迁移完成。

```text
schemas/     语言无关 JSON Schema（显式版本）
fixtures/    正反例与边界值，不包含真实业务数据或凭据
test/        JavaScript/Ajv 合同校验
typescript/legacy/  保留旧 API 语义的 TypeScript 合同，不包含 ORM 或业务实现
```

运行：Node >=22.12，`npm ci --ignore-scripts`，`npm test`。
依赖锁定在 `package-lock.json`。`npm pack` 可生成合同制品；不直接导入兄弟项目业务源码。
本轮 10 项 JavaScript 测试通过；Java 同样例校验工程位于 src/，完整合同发布流程尚未完成。

前端通过 `@agent-studio/contracts/legacy` 及其子路径引用兼容合同。
其中 Python 引擎标识仅描述旧 API，不能用于标记新的 Java 执行。
legacy 类型目前由旧合同提取，后续修改必须维护兼容性，不得静默改变历史事件含义。

`catalogHash` 在本阶段样例中只校验结构，运行时实际目录哈希和授权子集验证待服务实现。
`approvedReadOnlyTools` 必须由受信控制面批准，不能仅凭上游工具的 `readOnlyHint` 决定权限。
固定配置是部署投影，不引入新的业务配置写入权威。

使用上层 `project/` 的统一 Git 仓库和 `studio-v2` 分支；独立构建及合同制品边界不变，未发布包。

## Java 平台自定义权限

[角色创建合同](schemas/iam-role.v1.schema.json) 与 [正反例](test/iam-role.test.mjs) 由平台 MySQL 正式结构承载。工作台携带原会话，写请求沿用来源及 CSRF 校验。请求体中不接受租户、空间、管理员标记或任意 URL，范围由当前会话确定。

| 接口 | 语义 |
|---|---|
| POST /api/iam/roles | 按合同创建角色，返回 roleId。同一范围内活动角色不可重名 |
| GET /api/iam/roles/{scope} | 当前范围的管理员读取角色、权限、资源清单和分配 |
| PUT 或 DELETE /api/iam/roles/{scope}/{roleId}/users/{userId} | 赋予或撤回角色。成员资格与授权独立校验 |
| DELETE /api/iam/roles/{scope}/{roleId} | 停用并留痕。同名新角色不继承旧授权 |
| GET /api/me/permissions | customMenus 为附加菜单地址，customGrants 为当前生效的附加授权。既有内置权限仍通过原账号接口返回 |
| GET /api/me/sessions | 当前账号的有效会话。旧会话的 device_id 可能为空，不返回令牌及摘要 |
| DELETE /api/me/sessions/{sessionId} | 仅撤销自己的指定会话，标识来自 session_id。撤销当前会话后需要重新认证 |

scope 为 platform、tenant 或 space。菜单仅用于导航，其他接口独立鉴权。自定义接口许可包括平台租户列表、租户成员列表和本空间成员列表。prompt.edit 仅授予指定提示词的编辑权限，不授予凭据读取权限。空间内所有有效成员均可删除该空间的[共享提示词](docs/prompt-templates.md)。已停用成员和角色不授予访问权限。

`GET /api/iam/roles/{scope}/review` 需要该层级的 `{scope}.roles.review`。只返回[角色名称及权限代码](schemas/iam-review.v1.schema.json)，不返回分配、用户或资源标识。

资源所有者同时具备当前空间的角色管理权限时，可显式委派以下[发布摘要](schemas/iam-summary.v1.schema.json)。每次请求重查成员、角色、同一角色的接口及资源许可，并确认资源仍属于授权人及当前租户和空间。原接口不带 `view=summary` 时仍执行原有完整权限检查。摘要只包含版本和发布时间，体验应用另含启停状态。不开放草稿、配置、执行权限、凭据或用户数据。

| GET 路径 | permissions 需要包含 | resourceGrants 键 |
| --- | --- | --- |
| /api/agent-applications/{id}/versions?view=summary | space.agent.summary.read | agent |
| /api/skill-workspaces/{id}/versions?view=summary | space.skill.summary.read | skill |
| /api/studio/mcp-workspaces/{id}/versions?view=summary | space.mcp.summary.read | mcp |
| /api/studio/experiences/{id}?view=summary | space.experience.summary.read | experience |

示例仅允许查看一个 Agent 的发布摘要，类型对应的资源许可由服务端生成。每类资源最多指定 16 个 UUID，不支持通配符。

```json
{"scope":"space","name":"发布审阅","permissions":["space.agent.summary.read"],"resourceIds":[],"resourceGrants":{"agent":["10000000-0000-4000-9000-000000000001"]}}
```

[内部模型网关](docs/model-gateway.md)由 Studio 服务端调用。管理策略、统计的 [Schema](schemas/model-gateway.v1.schema.json) 和 [正反例](fixtures/model-gateway.json) 由 [model-gateway.test.mjs](test/model-gateway.test.mjs) 校验。
