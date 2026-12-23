# MCP 网关只读策略

平台提供 `GET /api/studio/mcp-gateway/policy`，仅限已登录、空间身份有效的平台管理员。平台使用内部管理身份调用固定的 `GET /internal/v1/management/policy`。两个接口均无查询参数和请求体，不允许请求方指定服务地址，响应不缓存。

成功响应符合 [JSON Schema](../schemas/mcp-gateway-policy.v1.schema.json)。[合同示例](../fixtures/mcp-gateway-policy.json) 同时覆盖预期结果和拒绝条件。

| 字段 | 含义 |
| --- | --- |
| `listener` | 实际监听端口、监听范围、HTTP 工作线程和连接上限、入站连接超时。范围仅返回 loopback、specific 或 any。 |
| `rateLimit.enabled` | 当前不执行按时间窗口的请求频率限制。 |
| `limits` | 远程 MCP 单请求超时、响应字节上限及远程工具目录数量上限。HTTP 封装另有逐工具超时。 |
| `access` | 端点匹配、回环 HTTP 例外、重定向、平台身份、只读审批及绑定范围。 |
| `endpoints` | 已允许的目标与各自批准的工具。路径仅保留空路径、根路径、`/mcp` 和 `/mcp/`，其余路径显示为 `/***`。脱敏结果相同的授权仍分别列出。 |
| `approvedHttpToolCount` | 单独批准的 HTTP 工具配置摘要数量。 |

未登录返回 401，无平台权限返回 403。非法输入返回 400，错误方法返回 405。平台未配置管理服务、网关版本不支持、超时或结果不符合合同均返回 503 和 `MCP_GATEWAY_UNAVAILABLE`。不返回凭据、服务身份、原始错误正文和授权摘要。读取策略不会发起工具调用或修改授权。
