# HTTP 工具执行契约

工具工作台试运行与智能体调用共用平台 HTTP 客户端。两者都会实际访问目标接口。POST、PUT 和 DELETE 可能创建、更新或删除业务数据。试运行前应核对环境和参数，绑定前应确认智能体可按需执行该操作。连接授权控制可访问的目标，不提供逐次业务审批。独立工具沿用[成员与发布版本授权](agent-tool-execution.md)，不经过 MCP 工作区的网关审批和账本。需要逐次批准的操作应由目标业务系统或已有审批流程把关。

## URL 路径参数

配置中 `kind` 为 `http`，`url` 不含账号、查询串和片段。GET、DELETE、PUT 和 POST 均可用 `{参数名}` 代表一个完整路径段，例如 `https://orders.example.invalid/teams/{teamId}/orders/{orderId}`。参数名区分大小写，须匹配 `^[A-Za-z_][A-Za-z0-9_-]{0,63}$`。同名占位符可重复出现，每次使用同一个值。协议、主机名和端口固定，`/orders/prefix-{id}`、`/orders/{id}.json` 等部分替换无效。

试运行将路径参数和普通参数放在同一个 `arguments` 对象中。每个路径参数必填。已在 `inputSchema.properties` 声明的同名字段只允许 `string`、`integer`、`number`、`boolean`，即使未列入 `required` 也须传值。未声明时，试运行与[智能体调用](agent-tool-execution.md)均按必填字符串处理。

平台按[配置契约](../schemas/tool-configuration.v1.schema.json)的 `$defs/pathArgument` 校验各段取值。拒绝缺失值、`null`、数组、对象、空白字符串、去除首尾空白后等于 `.` 或 `..` 的字符串，以及包含斜杠、反斜杠、百分号或控制字符的值。直接传入原值，平台按 UTF-8 对每个路径段编码。已用于替换的字段不会再次进入查询串、JSON 或表单。

例如上面的地址接收 `{"teamId":"north west","orderId":42,"details":false}`，其中 `orderId` 已声明为整数。GET 和 DELETE 请求路径为 `/teams/north%20west/orders/42?details=false`。PUT 和 JSON 格式的 POST 请求路径为 `/teams/north%20west/orders/42`，请求体为 `{"details":false}`。两种 POST 表单也只发送 `details` 字段。

## 请求与响应

平台按下表发送剩余的普通参数。用户不能自定义请求头。平台不转发 Cookie 或自身凭据。

| `method` | `contentType` | 参数发送方式 |
| --- | --- | --- |
| GET、DELETE | 不允许设置 | 将每个字段编码为同名查询参数。只接受字符串、数字和布尔值，拒绝 `null`、数组与对象。没有请求体。 |
| PUT | 不允许设置 | 以 `application/json` 发送普通参数对象。 |
| POST | 省略或 `application/json` | 以 JSON 发送普通参数对象。旧版配置无须修改。 |
| POST | `application/x-www-form-urlencoded` | 以 URL 编码表单发送字段。 |
| POST | `multipart/form-data` | 发送文本字段，配置 `fileField` 后还需发送文件。HTTP 客户端生成 boundary。 |

平台在执行时检查实际参数能否按选定方式编码。两种表单的普通字段均接受字符串、数字、布尔值和这些标量的一维数组。数组按原顺序发送多个同名字段，空数组不发送字段。拒绝 `null`、对象、嵌套数组和含 `null` 的数组。数字 `0`、布尔值 `false` 都是有效值。例如 `{"tag":["a","b"],"active":false,"other":[]}` 对应 URL 编码表单 `tag=a&tag=b&active=false`。

成功响应须为 HTTP 2xx。非空响应体必须为 JSON，最多 32 KiB。POST、PUT、DELETE 收到空的 2xx 响应时，工具返回实际状态码，例如 `{"status":204}` 或 `{"status":201}`。GET 仍须返回 JSON。HTTP 成功状态仅表示接口应答，业务结果以目标系统为准。平台不跟随重定向，结果未知时不自动重发，应先核对业务记录再决定是否重新执行。

