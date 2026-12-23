# 06 API接口设计规范

- 先改 [Schema](../studio-contracts/schemas/) 和[正反例](../studio-contracts/fixtures/)，再改两端。明确必填、可空、默认值和错误码。禁止静默改变已发布字段语义。
- 可重放的写请求使用幂等键。相同范围内同键同内容返回原回执，同键不同内容拒绝。结果未知时先查状态。
- 按[防御性编程规范](16-防御性编程规范.md)校验请求，分开定义写入、内部存储与公开响应字段。禁止直接序列化实体或回显校验失败的原值。按[凭据用途](17-凭据与密钥保护规范.md#按用途处理)限制一次性展示，重复请求只返回非敏感回执。

**示例**　[MCP 管理调试身份](../studio-contracts/schemas/mcp-management-scope.v1.schema.json)中的修订号是字符串。

```json
{
  "tenantId": "tenant-a", "workspaceId": "space-a", "actorId": "user-a",
  "resourceId": "mcp-a", "revision": "1", "purpose": "management-test"
}
```

**验收**　Java 和前端使用同一批样例。将上例的 `purpose` 改成 `application` 必须拒绝。

## 前后端联调

开发前对齐请求方法与路径、身份范围、字段类型、错误码和成功条件。按合同原样传递长整型字符串 ID 和事件序号，前端禁止转成可能丢失精度的 `Number`。

| 场景 | 后端 | 前端 |
|---|---|---|
| 草稿版本冲突 | 拒绝旧修订，返回明确错误码 | 保留编辑内容，提示核对新版本，禁止自动覆盖 |
| 异步受理 | 返回可追踪的受理回执和查询依据 | 显示已受理，收到终态后再展示结果 |
| 提交超时、结果未知 | 支持按原请求标识核对状态 | 保留请求标识，先查状态，禁止自动换键重发 |
| 事件流中断 | 支持按持久游标补读，校验会话归属 | 按序号去重续读，临时预览不推进游标，断线不判失败 |

联调时从实际页面操作，刷新后回读结果，并覆盖一个相关失败场景。使用模拟接口的结果单独标注。参见[卡片草稿](../studio-contracts/docs/a2ui-card-library.md)和[会话事件](../studio-contracts/docs/agent-debug-sessions.md)。

[返回规范目录](README.md)
