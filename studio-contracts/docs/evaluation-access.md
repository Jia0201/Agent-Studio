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

## 从资料生成评测集并执行机评

下表中的路径相对 `/api/eval/v1`。这三种新写操作要求以小写 UUID 作为 `Idempotency-Key`。请求字段、数量限制和模型结果见[协议](../schemas/evaluation-agent.v1.schema.json)与[示例](../fixtures/evaluation-agent.json)。浏览器只能选择本空间可用的模型部署和本人有权使用的发布版本。

| 操作 | 请求与回执 |
|---|---|
| 生成种子 | `POST /generations` 传 `stage=seed`、`deployment_id`、`scenario`、`criteria`、`materials`、`count`。返回 `items` 和 `run_id` |
| 扩写 | `POST /generations` 传 `stage=expand`，附上校对后的 `seeds` 和 `confirmed_seeds=true`。这个标记只确定扩写输入 |
| 人工确认 | 先用原评测集接口保存版本，再用 `POST /approvals` 提交 `suite_id` 和 `suite_version_id`，成功返回 `{"approved":true}`。确认操作不会运行目标 |
| 查询确认 | `GET /approvals/{suite_version_id}` 返回当前用户在本租户、本空间对此版本的确认状态。版本改变后重新确认 |
| 发起机评 | `POST /jobs` 传两个评测集标识、`candidate_version_id`、可选的不同版本 `baseline_version_id`、`judge_deployment_id`、`trials` 和 `confirmed_run_count`。首次受理返回 202 和 `request_id`、`status=running` |
| 查询任务 | `GET /jobs/{request_id}` 返回 `running`、`completed`、`failed` 或 `unknown`。完成时附 `experiment`，失败或结果未知时附 `code`。原请求号即提交时的幂等键 |

受理新任务前，平台按当前用户和空间核对候选、基线发布版本固定的模型部署。部署及其指定修订仍可用时，沿用该修订。若部署已删除或修订不可见，`POST /jobs` 返回 HTTP 422 和 `EVALUATION_TARGET_MODEL_UNAVAILABLE`，不创建执行会话、不调用模型，也不改用默认模型。已经受理的请求仍按原请求编号查回执。

原文件在浏览器内提取文本。生成和扩写均将文档名与校对后的正文发给所选模型。最多 6 份，单份正文最多 16,000 字，合计最多 24,000 字，连同种子问题、预期和评分要点最多 48,000 字。每次生成 1 至 20 条。生成结果回执加密存储。用户应先移除凭据及其他敏感内容。

评测集的 `evaluation_plan` 固定 `scenario`、`criteria`、`threshold` 和 `seeds`。实际执行的 `cases` 包含种子和扩写用例，问题不重复，每条至少有参考答案或一项评分要点。通过工作台新建带方案的评测集时，种子之外需要至少一条独立测试用例。已有评测集可以就地选取种子并确认。

审批与启动都读取最新评测集并校验版本。未确认返回 `EVALUATION_APPROVAL_REQUIRED`，版本过期返回 `EVALUATION_VERSION_CHANGED`。运行量为用例数 × 轮次（1 至 5）× 版本数（1 或 2），最多 50 次。每次成功的目标执行另有一次独立机评。重复查询和重放相同请求不会重复派发。执行结果不明时先查原任务和历史记录。

只有通过服务鉴权的平台可向评测服务提交 `POST /v1/experiments/judged`。评测端逐一匹配固定评测集版本、候选或基线、用例、轮次、目标与评测运行编号。浏览器提交的机评分数、执行证据或自定义服务地址不参与这条路径。工作台原有 `POST /experiments` 仅用于离线模拟和 Trace 回放。

报告中 `runner=studio_platform`，评测助手结果位于对应轮次的 `grader_results`，标识为 `judge_mode=evaluation_agent`。无评测意义标记为 `not_meaningful` 并要求复核，证据不足为 `review_required`，其余按未舍入的分数是否达到阈值分为 `good_case` 和 `bad_case`。返回的 `explanation` 说明依据。综合通过还要求安全检查、配置的规则和工具断言等全部通过。文字重合度仅在显式配置 `response_match` 时约束机评。人工复核按照候选版本、用例和轮次另存，保留原判定。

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
