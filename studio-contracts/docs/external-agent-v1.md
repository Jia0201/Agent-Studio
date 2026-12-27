# 已发布智能体对话 API v1

[JSON Schema](../schemas/external-agent.v1.schema.json) 的根节点为 POST 正文，`$defs` 还定义了幂等键、游标、非流式结果、解码后的 SSE 事件及附件能力。[共享正反例](../fixtures/external-agent-v1.json) 由 Java 和 Node 校验。

## 地址与身份

启用开放接口的工作空间中，智能体首次保存后即可在「版本与发布 → 开放接口」查看并复制地址、示例和调用说明。发布和回退均不改变地址。管理端 `GET /api/agent-applications/{applicationId}/releases` 返回的 `channels.external` 表示渠道开关，启用时提供同源相对路径 `streamPath`。接口地址与发布状态分别判断，见 `$defs.releaseEndpoint`。

当 `deployment` 为 `null` 时，尚无正式版本。通过鉴权的首次对话请求会返回 HTTP 409（`AGENT_NOT_PUBLISHED`），不会运行草稿。请先在「发布」中发布智能体。已有正式版时，未发布的草稿改动不影响正式版调用。

正式版本支持 AgentScope、Google ADK 和 Pi。发布与回滚时，平台先核对配置和所选底座的注册回执，再切换生效版本。广场、开放接口和移动体验按正式版本创建新会话。开放接口续聊沿用原会话的配置和引擎。调用方不能在请求中切换底座，也不会继承个人调试权限。

