# 观测 HTTP 访问合同 v1

观测库按租户和空间隔离。Java 平台检查登录会话、成员资格和观测读取权限，独立观测服务验证调用身份并将有效范围绑定到一次请求。遥测属性、URL 参数、Cookie、普通租户头和正文都不能指定数据库范围。

## 身份和权限

生产设置 `STUDIO_OBS_BACKEND=mysql`，至少配置一个身份来源。启动时校验配置，失败即停止，没有 SQLite 回退。只允许通过受信网络传输，跨主机时使用 TLS。

| 来源 | 绑定方式 | 权限 |
| --- | --- | --- |
| 采集器、评测或管理服务 | 服务端挂载 `STUDIO_OBS_PRINCIPALS_FILE`，按 Bearer 的 SHA-256 摘要匹配一条记录 | 仅记录内明确授予的权限 |
| 平台读取代理、[评测回溯](evaluation-access.md) | `STUDIO_OBS_PROXY_SECRET` 签名，仅服务间持有 | 仅 `read` |

文件为非空 JSON 数组。每项执行[主体校验](../schemas/observability-principal.v1.schema.json)，一个令牌摘要只能出现一次。每个主体使用独立随机令牌，避免复用账号令牌或数据库凭据。文件只存令牌的 UTF-8 字节计算出的 SHA-256 小写十六进制摘要。更换密钥或授权后重启服务。样例均为合成测试数据，不可用于部署。

平台推送必须同时发送 `X-Studio-Expected-Tenant` 和 `X-Studio-Expected-Workspace`，分别携带经过授权的运行租户和空间。仅将这两个值与 Bearer 已绑定的范围比较，不能据此选择身份。其他 Bearer 客户端可选用这一对头。出现任意一个时，缺少另一个、头重复、与凭据不符或尝试在 SQLite 和签名代理模式使用都返回 403，写入前拒绝。

| 权限 | HTTP 路由 |
| --- | --- |
| 无 | GET `/healthz`、`/readyz`，仅服务状态 |
| read | GET `/v1/traces`、`/v1/traces/{trace_id}`、`/v1/runs/{run_id}`、`/v1/anomalies`、`/v1/evaluations`、`/v1/metrics/overview`、`/v1/pipeline/status`、`/v1/config/otlp-snippets` |
| ingest | POST `/v1/traces`、`/v1/logs`、`/v1/metrics`、`/v1/spans`、`/v1/ingest/studio-events`、`/v1/evaluations` |
| admin | `/v1/alerts` 和全部子路由。没有隐含 read 或 ingest 权限 |

MySQL 下拒绝通过 `/v1/sync/platform-session` 借用全局平台凭据拉取证据。由该空间的采集身份推送事件。SQLite 仅供本机兼容测试，不可经代理提供多租户服务。它不提供已验证范围响应头。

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
- OTLP 解析错误为 400，请求体超出 `STUDIO_OBS_MAX_REQUEST_BYTES`（默认 8 MiB）为 413，结构校验失败为 422。错误不回显输入。
- MySQL 下 `STUDIO_OBS_CAPTURE_CONTENT` 默认关闭。禁用后移除正文预览、错误内容、事件和自定义属性、日志正文、评测说明及标签，保留 IDs、服务名、操作名、工具名、模型名、数值和时间。上游不得将正文或机密写入标识符和名称。
- `STUDIO_OBS_REDACT_PII` 默认开启。历史数据不会被覆盖，关闭采集时同步隐藏历史预览和详情正文。

## Debug 定位

平台运行按租户、空间、会话和运行派生同一个 Trace ID，格式为 32 位小写十六进制。Session ID 指向可含多轮对话的会话。运行和尝试标识仍可用于旧定位接口。

| 登录后 GET 路由 | 响应 |
| --- | --- |
| `/api/agent-traces/{traceId}?sessionId={sessionId}` | 返回该会话中匹配 Trace ID 的 `{run}`。没有匹配时返回 404，不切换会话 |
| `/api/agent-traces/{traceId}` | 从作用域内已采集的定位索引查找，并用运行源事件重新核对 |
| `/api/agent-sessions/{sessionId}/runs` | 返回该会话可供选择的 `{items}` |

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

Java 的 `OtlpSpanEmitter.fromEnv()`、Node.js 的 `StudioSpanPusher.fromEnv()` 和 Python 的 `OtlpJsonHttpSpanExporter.from_env()` 从服务端环境读取 `STUDIO_OBS_URL` 与 `STUDIO_OBS_INGEST_TOKEN`。每个实例绑定一个仅具 ingest 权限的空间身份。跨空间不得复用一个发送队列。非回环目标使用 HTTPS 且须与 `STUDIO_TRUSTED_OBS_ORIGIN` 精确匹配。发送端禁止重定向，不转发用户登录令牌，不将采集令牌放入前端构建配置。原未鉴权构造方式只适合本机兼容测试。
