# MCP 网关策略

平台提供 `GET /api/studio/mcp-gateway/policy`，仅限已登录、空间身份有效的平台管理员。平台使用内部管理身份调用固定的 `GET /internal/v1/management/policy`。两个接口均无查询参数和请求体，不允许请求方指定服务地址，响应不缓存。

成功响应符合 [JSON Schema](../schemas/mcp-gateway-policy.v1.schema.json)。[合同示例](../fixtures/mcp-gateway-policy.json) 同时覆盖预期结果和拒绝条件。

| 字段 | 含义 |
| --- | --- |
| `listener` | 实际监听端口、监听范围、HTTP 工作线程和连接上限、入站连接超时。范围仅返回 loopback、specific 或 any。 |
| `rateLimit.enabled` | 每秒请求上限大于 0 时为 true。旧版仅返回 `{"enabled":false}`，前端保留只读展示。 |
| `rateLimit.requestsPerSecond` | 全平台共享的每秒工具调用上限，0 表示不限流。 |
| `rateLimit.revision` | 限流策略的非负整数修订号，独立于各 MCP 版本。 |
| `limits` | 远程 MCP 单请求超时、响应字节上限及远程工具目录数量上限。HTTP 封装另有逐工具超时。 |
| `access` | 端点匹配、回环 HTTP 例外、重定向、平台身份、只读审批及绑定范围。 |
| `endpoints` | 已允许的目标与各自批准的工具。路径仅保留空路径、根路径、`/mcp` 和 `/mcp/`，其余路径显示为 `/***`。脱敏结果相同的授权仍分别列出。 |
| `approvedHttpToolCount` | 单独批准的 HTTP 工具配置摘要数量。 |

未登录返回 401，无平台权限返回 403。非法输入返回 400，错误方法返回 405。平台未配置管理服务、网关版本不支持、超时或结果不符合合同均返回 503 和 `MCP_GATEWAY_UNAVAILABLE`。不返回凭据、服务身份、原始错误正文和授权摘要。读取策略不会发起工具调用或修改授权。

## 更新每秒上限

平台管理员使用 `PUT /api/studio/mcp-gateway/rate-limit`。平台校验当前身份和有效成员关系后，以内部管理身份调用 `PUT /internal/v1/management/rate-limit`。请求不带查询参数，只接收 `rateLimitUpdate` 定义的两个整数。修订号取自最近读取的策略，上限取值为 0 至 1000000。

```json
{"revision":0,"requestsPerSecond":50}
```

成功返回 200 和新限流规则。示例中的 50 由管理员输入，新环境默认 0。保存后修订号加一，当前秒已用额度保留。

```json
{"revision":1,"requestsPerSecond":50,"enabled":true}
```

版本冲突返回 409 和 `MCP_RATE_LIMIT_CONFLICT`。返回异常或超时后先读取最新策略核对，禁止自动重投。除限流值外，监听、凭据、授权、工具及其超时均不可经此接口修改。

每个自然秒内，所有租户、工作空间与 MCP 共用一个计数器。正式工具调用及调试调用均在授权、参数校验与幂等回放检查后、发起远端连接前计一次。HTTP 封装工具也计入。健康检查、读取配置、目录发现、绑定管理及已完成回执回放不计入。已放行请求的失败不返还额度。

HTTP 工具调用入口超限返回 429、`MCP_RATE_LIMITED` 和 `Retry-After: 1`。MCP 协议通过 SDK 的工具调用错误通道拒绝执行。工作台调试沿用已有失败回执格式，返回 `state=failed`、`errorCode=MCP_RATE_LIMITED`、`dispatchStatus=not_dispatched`，不会误报结果未知。
