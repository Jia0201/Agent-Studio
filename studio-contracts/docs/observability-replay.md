# 评测只读回溯 v1

本文保留按 Run 或 Trace 读取已采集证据的只读合同。旧 Python 命令行客户端已退役。下文的环境变量、标准输出和退出码仅约定独立只读客户端的行为。

当前[Java 评测服务](../../studio-eval-java/README.md)提供 `trace_replay` 评测和 `POST /v1/datasets/from-traces` 导入。后者会创建评测集。两者均不能替代只读核验，也不得复用本合同的专用凭据。只读核验不得启动实验、触发模型、工具或评分器、上报或写入数据。

## 绑定一个空间

在观测服务的 MySQL 模式下，为该用途分配独立身份，按[身份合同](../schemas/observability-principal.v1.schema.json)登记令牌摘要，权限严格为 `["read"]`。评测端以只读文件挂载原始令牌。每个进程仅使用受信配置指定的一个租户及空间。不要把令牌写入命令行、仓库或样例文件。

| 评测进程环境变量 | 值 |
| --- | --- |
| `STUDIO_EVAL_REPLAY_URL` | 观测服务 HTTPS 源站，不含路径、查询或凭据信息。仅本机 `127.0.0.1` 和 `[::1]` 可用 HTTP |
| `STUDIO_EVAL_REPLAY_TOKEN_FILE` | 专用 Bearer 令牌文件路径 |
| `STUDIO_EVAL_REPLAY_TENANT_ID` | 预期租户 ID |
| `STUDIO_EVAL_REPLAY_WORKSPACE_ID` | 预期空间 ID |

查询须在 `run_id` 和 `trace_id` 中二选一，见[合成样例](../fixtures/observability-replay.json)。在仓库根目录运行 `node --test studio-contracts/test/observability-replay.test.mjs` 可离线验证合同。

## 交互与校验

- 只发一次 `GET /v1/runs/{run_id}` 或 `GET /v1/traces/{trace_id}`，携带独立 Bearer 令牌。不透传用户请求头，不接受调用者指定空间，不跟随重定向，不走环境代理，不自动重试。
- 仅接受 200 JSON。响应头 `X-Studio-Tenant` 和 `X-Studio-Workspace` 必须与配置逐一匹配，且 `X-Studio-Read-Only` 必须为 `1`。缺少这些身份信息的本地 SQLite 响应会被拒绝。
- 按运行查询时，目标 Run 必须出现在某个 Span 中。子 Run 命中时保留原 Trace 的主 Run。按 Trace 查询时，标识必须与请求相同。每个 Span、评测与异常必须属于返回的 Trace。Span 数量必须与汇总一致，标识不能重复。
- 标准输出遵守[回溯合同](../schemas/observability-replay.v1.schema.json)。保留运行状态、耗时、用量、调用关系、工具名、模型名、已有评分和异常分类。状态和用量为观测端原值，不推断缺失原因。输出不含输入输出正文、推理文本、原始参数、事件、评分解释或元数据。
- 仅当唯一根 Agent Span 上报完整运行证据时，顶层才包含 `evidence`。官方 AgentScope 服务使用 `official_run_window`，执行网关使用 `gateway_run_window`。来源与引擎版本必须符合[合同](../schemas/observability-replay.v1.schema.json)中的配对清单，禁止按运行名称推断或跨来源替换。
- 保留 `run_status`、`engine`、字符串形式的 `configuration_revision` 和 `usage_captured=false`。用量和成本未采集，即使历史汇总字段为 0 也不能认定为零消耗。只有根 Span 实际上报有效 UUID 时才包含 `attempt_id`。旧记录、子 Span、缺失或不合法的证据不会生成补全值。
- 退出码 0 表示证据读取成功，包括读取到失败或在途运行。退出码 1 表示读取失败，标准错误仅给出稳定错误码。参数格式错误由命令行解析器返回 2。

| 错误码 | 含义 |
| --- | --- |
| `REPLAY_CONFIG` / `INVALID_LOOKUP` | 连接配置、令牌文件或查询标识无效 |
| `REPLAY_SCOPE` | 读身份、租户或空间校验失败 |
| `REPLAY_HTTP_<状态码>` | 上游拒绝、未找到或其他非 200 响应 |
| `REPLAY_TRANSPORT` / `REPLAY_TIMEOUT` | 传输异常、单次 I/O 超过 10 秒或整个请求超过 15 秒 |
| `REPLAY_TOO_LARGE` / `INVALID_DETAIL` | 超过 8 MiB、非预期编码、数据格式或归属不一致 |

停用时移除评测端的专用配置和令牌挂载，并在观测服务撤销对应身份。无需调整业务数据库。
