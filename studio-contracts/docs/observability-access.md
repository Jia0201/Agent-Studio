# 观测 HTTP 访问合同 v1

观测库按租户和空间隔离。Java 平台检查登录会话、成员资格和观测读取权限，独立观测服务验证调用身份并将有效范围绑定到一次请求。遥测属性、URL 参数、Cookie、普通租户头和正文都不能指定数据库范围。

## 身份和权限

生产设置 `STUDIO_OBS_BACKEND=mysql`，至少配置一个身份来源。启动时校验配置，失败即停止。运行包使用独立 MySQL 库，H2 仅用于隔离的 Maven 测试。只允许通过受信网络传输，跨主机时使用 TLS。

| 来源 | 绑定方式 | 权限 |
| --- | --- | --- |
| 采集器、评测或管理服务 | 服务端挂载 `STUDIO_OBS_PRINCIPALS_FILE`，按 Bearer 的 SHA-256 摘要匹配一条记录 | 仅记录内明确授予的权限 |
| 简易采集器 | 服务端配置 `STUDIO_OBS_INGEST_TOKEN_SHA256`、`STUDIO_OBS_INGEST_TOKEN_TENANT` 和 `STUDIO_OBS_INGEST_TOKEN_WORKSPACE` | `STUDIO_OBS_INGEST_TOKEN_PERMISSIONS` 未设置或留空时仅 `ingest` |
| 平台读取代理、[评测回溯](evaluation-access.md) | `STUDIO_OBS_PROXY_SECRET` 签名，仅服务间持有 | 仅 `read` |

升级后，曾依赖简易令牌隐含读权限的查询会收到 403。请给查询端分配独立的 `read` 主体。显式配置的权限不变。不要在简易配置和主体文件中复用同一令牌摘要。

开发或测试环境完全未配置身份时，服务保留本机回环调试入口，不能用它验证采集身份权限。共享环境应显式配置身份，生产环境缺少身份会拒绝启动。

主体文件为非空 JSON 数组。每项执行[主体校验](../schemas/observability-principal.v1.schema.json)，一个令牌摘要只能出现一次。每个主体使用独立随机令牌，避免复用账号令牌或数据库凭据。文件只存令牌的 UTF-8 字节计算出的 SHA-256 小写十六进制摘要。更换密钥或授权后重启服务。样例均为合成测试数据，不可用于部署。

平台推送必须同时发送 `X-Studio-Expected-Tenant` 和 `X-Studio-Expected-Workspace`，分别携带经过授权的运行租户和空间。仅将这两个值与 Bearer 已绑定的范围比较，不能据此选择身份。其他 Bearer 客户端可选用这一对头。出现任意一个时，缺少另一个、头重复、与凭据不符或尝试配合代理签名使用都返回 403，写入前拒绝。

| 权限 | HTTP 路由 |
| --- | --- |
| 无 | GET `/healthz`、`/readyz`，仅服务状态 |
| read | GET `/v1/agents`、`/v1/calls`、`/v1/traces`、`/v1/traces/{trace_id}`、`/v1/runs/{run_id}`、`/v1/anomalies`、`/v1/evaluations`、`/v1/metrics/overview`、`/v1/pipeline/status`、`/v1/config/otlp-snippets` |
| ingest | POST `/v1/traces`、`/v1/logs`、`/v1/metrics`、`/v1/spans`、`/v1/ingest/studio-events`、`/v1/evaluations` |
| admin | `/v1/alerts` 和全部子路由。没有隐含 read 或 ingest 权限 |

事件由所在空间的采集身份主动推送。观测服务不借用全局平台凭据拉取会话。

## 智能体与执行链路

工作台通过 `/api/observability` 只读代理访问下列接口。各层独立校验身份和工作空间，普通读取签名不能读取或搜索调试正文。

