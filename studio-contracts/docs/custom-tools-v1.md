# 自定义工具工作台

当前账号在当前空间内维护工具草稿，发布后由智能体成员按 versionId 绑定。MCP 资源另行管理。服务根路径为 /api/studio/tools。写请求携带 Idempotency-Key 和工作台的 CSRF 头。版本号用十进制字符串。

| 请求 | 请求内容 | 成功返回 |
| --- | --- | --- |
| GET / | search、kind、status、page、pageSize | items、total、page、pageSize |
| GET /{id} |  | detail |
| POST / | configuration | detail |
| PATCH /{id} | configuration 和 If-Match 请求头 | detail |
| DELETE /{id} | If-Match 请求头为当前工具的 revision，无请求体 | {"ok":true} |
| POST /{id}/test | expectedRevision、arguments 对象。配置 fileField 时另传顶层 files 数组 | result、durationMs |
| POST /{id}/publish | expectedRevision | detail |
| GET /{id}/versions/{versionId} |  | 已发布配置快照 |

summary 字段为 id、name、functionName、description、kind、revision、createdAt、updatedAt、status（draft、modified 或 published）、publishedVersionId、publishedRevision。createdAt 来自资源首次创建时间，updatedAt 来自当前修订，两者均为 ISO 8601 时间。detail 另含 configuration。配置包含名称 name、函数名 functionName、用途 description、类型 kind、JSON 对象参数 inputSchema。java、python 和 node 使用 source，单个 UTF-8 文件最多 16384 字节。

HTTP 工具的 `configuration.method` 支持 GET、POST、PUT 和 DELETE。仅 POST 可设置 `configuration.contentType`，支持 JSON、multipart 表单和 URL 编码表单。省略时仍发送 JSON。仅 multipart 表单可选 `configuration.fileField` 指定文件字段名。管理 API 的请求体始终为 JSON，表单选项仅影响工具向目标接口发送的数据。试运行会实际请求目标，可能上传附件、修改或删除业务数据。详见[参数编码、上传示例与连接授权](tool-connections.md)。

四种方法的 `configuration.url` 都可写成 `https://orders.example.invalid/orders/{orderId}`。试运行时在独立的路径参数区填写 `orderId`。其他参数在 GET、DELETE 的 Query 表格、POST 的表单参数表格或 POST、PUT 的 JSON 编辑器中填写。提交时，路径参数与其他字段合并为一个 `arguments` 对象，例如 `{"expectedRevision":"7","arguments":{"orderId":"A1","details":true}}`。平台替换路径后仅将 `details` 传给查询串或请求体。

[工具配置结构](../schemas/tool-configuration.v1.schema.json)及 [HTTP 配置样例](../fixtures/tool-configuration.json)。试运行按目标修订是否设置文件字段选用同一 Schema 的 `$defs/fileTestRequest` 或 `$defs/testRequest`。服务端另行检查路径参数的名称、必填值和类型、文件字段冲突、UTF-8 字节数、入口、函数保留名、参数深度及连接授权。已发布的单文件工具使用[代码沙箱](code-tool-sandbox-v1.md)，智能体按[成员绑定契约](agent-tool-execution.md)执行。

有效请求体示例

```json
{"name":"欢迎语","functionName":"greet","description":"按姓名生成欢迎语","kind":"python","source":"def main(input):\n    return {'message': input['name']}","inputSchema":{"type":"object","properties":{"name":{"type":"string"}},"required":["name"],"additionalProperties":false}}
```

错误请求 `{"expectedRevision":"1","arguments":{"name":23}}` 与上面的字符串参数定义冲突，拒绝派发。工具名不能占用宿主工具或 studio_ 保留名。结果未知时不自动重试。旧绑定保留已发布版本，编辑草稿不改变绑定。

删除只允许当前租户、空间中的工具所有者发起。缺少 If-Match 返回 428，修订已变返回 409 RESOURCE_VERSION_CONFLICT。若任一版本仍被智能体当前草稿、发布记录或已有会话引用，返回 409 TOOL_IN_USE。成功后在同一事务中把工具及其发布资源标为已删除，保留不可变版本与审计。同一个 Idempotency-Key 可重取成功回执。

工具批量迁移使用工作台的统一文件格式。每项仅包含 detail 中的 configuration，不传递版本、所有者、测试记录、附件和连接授权。导入逐项 POST 新建草稿，目标空间重新校验连接授权，不自动试运行或发布。
