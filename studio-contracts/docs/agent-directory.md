# Agent 操场列表

工作台根据登录会话确定租户、当前空间和用户。应用与个人外部连接草稿分开查询。服务端先筛选和排序，再返回当前页及筛选后的总条数。

| GET 请求示例 | 返回类型 | 合同 |
|---|---|---|
| `/api/agent-applications?page=1&pageSize=12&source=native&status=published&sort=updated` | [AgentApplicationPage](../typescript/legacy/agent/applications.ts) | [applicationQuery 与 applicationPage](../schemas/agent-directory.v1.schema.json) |
| `/api/studio/external-agent-connections?page=1&pageSize=12&search=orders&sort=name` | [ExternalAgentConnectionPage](../typescript/external-agent-connections.ts) | [connectionQuery 与 connectionPage](../schemas/external-agent-connection.v1.schema.json) |

## 分页与筛选

提供 `page` 或 `pageSize` 即启用分页。两者都省略时，应用沿用原游标接口，外部连接沿用无查询参数的 `{items}` 响应。分页模式不能混用 `cursor` 或 `limit`。

| 参数 | 默认值 | 说明 |
|---|---|---|
| `page` | 1 | 1 至 100000 的十进制正整数 |
| `pageSize` | 12 | 工作台可选 12、24、48。接口接受 1 至 100 的十进制正整数 |
| `search` | 空字符串 | 最长 120 个字符。去除首尾空白后，在名称和业务目标中忽略大小写匹配子串。百分号和下划线按字面匹配 |
| `sort` | `updated` | `updated` 按更新时间降序，`name` 按名称升序。相同排序值按唯一 ID 稳定排列 |
| `source` | 全部应用 | 仅应用支持。`native` 表示平台创建。`imported`、`external` 为兼容值，当前返回空页 |
| `status` | `all` | 仅应用支持。`published` 表示当前草稿与线上生效版本的配置修订一致。`pending_publish` 包含从未发布和发布后有变更的应用。`archived` 当前返回空页 |

两种分页响应都返回 `items`、`total`、`page`、`pageSize`。页码超出末页时，`items` 为空，`total` 仍为匹配总数。应用分页额外返回 `nextCursor: null`。外部连接每项只含最新草稿，修订历史由详情页单独查询。

| HTTP 400 | 应用 | 外部连接 |
|---|---|---|
| 非法查询字段、筛选值、排序或搜索词过长 | `INVALID_APPLICATION_QUERY` | `INVALID_CONNECTION_QUERY` |
| 页码或每页数量非法 | `INVALID_APPLICATION_PAGE` | `INVALID_CONNECTION_PAGE` |

[共享正反例](../fixtures/agent-directory-v1.json)使用解析后的数值。Java 和 Node 测试共同验证两种查询及响应。