| 触发操作 | GET 路径 | 查询范围 |
| --- | --- | --- |
| 进入链路观测、翻页或按 ID 和名称搜索 | `/v1/agents?limit=12&offset=0` | 当前工作空间按根智能体分组，最近调用时间降序、ID 升序。仅返回当前页的标识、名称、次数、异常数、模型和工具调用数及最近调用时间。无正文、Span 或告警明细。 |
| 点选智能体 | `/v1/calls?agent_id=support&limit=12&offset=0` | 每行一次调用，含 Trace ID、Session ID、状态、时间、Span 和告警数量及最多 512 字符的授权提问摘要。缺失 ID 传 `missing_agent=true`，与 `agent_id` 互斥。主动选择全部调用时省略二者。 |
| 点选对话或通过 Trace ID 直达 | `/v1/traces/{trace_id}` | 仅所选链路的 Span 树、授权正文、推理、评测和告警。 |
| 打开概览 | `/v1/metrics/overview` | 独立读取全局统计。 |

两种分页均接受 `q`、`limit` 和 `offset`，默认 12 条，分页约束和响应字段同下方 Trace 列表。智能体按名称或 ID 字面匹配。对话另外支持 `status`、`has_anomalies`，仅显式关键词检索时才匹配工具及已授权的回复内容，响应不包含回复。示例和字段约束见[执行记录契约](../schemas/observability-execution.v1.schema.json)。

- 平台在同一批次按父节点在前的顺序发送根和已配对的模型、工具、成员执行跨度，最多 500 个。带正文的批次只允许首项有 `turn_preview`，原始请求整体签名。其余项必须同 Trace、会话、运行和服务，时间落在直接父节点内，ID 唯一。归属冲突或夹带正文时整批拒绝。原有单根记录保持兼容。详见[字段约束](../schemas/observability-execution.v1.schema.json)和[示例](../fixtures/observability-execution.json)。

## Trace 列表分页

兼容接口 `GET /api/observability/v1/traces` 保留原有响应，平台原样签名转发到 `GET /v1/traces`。可选的 `limit` 为 1 到 200，默认 50，`offset` 为从 0 开始的匹配记录偏移量，默认 0，上限 2147483647。两个参数各限一个十进制整数。响应包含 `items`、匹配总数 `total`、`limit` 和 `offset`。先限定租户、工作空间和筛选条件，再按开始时间、Trace ID 依次降序排列。关键词搜索在既有扫描上限内匹配授权内容，只对命中项计数和分页。

| 请求示例 | 预期 |
| --- | --- |
| 有 76 条匹配记录，`?limit=12&offset=72` | 200，返回最后 4 条，total 为 76 |
| 有 76 条匹配记录，`?limit=12&offset=76` | 200，items 为空，total 仍为 76 |
| `?limit=0`、`?limit=201`、`?offset=-1`、空值、重复值或非整数 | 观测服务返回 422，工作台代理返回 400 |

## 平台签名

Java 平台将 `/api/observability/v1/…` 中的白名单 GET 转给观测服务的 `/v1/…`。平台端通过 `STUDIO_OBS_PROXY_ENABLED=true` 显式启用，设置 `STUDIO_OBS_URL`。非回环目标额外要求 `STUDIO_TRUSTED_OBS_ORIGIN` 精确匹配。当前租户及当前空间的有效成员共享本空间内的链路和汇总数据，所有角色均可读取。平台按登录会话核验两层成员关系，签名时使用实际发送给观测服务的路径。

| 工作台请求示例 | 预期 |
|---|---|
| 普通成员访问 `GET /api/observability/v1/metrics/overview` 和 `GET /api/observability/v1/traces` | 200，范围为当前空间，包含同空间其他成员的链路 |
| 成员切换空间后查上一空间独有的链路 | 404，不复用上一空间的响应 |
| 会话已撤销或当前成员关系已停用 | 401，拒绝转发 |
| 带 `?tenant_id=other` 或 `?workspace_id=other` 查询列表 | 400，拒绝转发 |
| 任何成员向观测代理 POST 数据 | 405，代理只读 |

只代理上表 read 路由，禁止任意 URL、自动重定向、客户端透传身份头或登录凭据。平台和观测服务共享至少 32 字节的 UTF-8 只读签名密钥。开启评测回溯时，受信评测服务也使用该密钥签名。采集写入使用单独的空间凭据。每次 GET 都生成新 nonce，以下头各一次，不能与 Authorization 混用。

| Header | 值 |
| --- | --- |
| X-Studio-Tenant | 已验证的租户 ID |
| X-Studio-Workspace | 已验证的空间 ID |
| X-Studio-Subject | 登录主体 ID |
| X-Studio-Timestamp | Unix 时间整秒十进制，允许前后 60 秒 |
| X-Studio-Nonce | 小写 UUID，保留连字符 |
| X-Studio-Signature | 以下内容的 HMAC-SHA256 小写十六进制 |