在 `execution` 模式下，三种底座均通过执行网关接收附件，支持单智能体、团队和计划执行。无法在网关执行的旧预算或记忆设置会提示配置错误。底座不可用或已发布的 Pi 引擎与当前隔离模式不匹配时，平台拒绝创建新会话。请恢复对应运行服务，或保存适配当前环境的新配置并重新发布。

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/agent/chat_stream/{spaceId}/{applicationId}` | 发送一轮消息或重连同一轮 |
| GET | `/agent/chat_stream/{spaceId}/{applicationId}/agent-session-files` | 查询文件能力 |
| GET | `/agent/chat_stream/{spaceId}/{applicationId}/agent-session-files/{sessionId}/{runId}/{fileId}` | 下载本轮附件或生成文件 |

路径参数使用平台小写 UUID，所有接口都禁止查询参数。三个入口均要求 `Authorization: Bearer <API Key>`。在自己的服务端存放密钥并发起调用，勿将密钥写入网页、日志或 URL。工作台登录态不能代替密钥。密钥必须在当前空间获授该应用。继续会话和下载文件必须使用建立会话的原密钥。绑定了需核验成员身份的知识库时，外部密钥调用返回 403 `KNOWLEDGE_VERIFIED_MEMBER_REQUIRED`。

## API Key 管理与请求上限

工作台使用已登录用户和当前空间管理本人的密钥。以下路径均相对 `/api/agent-api-keys`。密钥 ID 使用平台小写 UUID。[管理合同](../schemas/agent-api-key-directory.v1.schema.json)和[共享样例](../fixtures/agent-api-key-directory.json)约定分页、公开字段和请求回执。

| 方法和路径 | 行为 |
| --- | --- |
| GET / | 按密钥名称或授权的智能体名称搜索。可选 `status` 为 `active`、`expired` 或 `revoked`。每条记录的 `applicationNames` 按应用 ID 提供名称，缺失时展示 ID。 |
| GET /options | 按智能体名称搜索当前用户可授权的应用。 |
| GET /{id} | 返回密钥的当前公开信息。找不到返回 404 `RESOURCE_NOT_FOUND`。 |
| [POST /](../schemas/agent-api-key-create.v1.schema.json) | 创建成功返回 201，只有这次包含一次性密钥 `secret`。每秒请求上限 `requestsPerSecond` 为正整数，省略时按 30 处理。 |
| [PUT /{id}](../schemas/agent-api-key-update.v1.schema.json) | 提交当前修订号 `revision`、名称、授权应用 ID 列表和请求上限，可选更新期限。保留原密钥，返回新修订的公开信息。 |
| [PUT /{id}/rate-limit](../schemas/agent-api-key-limit.v1.schema.json) | 仅限有效密钥。提交当前修订号 `revision` 与新上限。成功后返回新修订的公开信息。 |
| DELETE /{id} | 撤销授权，密钥保留在已撤销列表中，撤销后不能恢复调用。 |
| DELETE /{id}/record | 删除本人任一状态的密钥。授权立即失效，列表及详情移除此记录，历史修订与审计保留。成功返回 `{"id":"…","deleted":true}`。 |
| GET /requests/{requestKey}?operation={operation} | `operation` 可选 `create`、`update`、`rate-limit`。按原操作和请求标识查非敏感回执。404 `KEY_REQUEST_NOT_FOUND` 表示尚未查到回执，须保留请求标识继续核对，不能据此判定操作失败或自动重发。 |

创建须指定 `expiresInDays`，可选 7、30、90、365 天或 0（长期，返回 `expiresAt: null`）。编辑时省略该字段保留原到期时间，指定天数从本次保存起算。已过期的密钥可通过编辑指定新期限续期。授权应用必须全部属于当前用户和空间。修改授权后，调用方继续使用原密钥，新请求按新范围鉴权。修改名称、应用范围或期限会使已打开的流在下次核验时失效。仅修改频率不会中断流。

两个列表都支持 `page`（1 到 100000，默认 1）、`pageSize`（12、24、48，默认 12）、`search`（至多 128 个字符），返回 `items`、`total`、`page` 和 `pageSize`。超出末页返回空数组并保留请求页码和实际总数。非法参数返回 400 `INVALID_QUERY`。

创建和修改均须提供单个 `Idempotency-Key` 请求头，值为 1 至 64 位英文字母、数字、短横线或下划线。缺失或非法返回 400 `IDEMPOTENCY_KEY_REQUIRED`。同一用户、空间及操作下，同键同内容返回 200 和原公开回执，不含密钥原文。内容不同返回 409 `IDEMPOTENCY_CONFLICT`。提交超时须按原标识查回执。若已创建但未收到密钥原文，应撤销该密钥后再创建。

已撤销的记录允许通过 `PUT /{id}` 修改名称、有效期和请求上限。`applicationIds` 必须原样提交，改动将返回 409 `API_KEY_SCOPE_LOCKED`。撤销时间保持不变，即便改为长期也不能再调用智能体。

上限非法返回 400 `INVALID_KEY_RATE_LIMIT`，有效期非法返回 400 `INVALID_KEY_EXPIRY`。修订过期返回 409 `KEY_REVISION_CONFLICT`，保留输入并读取当前修订，核对后手动提交。对已过期且未撤销的密钥编辑时未指定新期限，或对无效密钥使用单独修改限额接口，返回 409 `API_KEY_INACTIVE`。请求不能提交密钥原文、摘要或撤销状态。

同一把密钥授权的所有智能体共用额度。按自然秒计数，发消息、重连、附件请求和审批均消耗额度，响应增量不重复计数。超限返回 HTTP 429 `RATE_LIMITED` 和 `Retry-After: 1`。已有的同时连接数限制单独生效。

限额保存在平台 MySQL 的 API Key 记录中，修改后下一次鉴权读取新值。当秒用量由平台实例计数，实例重启只清空当秒计数。多实例独立计数，如需全局上限，需确保同一把 Key 在同一秒内只由一个实例受理。

## 发送和重连

POST 使用 `Content-Type: application/json` 与必填的 `Idempotency-Key`。每一轮生成新键，取 1 至 120 个英文字母、数字或 `._:-`。从「版本与发布 → 开放接口」复制 POST 地址。下例使用服务端环境变量，密钥变量为 `AGENT_API_KEY`，`REQUEST_ID` 在这轮消息的所有重连中保持不变。

```sh
CHAT_URL="${BASE_URL}/agent/chat_stream/${SPACE_ID}/${APPLICATION_ID}"
export REQUEST_ID=$(uuidgen)
curl -N "$CHAT_URL" \
  -H "Authorization: Bearer ${AGENT_API_KEY:?}" \
  -H "Idempotency-Key: ${REQUEST_ID:?}" \
  -H 'Content-Type: application/json' \
  --data '{"input":"请介绍可用的服务"}'
