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

种子、扩写、候选与基线执行、评测助手判分统一通过平台配置的 Agent 执行网关。只接受 `execution` 或 `required` 模式的受控会话，并保留整会话隔离要求。未配置网关或关闭受控会话时，真实任务不可用，不切换到原生直连、独立模型调用或模拟评分。已派发但结果未知的请求不得自动重发。

平台通过[网关事件推送](gateway-event-socket.md)提交和接收执行结果。断线只续订原运行。候选和基线按请求键、会话、发布版本、输入事件及运行标识匹配，无法确认则返回 `EVALUATION_RESULT_UNKNOWN`。浏览器只接收评测所需的结果与回执，不能传入或接收网关原始帧。

旧版 `POST /api/agent-test-batches` 同样要求受控网关及事件通道。新批次通过原连接消费终态，`GET /api/agent-test-batches/{id}` 读取批次记录中的运行标识和断言结果。回执缺失或执行记录冲突时保留 `unknown`，重复提交同一批次不会重发已认领的用例。升级前的批次仍支持显式历史查询。

两类评测只采集当前运行内主、子智能体的 `tool.call` 和 `agent.tool_use`。工具名读取 `payload.toolName` 或旧字段 `payload.name`，必须是非空白字符串，最多 256 个字符。两个字段同时出现时必须相同。缺名、非法或冲突时，机评在判分前报 `EVALUATION_TARGET_FAILED`，旧批测中依赖工具断言的用例标记为 `observation_unavailable`。机评按调用顺序记录名称、`observed` 状态和空的 `arguments` 对象，旧批测只保留去重后的工具名称。工具原始参数和结果不进入这些记录。

离线 `POST /experiments` 使用 [offline_experiment 和 offline_target](../schemas/evaluation-agent.v1.schema.json)。平台和评测服务均在执行前校验完整请求。历史记录仍可读取。真实评测使用已确认的评测集和 `POST /jobs`。

| 字段 | 约束 |
|---|---|
| `suite_id`、`suite_version_id` | 至少提供一个非空标识。同时提供时必须对应同一评测集 |
| `trials` | 1 至 20 的整数。省略时为 1，拒绝零值、越界、空值和字符串 |
| `emit_to_observability` | 布尔值。省略时遵循服务端观测配置，传 `false` 禁止本次上报 |
| `candidate_target`、`baseline_target` | 省略时使用本地模拟。仅允许 `local_simulator` 或 `trace_replay`。只有本地模拟可指定 `simulated_profile`。指定基线目标时必传 `baseline_version_id` |

顶层未知字段返回 400 和 `INVALID_EVALUATION_FIELD`。目标对象中传入 `openai_compatible`、模型、地址、提示词或凭据等非法参数返回 400 和 `INVALID_EVALUATION_TARGET`。离线实验的 `llm_rubric` 只做本地估算，保留 `heuristic_fallback` 标记，不触发模型请求。

下表中的路径相对 `/api/eval/v1`。生成、确认、提交机评和提交资源检查均要求以小写 UUID 作为 `Idempotency-Key`。请求字段、数量限制和模型结果见[协议](../schemas/evaluation-agent.v1.schema.json)与[示例](../fixtures/evaluation-agent.json)。浏览器只能选择本空间可用的模型部署和本人有权使用的发布版本。

| 操作 | 请求与回执 |
|---|---|
| 生成种子 | `POST /generations` 传 `stage=seed`、`deployment_id`、`scenario`、`criteria`、`materials`、`count`，可附 `conversation_id`。返回 `items` 和 `run_id` |
| 扩写 | `POST /generations` 传 `stage=expand`，附上校对后的 `seeds` 和 `confirmed_seeds=true`。这个标记只确定扩写输入 |
| 人工确认 | 先用原评测集接口保存版本，再用 `POST /approvals` 提交 `suite_id` 和 `suite_version_id`，成功返回 `{"approved":true}`。确认操作不会运行目标 |
| 查询确认 | `GET /approvals/{suite_version_id}` 返回当前用户在本租户、本空间对此版本的确认状态。版本改变后重新确认 |
| 发起机评 | `POST /jobs` 传两个评测集标识、`candidate_version_id`、可选的不同版本 `baseline_version_id`、`judge_deployment_id`、`trials` 和 `confirmed_run_count`。首次受理返回 202 和 `request_id`、`status=running` |
| 查询任务 | `GET /jobs/{request_id}` 返回 `running`、`completed`、`failed` 或 `unknown`。完成时附 `experiment`，失败或结果未知时附 `code`。原请求号即提交时的幂等键 |

工作台每次打开编制向导生成一个小写 UUID，作为种子生成和扩写共用的 `conversation_id`。同一用户在同一租户、空间和模型部署下连续提交时复用该向导的生成助手会话。每次新操作使用不同的幂等键，核对未知结果时保留原键和原请求。平台只将业务会话编号用于绑定，不把编号交给模型，也不允许客户端指定底座会话。旧客户端省略此字段时仍按单次生成处理。