三个 ID 均匹配 `[A-Za-z0-9_.:@-]{1,64}`。按下列顺序用单个 LF 拼接 UTF-8 字节，结尾无换行。路径与查询都取发送时的原始编码，不重新排序或解码，无查询时保留该空行。代理与服务之间不能修改路径和编码。

```text
studio-obs-v1
GET
rawPath
rawQueryWithoutQuestionMark
tenantId
workspaceId
subjectId
timestamp
nonce
```

采集器在单进程内拒绝有效窗口内已签名的重复 nonce。多副本部署须在受信入口统一处理重放。签名只允许读取，不授权任何状态变更。

## 响应和隐私

MySQL 身份校验通过的业务 GET 返回 `X-Studio-Tenant`、`X-Studio-Workspace`。权限恰为 read 时另有 `X-Studio-Read-Only: 1`。读取代理与评测服务在使用成功响应前核对这三个头，缺失或不符时拒绝结果。业务响应一律禁止缓存。

- 401 表示缺少或无效的凭据，403 表示无权限，查询不到本空间的记录返回 404。
- OTLP 解析错误为 400，请求体超出 `STUDIO_OBS_MAX_REQUEST_BYTES`（默认 4 MiB）为 413，结构校验失败为 422。错误不回显输入。
- MySQL 下 `STUDIO_OBS_CAPTURE_CONTENT` 默认关闭。禁用后移除正文预览、错误内容、事件和自定义属性、日志正文、评测说明及标签，保留 IDs、服务名、操作名、工具名、模型名、数值和时间。上游不得将正文或机密写入标识符和名称。
- `STUDIO_OBS_REDACT_PII` 必须开启。历史数据不会被覆盖，关闭采集时同步隐藏历史预览和详情正文。

## 工作台调试对话正文

当前空间的有效成员可在观测中心查看和搜索本空间智能体调试的脱敏提问与最终公开回复。成员身份必须在每次请求时由平台重新确认。独立的 `STUDIO_OBS_TURN_SECRET` 只供平台与观测服务使用，至少 32 字节，不能与只读代理密钥相同。未配置时平台不发送正文、观测服务不返回或检索这类正文。通用 `STUDIO_OBS_CAPTURE_CONTENT` 仍默认关闭，不控制该专用通道。

- 写入仍要求空间 ingest 凭据。仅 `POST /v1/spans` 的单个终态平台根 Span 可附加 `turn_preview` 对象，位于 `spans[0]` 内。仅允许可选字符串 `query`、`reply`。只采集已确定归属的用户消息与成功的最终答案，流式文本合并后脱敏、限长，不能用错误、推理、工具或子 Agent 数据补空。无正文仍可发送元数据。
- 写入附加唯一 `X-Studio-Turn-Signature`，值为专用密钥 HMAC-SHA256 小写十六进制。原文按 LF 拼接 `studio-obs-turn-v1`、`POST`、`/v1/spans`、租户 ID、空间 ID、原始请求体 SHA-256 小写十六进制，无结尾换行。绑定的租户与空间来自已验证的采集凭据。
- 工作台读取保留原签名，额外用专用密钥对相同的九行签名原文签名，第一行改为 `studio-obs-turn-v1`，放在唯一 `X-Studio-Turn-Signature`。缺失附加签名的只读代理、评测回溯及普通 Bearer 身份不得访问这类正文。不得透传客户端签名或自报的租户、空间和角色。
- 授权后仅在链路摘要及对应根 Span 的 `input_preview`、`output_preview` 展示。按 `q` 匹配允许访问的脱敏正文和原有元数据，先过滤后统计与分页。关闭专用通道时已有正文不可搜索和显示。历史未采集的记录保持空值。正文使用既有长度限制，跟随所属链路保存，不增加外部日志、事件或评测的采集范围。

| 示例 | 预期 |
|---|---|
| 已验证的成功根 Span 附加 `"turn_preview":{"query":"订单状态","reply":"已发货"}` | 200，同空间有效成员可按“已发货”查询 |
| 仅有普通只读签名，请求 `GET /v1/traces?q=已发货` | 仅在原本允许的元数据中匹配，不返回调试正文 |
| 有空间采集身份，携带 `turn_preview` 但缺少专用签名 | 422，整批拒绝 |
| 使用其他空间的专用签名或在签名后改写请求体 | 401 |
| 专用签名有效，失败轮次附带回复或正文含 `reasoning` | 422，整批拒绝 |