```

| 正文字段 | 规则 |
|---|---|
| `input` | 必填非空白文本。Java 按 UTF-16 长度限制为 32768，发送前去首尾空白 |
| `sessionId` | 首轮省略或传 null，下一轮携带返回的会话 ID 并更换幂等键。续聊沿用会话绑定的已发布配置 |
| `stream` | 布尔值，省略或 true 返回 SSE，false 返回 JSON。字符串和 null 均拒绝 |
| `after` | 已处理游标，默认为 0。可传非负整数或 1 至 18 位十进制数字字符串。建议使用字符串以避免精度损失 |
| `attachments` | 可选的本轮输入文件数组。出现该字段即申请文件能力 |
| `fileAccess` | 仅允许 true。无附件但希望生成文件时传入。普通文本请求省略这两个文件字段 |

请求体上限 4 MiB，额外字段会被拒绝。重连时保留原密钥、原幂等键及原业务正文，包括原先省略的 `sessionId`、文件内容和顺序。仅 `after` 和 `stream` 可以改变。游标也可用 `Last-Event-ID` 请求头传入，两者都出现时均须合法，取较大者。例如首轮断流后，可用同一个键重取 JSON。

```sh
curl "$CHAT_URL" \
  -H "Authorization: Bearer ${AGENT_API_KEY:?}" \
  -H "Idempotency-Key: ${REQUEST_ID:?}" \
  -H 'Content-Type: application/json' \
  --data '{"input":"请介绍可用的服务","after":"3","stream":false}'
```

## 非流式 JSON

HTTP 200 表示已有终态。仅 `status=succeeded` 时可取最终 `text`。返回的 `nextCursor` 是字符串。

```json
{"sessionId":"10000000-0000-4000-8000-000000000001","runId":"20000000-0000-4000-8000-000000000002","status":"succeeded","text":"可以帮你查询订单。","nextCursor":"6"}
```

| status | code | 处理 |
|---|---|---|
| succeeded | 无 | 展示 text，允许空字符串 |
| failed | RUN_FAILED | 展示错误，核对运行记录 |
| cancelled | RUN_CANCELLED | 已取消，外部副作用仍需核对 |
| timed_out | RUN_TIMED_OUT | 运行超时，核对实际执行状态 |
| unknown | RUN_UNKNOWN | 结果未知，禁止自动重复执行 |

非成功终态返回 `code` 和 `message`，无 `text`。服务端等待窗口默认 300 秒。窗口结束仍未取得终态时返回 HTTP 202，正文含 `sessionId`、`status: "pending"`、`code: "RUN_PENDING"`、`message` 和 `nextCursor`。尚未关联到运行时无 `runId`。可用原键和游标重连，继续观察这次执行。

## 流式 SSE

HTTP 200，`text/event-stream; charset=utf-8`。每条记录以空行结束，`data` 为一行 JSON。测试合同的 `sseEvent` 使用解析后的 `{event, data, id?}`，其中 id 仅在当前帧实际携带该行时填写。

```text
event: run.accepted
data: {"sessionId":"10000000-0000-4000-8000-000000000001","accepted":true}

id: 6
event: run.completed
data: {"sessionId":"10000000-0000-4000-8000-000000000001","runId":"20000000-0000-4000-8000-000000000002","status":"succeeded","text":"可以帮你查询订单。"}

