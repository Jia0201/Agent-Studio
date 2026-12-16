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

[返回规范目录](README.md)