## Debug 定位

平台运行按租户、空间、会话和运行派生同一个 Trace ID，格式为 32 位小写十六进制。Session ID 指向可含多轮对话的会话。运行和尝试标识仍可用于旧定位接口。

| 登录后 GET 路由 | 响应 |
| --- | --- |
| `/api/agent-traces/{traceId}?sessionId={sessionId}` | 返回该会话中匹配 Trace ID 的 `{run}`。没有匹配时返回 404，不切换会话 |
| `/api/agent-traces/{traceId}` | 从作用域内已采集的定位索引查找，并用运行源事件重新核对 |
| `/api/agent-sessions/{sessionId}/runs` | 返回该会话可供选择的 `{items}` |
| `/api/agent-builder/sessions/{id}/debug/steps?runId={uuid}` | 历史创建助手链路仅有根节点时，按[单轮查询约定](agent-builder.md)补充当前用户该轮的步骤。无权读取时保留原链路。 |

Debug 按执行会话的访问权限判定，同空间的观测读取权限不授予其他成员的 Debug 正文权限。`run.traceId` 表示可用于关联的链路标识，观测服务是否已收到该链路以观测查询为准。

[签名向量](../fixtures/observability-proxy.json)和[主体正反例](../fixtures/observability-principal.json)供多语言实现共用。从仓库根目录执行 `node --test studio-contracts/test/observability-principal.test.mjs` 和 `./mvnw -f studio-observability/pom.xml test`。

## 日志及指标回读

MySQL 模式另外提供只读 GET `/v1/traces/{trace_id}/signals?after=0&limit=100`。Java 代理走相同验签。结果按当前空间该链路的雪花 ID 升序，严格大于 after。limit 为 1 到 500。ID 始终以十进制字符串返回，避免浏览器大整数精度损失。日志和指标可以在 Span 之前到达，没有可见记录时返回空页。

```json
{
  "items": [
    {"id": "9007199254740993", "kind": "log", "data": {"timestamp_ms": 1798800000100, "severity": "INFO", "body": "", "event_name": null, "trace_id": "t1", "span_id": null, "service_name": "service", "attributes": {}}},
    {"id": "9007199254740994", "kind": "metric", "data": {"timestamp_ms": 1798800000200, "name": "tokens", "unit": "token", "value": 0, "service_name": "service", "attributes": {"trace_id": "t1"}}}
  ],
  "next_after": "9007199254740994"
}
```

继续读取时传回 next_after，空页为 `{"items":[],"next_after":null}`。禁采时日志 body 为空，清空自定义属性，指标只保留合法关联键 `attributes.trace_id`。兼容 `trace.id`、`studio.trace.id`，若多个值冲突则拒绝批次。after 为非负有符号 64 位整数，超界或非法参数返回 422。参见[响应定义](../schemas/observability-signals.v1.schema.json)和[正反例](../fixtures/observability-signals.json)。

## 服务端推送

[Java](../../studio-observability/integrations/java/OtlpSpanEmitter.java) 的 `OtlpSpanEmitter.fromEnv()` 和 [Node.js](../../studio-observability/integrations/ts/otlpTracer.ts) 的 `StudioSpanPusher.fromEnv()` 从服务端环境读取 `STUDIO_OBS_URL` 与 `STUDIO_OBS_INGEST_TOKEN`。每个实例绑定一个仅具 ingest 权限的空间身份。跨空间不得复用一个发送队列。非回环目标使用 HTTPS 且须与 `STUDIO_TRUSTED_OBS_ORIGIN` 精确匹配。发送端禁止重定向，不转发用户登录令牌，不将采集令牌放入前端构建配置。这两个发送器上报结构化 JSON 到 `POST /v1/spans`。

`/v1/traces`、`/v1/logs`、`/v1/metrics` 接收未压缩的 OTLP/HTTP JSON。Java Agent 的 Protobuf 输出先交给[本机 Collector](../../studio-observability/README.md#接入-java-agent)，由它转换编码并携带采集令牌。