## multipart 文件上传

仅 `POST` 配合 `multipart/form-data` 可选 `fileField`。名称须匹配 `^[A-Za-z_][A-Za-z0-9_-]{0,63}$`。它为文件保留，不能与路径参数或 `inputSchema.properties` 中的普通参数重名，字段名区分大小写。工具配置和发布版本只记录字段名。以下配置将 `orderId` 放入路径，把每个附件作为独立文件部分发送到同一个 `documents` 字段。

```json
{
  "kind": "http",
  "name": "上传回执",
  "functionName": "upload_receipts",
  "description": "上传订单的签收回执",
  "method": "POST",
  "url": "https://orders.example.invalid/orders/{orderId}/receipts",
  "contentType": "multipart/form-data",
  "fileField": "documents",
  "inputSchema": {
    "type": "object",
    "properties": {"orderId": {"type": "string"}},
    "required": ["orderId"],
    "additionalProperties": false
  }
}
```

工作台 `POST /api/studio/tools/{id}/test` 仍以 JSON 传入。设置了 `fileField` 的修订必须提供顶层 `files`，其他修订不接收该字段。`arguments` 仅包含路径和普通参数，不得放入同名文件字段。试运行文件不写入草稿或发布版本。

```json
{
  "expectedRevision": "7",
  "arguments": {"orderId": "A1"},
  "files": [
    {"name": "回执一.txt", "contentBase64": "QQ=="},
    {"name": "回执二.txt", "contentBase64": "Qg=="}
  ]
}
```

每次上传 1 至 8 个文件。按标准 Base64 解码后每个最多 1 MiB，总计最多 2 MiB，允许空文件。文件名按[会话附件规则](sandbox-files-v1.md)校验，忽略大小写去重。文本支持 txt、md、csv、tsv、json、jsonl、xml、yaml、yml、log，内容必须为 UTF-8。二进制支持 pdf、png、jpg、jpeg、gif、webp、docx、xlsx、pptx、zip、bin。智能体从本轮已有的输入附件中选择文件，见[成员绑定与按名取件](agent-tool-execution.md)。

字段名无效或与路径参数、普通参数定义冲突返回 `INVALID_TOOL_FILE_FIELD`，缺少文件、多传文件、文件格式不符或普通参数占用文件字段返回 `INVALID_TOOL_FILES`，文件超限返回 `TOOL_FILES_TOO_LARGE`。

## 连接授权

默认只接受公网域名 HTTPS 443。解析后检查所有 IPv4 地址并固定本次连接目标，TLS 仍验证原始域名。不使用代理和 IPv6。内网、回环、链路本地和保留地址不在默认范围内。

部署方可设置 `STUDIO_TOOL_CONNECTIONS_FILE` 强制使用更严格的逐账号精确清单。它指向平台服务账号独占的 0600 常规文件，JSON 根对象包含 `connections` 数组。每条规则必填 `tenantId`、`workspaceId`、`userId`、`kind`（http）、`method`、`url` 和 `address`（运维核定的 IPv4 地址）。POST 规则省略 `contentType` 时匹配全部三种编码，指定时只匹配实际发送的编码。未选编码的 POST 工具匹配 `application/json`。允许 multipart 的规则也允许带文件的 multipart，请在授权前确认目标接口可以接收附件。明文 HTTP 仅允许显式授权的 127.0.0.1 测试端点。

连接规则的 `url` 必须与配置中的原始模板完全一致。例如上例应授权 `https://orders.example.invalid/orders/{orderId}/receipts`。只授权 `/orders/A1/receipts` 对应的具体地址不会匹配该模板。授权前应确认业务系统会校验调用者是否能操作指定订单。

文件只在执行端读取，每次调用重新核对，不匹配或重复授权均拒绝，不能回退到默认公网策略。配置异常返回 `TOOL_CONNECTIONS_UNAVAILABLE`，授权不匹配返回 `TOOL_CONNECTION_DENIED`。结果未确认返回 `TOOL_RESULT_UNKNOWN`。
