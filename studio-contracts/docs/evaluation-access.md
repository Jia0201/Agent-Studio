# 工作台评测访问与链路导入

浏览器使用工作台会话。当前租户及当前空间的有效成员均可访问 `/api/eval/v1/` 下平台允许的路由。评测数据在当前空间内共享，普通成员可列出、创建和编辑本空间的评测集。写请求携带同源信息和 `X-Studio-Request: 1`。平台从会话确定租户、空间与用户，单独使用服务令牌向评测端发送请求。评测端校验令牌摘要。平台不透传浏览器提供的认证头、作用域头或 Cookie。

| 操作 | 请求约束 |
|---|---|
| 列出评测集 | `GET /api/eval/v1/suites`，可选单个 `application_id` |
| 创建评测集 | `POST /api/eval/v1/suites`，必传单个 `Idempotency-Key` |
| 更新评测集 | `PATCH /api/eval/v1/suites/{id}`，必传单个 `Idempotency-Key` 和正整数修订号 `If-Match` |
| 从观测链路创建评测集 | `POST /api/eval/v1/datasets/from-traces`，工作台附带 `Idempotency-Key`，正文提供非空的 `trace_ids` |
| 导出 | `GET /api/eval/v1/suites/{id}/export?format=promptfoo_yaml` |

幂等键由 1 至 120 个字母、数字或 `_.:-` 组成。同一次操作保留同一个键。其他写接口不假设具有同样的去重能力。遇到 `EVALUATION_RESULT_UNKNOWN`，先核对已有记录，不自动重试。

## 链路导入示例

以下请求使用合成标识。只有对应链路已存在于当前空间时，导入才可成功并返回 201 和评测集。

```json
{"application_id":"orders","suite_name":"订单回归","trace_ids":["trace_sample_001"],"include_trajectory":true}
```

评测服务使用[观测签名协议](observability-access.md#平台签名)逐条请求 `GET /v1/traces/{trace_id}`，校验返回的租户、空间与只读标志。此操作不借用采集身份。浏览器直接查询链路走 `GET /api/observability/v1/traces`。

| 反例 | 结果 |
|---|---|
| 缺少有效登录会话或当前租户、空间的成员关系已停用 | 401 |
| 写入缺少来源校验或请求标记 | 403 |
| 正文为 `{"trace_ids":["trace_sample_001"],"space_id":"other"}` | 400，拒绝客户端指定作用域 |
| 正文为 `{"trace_ids":[]}` | 400，不创建评测集 |
| 链路只存在于其他空间 | 404，不导入 |
| 评测代理关闭 | 503，不回退到浏览器直连 |
