# MCP 工作区 API

管理接口沿用平台账户 Cookie、租户/空间/用户作用域和写入 CSRF。浏览器不能提交 gateway 地址、执行身份或审批标志。以下写操作均要求 `Idempotency-Key`；版本为正十进制字符串，不转为 JavaScript Number。

前缀：`/api/studio/mcp-workspaces`

| 方法与路径 | 请求 | 响应 |
|---|---|---|
| GET 集合 | search/sourceType/status/page/pageSize（1 至 100，默认 12） | 200 `McpWorkspacePage` |
| POST 集合 | `McpWorkspaceConfiguration` | 201 `McpWorkspaceDetail`，ID 为 `workspace.id` |
| GET /:id | 无 | 200 detail |
| PATCH /:id | configuration；`If-Match: revision` | 200 detail |
| POST /:id/discover | `{expectedRevision}` | 200 detail，读取失败也保留 connection.status/errorCode |
| POST /:id/publish | `{expectedRevision}` | 200 detail；必须已发现且获得独立 operator 策略批准 |
| GET /:id/versions | 无 | `{items: publication[]}`，仅实际正式发布版本 |
| GET /:id/versions/:version | 无 | `{version,configuration,catalog,publication,readOnly:true}`，固定历史快照 |
| POST /:id/test-calls | `{expectedRevision,tool,arguments}` | 200 单 receipt；未知为 409 单 receipt＋`error:TOOL_RESULT_UNKNOWN` |
| GET /:id/test-calls | cursor/limit | `{items: receipt[],nextCursor}` |
| GET /:id/test-calls/:operationId | 无 | 200 单 receipt |
| GET /:id/test-calls?requestKey=原请求键 | 只允许 requestKey | 200 单 receipt；不存在 404 |
| POST /:id/examples | `{expectedRevision,operationId}` | 201 `McpWorkspaceExample` |
| POST /:id/output-candidates | `{expectedRevision,operationId}` | 201 `McpOutputCandidate` |
| POST /:id/apply-output | `{expectedRevision,candidateId,schema}` | 200 detail |
| GET /:id/export | 无 | `McpWorkspaceExport` 导出模板 |

完整 TypeScript 类型位于 `typescript/mcp/workspace.ts`。

## 状态与固定证据

- `connection.status=configuration_validated` 表示 HTTP 配置通过网关静态验证，不代表已连接业务 API、已调用工具或验证只读属性。
- `completed` 表示获得实际工具结果。`result.isError=true` 仍是完成的错误结果，不是成功样例。
- `failed + dispatchStatus:not_dispatched` 仅用于网关明确拒绝的前置错误，例如未批准的工具定义、参数不符合 Schema、目录漂移、凭据撤销；不伪造工具结果。
- `unknown` 表示没有可靠执行结果。同请求键不得改参数或配置版本；查询 operationId/requestKey 只读取原操作，不重新调用。404 也不能证明上游没有执行，不自动发起新请求键。
- 配置变更后旧测试 receipt 标记 `outdated`。当前证据失效时需要重新发现，旧正式发布快照和运行引用不改变。

## Schema 与样例

只从实际完成且 `isError=false` 的结果提取样例。敏感字段被删除；保留数字 0、false、null 和空数组。推断不自动创建 `required` 或 `enum`；空数组没有猜测的 items。

候选 `applyMode=definition` 可在明确确认后更新 HTTP 工具定义；`applyMode=supplement` 仅保存远程 MCP 的平台补充 Schema 至 detail.platformOutputSchemas，绝不覆盖原 catalog.outputSchema。两者均 `applicable=true`，展示相应确认文案。

`mapping.from`、响应字段 from、成功断言 from 是 JSON Pointer；body target 是 JSON Pointer，path/query/header target 是参数名称。Schema 不允许外部 `$ref`、`$id` 或动态引用。

## 导出

`formatVersion=mcp-workspace-template/1`，`mcpConfigurationTemplate` 不含私有资源标识或凭据引用；`requiredCredentialBindings` 列出重新绑定认证所需路径/类型/自定义头名称。该对象是导入模板，不是可直接运行的配置。导入方重新绑定凭据后仍须正常保存、校验、发现和发布。

## 校验与列表查询边界

HTTP 工具上限 32，映射和响应字段各不超过 100；超时为 100–30000 ms。成功规则必须同时配置 1–20 个 200–299 状态码和 1–20 条业务断言，单有 HTTP 200 不能作为完整成功规则。草稿可暂不提供整个 response，但提供后必须满足完整规则。平台 Schema 最大递归深度 32，引用会明确拒绝，不通过后静默删除。

列表的每条摘要和详情的 `workspace` 均返回资源首次创建时间 `createdAt` 和当前修订时间 `updatedAt`。二者均为 ISO 8601 时间。连接检测时间单独使用 `connection.observedAt`。旧缓存命中时，列表仍从资源记录补齐创建时间。

列表在一次查询内校验成员身份并取得当前页版本与总数。启用平台 Redis 时，目录与工作台首屏批量复用已校验的版本摘要，未命中项按页批量加载。超出末页时另查总数，会话续期也可能增加一次写入。列表不会逐条查询或访问 MCP 网关，响应仅含摘要，不返回工具定义或凭据引用。