`POST /generations` 沿用[内置助手会话冲突约定](agent-builder.md#其他内置助手的会话绑定)。同一会话首轮尚在处理时，另一个请求键收到 HTTP 409 和 `BUILDER_OPERATION_IN_PROGRESS`。已绑定会话与部署不匹配时返回 HTTP 409 和 `BUILDER_DEFINITION_MISMATCH`。使用被拒请求的原键和相同正文核对时，保留原状态码和错误码，不再次调用助手。无法确认投递结果时仍返回 `EVALUATION_RESULT_UNKNOWN`。

每个机评任务中，不同用例可并行执行。每个用例的候选版本和基线版本各有独立的评测助手会话。同一用例、同一版本的重复试验依次复用该评测助手会话，每次请求只传本题标准、预期和本轮证据。任务标识、版本归属和通过阈值由平台管理。被测智能体每次试验仍使用独立会话，避免先前答案影响重复采样。每次试验和每次机评都有各自的运行编号。

受理新任务前，平台按当前用户和空间核对候选、基线发布版本固定的模型部署。部署及其指定修订仍可用时，沿用该修订。若部署已删除或修订不可见，`POST /jobs` 返回 HTTP 422 和 `EVALUATION_TARGET_MODEL_UNAVAILABLE`，不创建执行会话、不调用模型，也不改用默认模型。已经受理的请求仍按原请求编号查回执。

原文件在浏览器内提取文本。生成和扩写均将文档名与校对后的正文发给所选模型。最多 6 份，单份正文最多 16,000 字，合计最多 24,000 字，连同种子问题、预期和评分要点最多 48,000 字。每次生成 1 至 20 条。生成结果回执加密存储。用户应先移除凭据及其他敏感内容。

评测集的 `evaluation_plan` 固定 `scenario`、`criteria`、`threshold` 和 `seeds`。实际执行的 `cases` 包含种子和扩写用例，按前序问题与当前问题的组合去重，每条至少有参考答案或一项评分要点。通过工作台新建带方案的评测集时，种子之外需要至少一条独立测试用例。已有评测集可以就地选取种子并确认。

审批与启动都读取最新评测集并校验版本。未确认返回 `EVALUATION_APPROVAL_REQUIRED`，版本过期返回 `EVALUATION_VERSION_CHANGED`。运行量 `confirmed_run_count` 为用例数 × 独立重复轮次（1 至 5）× 版本数（1 或 2）。取消原单次 50 次的限制。每次成功的目标执行另有一次独立机评。重复查询和重放相同请求不会重复派发。执行结果不明时先查原任务和历史记录。

用例可以通过 `context_queries` 提供最多 20 个前序问题。有前序问题时，提交任务须选 `context_mode`。选择 `single` 仅发送当前问题，选择 `continue` 在同一目标会话依次发送前序问题和当前问题，以最后一轮为判分对象。各用例、版本和独立尝试隔离。工作台同时发送 `confirmed_turn_count`，值为运行量加上实际加载的前序轮数乘以独立重复轮次和版本数。平台复算数量，若不一致则拒绝执行。进度字段 `completed_cases`、`total_cases` 按用例计。

平台使用独立的有界执行池，在同一用例内顺序执行。平台按 `STUDIO_EVAL_REPORT_BATCH_SIZE`（默认 128 个执行结果）及实际请求字节分批写入机评结果。评测服务对每批都检查作用域和版本。仅平台可调用 `POST /v1/experiments/assemble` 传入任务号 `id` 与有序的 `parts` 标识列表，评测服务核实覆盖范围并计算汇总。分批报告的 `parts` 包含各批的 `id`、起始序号 `offset`、用例数 `count` 和通过数 `passed`。工作台使用 `GET /experiments/{id}` 读取所需批次。查询任务进度只读平台回执。

合并报告时，评测服务按全部用例重新计算候选版本与基线的差异。任一轮要求人工复核或候选版本任一轮未通过时，合并报告的发布门禁为 `review_required`。分批大小不影响门禁结论。

只有通过服务鉴权的平台可向评测服务提交 `POST /v1/experiments/judged`。评测端逐一匹配固定评测集版本、候选或基线、用例、轮次、目标与评测运行编号。浏览器提交的机评分数、执行证据或自定义服务地址不参与这条路径。工作台原有 `POST /experiments` 仅用于离线模拟和 Trace 回放。

报告中 `runner=studio_platform`，评测助手结果位于对应轮次的 `grader_results`，标识为 `judge_mode=evaluation_agent`。无评测意义标记为 `not_meaningful` 并要求复核，证据不足为 `review_required`，其余按未舍入的分数是否达到阈值分为 `good_case` 和 `bad_case`。返回的 `explanation` 说明依据。综合通过还要求安全检查、配置的规则和工具断言等全部通过。文字重合度仅在显式配置 `response_match` 时约束机评。人工复核按照候选版本、用例和轮次另存，保留原判定。

## Skill 和知识库

路径相对 `/api/eval/v1`。这两类检查复用任务回执与并发队列，执行证据由平台生成。

| 操作 | 请求与回执 |
|---|---|
| 创建知识库评测集 | `POST /knowledge/suites`，必传幂等键、`base_id`、`name`、`cases`，每行包含 `input` 和 `expected_text` |
| 查询知识库评测集 | `GET /knowledge/suites`，与智能体评测集分开返回 |
| 提交 Skill 智能体实测 | `POST /checks/jobs`，`kind=skill_agent`，按下文确认执行次数 |
| 提交独立脚本或检索任务 | `POST /checks/jobs`，传 `kind`（`skill` 或 `knowledge`）、`suite_id`、`revision` 和 `confirmed_run_count`。数量与该版本功能用例行数一致 |
| 查询任务与报告 | `GET /jobs/{request_id}` 读取进度与回执，`GET /checks/reports?suite_id=…` 读取最近 12 份报告，按资源类型和修订号匹配 |

### Skill 智能体实测

所有任务使用 UUID 格式的 `Idempotency-Key`。浏览器按 [skillAgentJob](../schemas/evaluation-agent.v1.schema.json) 提交 `suite_id`、`revision`、`application_id`、`candidate_version_id`、`trials`、`threshold` 和 `confirmed_run_count`。功能用例还需 `judge_deployment_id`，可选 `baseline_version_id`。仅测触发时省略这两个字段。不接收模型密钥、任意服务地址、执行记录或评分。发起前核对目标与机评次数，结果未知时只查原请求回执。

1. 平台按当前用户、租户和空间核验评测集修订、Skill 发布版本与内容摘要。候选智能体必须已挂载相同的 Skill 版本。可选基线须属于同一智能体，除去目标 Skill 和版本标识后配置相同。
2. `confirmed_run_count` 为（触发样例数 + 功能用例数 × 版本数）× 独立轮数。触发只跑候选版本。功能用例每次运行另调用一次机评助手。每次目标和机评使用独立会话，沿用发布注册和[执行网关回执](gateway-event-socket.md)，每次只提交一次。
3. 目标只收到原始问题。平台配对当前运行的 Skill 工具调用和结果。无法归属到目标 Skill、证据缺失或不完整时待复核。触发样例由平台核对实际触发和 `should_trigger`，不要求机评模型。
4. 功能用例至少填写预期关键词或流程要求之一。平台用完整回答核对必含、禁用内容，机评助手读取任务、评分标准、真实回答和工具记录。候选还需有成功触发证据，基线不得触发目标 Skill。文件产出未获验证、问题无评测意义或机评要求复核时不自动通过。
5. `runner=skill_agent` 的报告保留运行编号、耗时、回答摘要和机评依据。按触发、功能的顺序保存，按用例和轮次匹配证据。仅平台通过服务鉴权写入 `POST /v1/checks/results`。大报告通过 `batch` 分批写入，再由 `assembly` 按顺序组装。重传和组装不会重跑模型。工作台按页读取 `GET /experiments/{part_id}`。

触发精确率、召回率和 F1 按实际轮次计算，排除无法确认的触发并单列数量。工具失败在正例记为漏触发，在反例记为误触发。功能通过率差仅使用双方均有明确结论的配对用例，按挂载版本减基线版本计算。分母为零时省略对应指标。分片组装按原始计数重新计算。

历史模拟报告仅可通过 `GET /skills/runs` 读取，标记为 `runner=legacy_simulation` 和 `release_gate=review_required`，不计入实测。`POST /skills/runs` 已停用，返回 410。静态文档检查独立使用 `POST /skills/audit`。

### 沙箱脚本和知识检索

Skill 脚本执行要求绑定 `skill_id`、`published_version` 和 `content_digest`。平台核对发布快照与工作区内容一致，沿用沙箱权限和审批。功能用例输入须为 JSON 对象，至少提供一条期望断言。按完整标准输出核对必含和禁止字符串，保存操作编号及最多 256 个字符的输出摘要。另有文件或流程评分项时标记待复核。静态体检报告单列。

知识库检查使用当前身份调用知识服务自动检索。片段包含预期文字或完整文档名相等时，记录首次命中的名次与文档标识。未命中记为 0。报告不复制知识库正文。只有通过服务鉴权的平台能向评测服务提交 `POST /v1/checks/results`，服务再次核对修订号、行数和用例顺序。

## 链路导入示例

工作台通过 `GET /api/observability/v1/traces` 按 `agent_id`、`limit` 和 `offset` 筛选，展示用户输入和回复。问答不完整的记录不可选。普通链路按勾选的标识导入。首页创建助手使用单独来源，只将已选的脱敏问答和来源标识作为可编辑用例保存到所选智能体。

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