```

| event | data |
|---|---|
| run.accepted | 已受理，含 sessionId 和 accepted=true，无 id |
| run.pending | 尚未关联运行时含 sessionId、message。等待窗口结束的最后一帧另含 status=pending、code=RUN_PENDING，及可选 runId |
| run.started | 运行开始，含 sessionId 和 runId |
| run.progress | 含 sessionId、runId 和 status，可为 running、cancel_requested、waiting_input 或 waiting_tool_confirmation |
| message.completed | 已生成一条消息，有文本时返回 output。此时仍需等待终态 |
| run.completed | 成功终态，字段同非流式成功结果，游标由 id 携带 |
| run.failed | 其余四种终态，字段同非流式非成功结果，游标由 id 携带 |
| stream.error | 观察链路异常，含 code=STREAM_UNAVAILABLE 和 message，无 id。核对授权后以原键重连 |

同一 id 可能用于多条进度或终态帧。游标可能跳号，已处理的消息不会随游标重放，当前终态可能再次返回。客户端按运行归并终态，不能仅按 id 丢弃最后一帧。断开连接不会取消运行。该接口不返回模型原始事件、工具明细或调试轨迹。

## 文件与错误

先 GET 文件能力，`{"enabled":true,"scriptFiles":false}` 表示已接入文件服务，当前不能通过脚本处理文件。下例的 `orders.csv` 包含一笔金额为 0 的合成订单，使用非流式响应。先按上文设置 `CHAT_URL` 和 `AGENT_API_KEY`，再用以下命令发送新一轮附件请求。

```sh
export REQUEST_ID=$(uuidgen)
curl "$CHAT_URL" \
  -H "Authorization: Bearer ${AGENT_API_KEY:?}" \
  -H "Idempotency-Key: ${REQUEST_ID:?}" \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json' \
  --data-binary '{"input":"请读取附件并汇总订单金额。","stream":false,"fileAccess":true,"attachments":[{"name":"orders.csv","contentBase64":"b3JkZXJJZCxhbW91bnQKQTAwMSwwCg=="}]}'
```

用 `openssl base64 -A -in orders.csv` 为自己的文件生成标准 Base64，替换示例中的文件名和编码。若更换附件，务必使用新的幂等键。下载结果文件时，把终态中的三个 ID 设为对应环境变量。

```sh
curl --fail --output result.bin \
  -H "Authorization: Bearer ${AGENT_API_KEY:?}" \
  "$CHAT_URL/agent-session-files/${SESSION_ID:?}/${RUN_ID:?}/${FILE_ID:?}"
```

每批最多 8 个文件，单文件最多 1 MiB，总量最多 2 MiB。服务端另行校验 UTF-8、NFC、文件名、扩展名、Base64 规范形式、解码大小及同名冲突，详见[沙箱附件和生成文件](sandbox-files-v1.md)。

终态中可选的 `attachments` 和 `generatedFiles` 只包含 `id,name,size,sha256`。用所在终态的会话、运行和文件 ID 调用上表 GET 下载，成功返回 `application/octet-stream`、`Content-Disposition: attachment`、`X-Content-Type-Options: nosniff` 和 `Cache-Control: private, no-store`。禁止采用模型回复里的链接替代授权下载。

| HTTP | 常见原因 |
|---|---|
| 400 | 缺少幂等键、消息非法、INVALID_STREAM、INVALID_EVENT_CURSOR、QUERY_NOT_ALLOWED 或附件校验失败 |
| 401 / 403 | 密钥失效、访问空间或应用未获授权 |
| 404 | 会话或文件不存在，或不属于当前调用身份 |
| 409 | IDEMPOTENCY_CONFLICT、SESSION_FILES_DISABLED 或 DELIVERY_RESULT_UNKNOWN。结果未知时先核对运行，勿自动重发 |
| 413 / 429 | 请求过大，或超过限流、并发配额 |
| 503 | 观察服务不可用，已受理的请求应沿用原键核对 |

SSE 响应头发出前的请求错误也可能是 JSON。客户端应先检查状态码和响应类型，再处理 SSE 或 JSON 正文。
