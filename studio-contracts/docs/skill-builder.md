# Skill 智能创建与草稿验证

使用工作台登录会话及同源写请求校验。所有请求作用于当前租户、工作空间和本人。新建生成和试运行请求须提供小写 UUID 格式的 Idempotency-Key。相同身份、业务范围、请求号与请求内容可核对原结果。相同键不同内容返回 IDEMPOTENCY_CONFLICT。未知操作禁止自动重试。回执内容见[工作区类型](../typescript/skill-workspace.ts)，正反例见[共享样例](../fixtures/skill-builder.json)。

## 统一的 Skill 文档

每个 Skill 都包含名称、摘要和文件，根文件为 `SKILL.md`。创建、优化和导入均使用同一文档格式。助手在说明中描述可用文件、适用条件和调用示例。文件扩展名只用于静态检查和调用时的路径验证。保存和发布不要求预选脚本。Agent 按需阅读说明及包内文件，决定本轮是否请求沙箱运行。旧版固定修订与其摘要、权限和 Agent 绑定保持不变。

## 助手对话

- GET /api/agent-builder/sessions 中的 models 和 defaultDeploymentId 用于选择助手模型。生成服务再次校验可用性。
- POST /api/skill-builder/generate 使用[生成请求](../schemas/skill-builder.v1.schema.json)。deploymentId 和 input 必填。input 最多 4,000 字。history 最多六轮 input / reply。materials 最多六份 name / content 文本，单份 16,000 字、合计 24,000 字。原始二进制物料无需上传。
- 优化时 source 携带 id、contentDigest，服务端重新读取所属工作区。继续修改未保存内容时 draft 使用[工作区文档](../schemas/skill-workspace-document.schema.json)，不携带修订控制字段。以当前文档为基础保留未变更文件。助手仅可提议修改名称、摘要和允许的文本文件，无法替用户授权、选择执行策略、删除附件、写入工作区或发布。所选模型可接收需求、物料、近期对话、Skill 文本与文件名。二进制和未纳入上下文的附件保留在候选中，不提供文件正文给模型。总上下文按 32,768 个 UTF-16 单元控制，优先省略早期历史。
- HTTP 200 返回 requestKey、reply，产生变更时另带 document。追问不会清空现有候选。GET /api/skill-builder/requests/{key} 仅查本人该次回执。生成成功不等同于草稿已保存。
- 常见错误包括 INVALID_SKILL_BUILDER_REQUEST、SKILL_BUILDER_MATERIAL_LIMIT、SKILL_BUILDER_SENSITIVE_CONTENT、BUILDER_CONTEXT_TOO_LARGE、SKILL_CONTENT_CHANGED、BUILDER_MODEL_UNAVAILABLE、BUILDER_SESSION_SANDBOX_UNAVAILABLE、SKILL_BUILDER_INVALID_PROPOSAL。BUILDER_DELIVERY_RESULT_UNKNOWN 表示未确认，SKILL_BUILDER_REQUEST_NOT_FOUND 表示尚无可查回执。

## 智能创建事件

同一生成请求可用 Accept 为 `text/event-stream`。平台按当前用户和空间核对已受理请求，独立的 Skill 创建助手使用 AgentScope。普通 JSON 客户端和回执核对保持兼容。

- progress.record 仅报告有实际依据的步骤和时间。依次包括 accepted、context（已准备的物料数量 materials 和当前包文件数量 files）、runtime、submitted、实际观察到的 model 或 read_text / write_text、reply、适用时 sandbox_closed、exported（仅实际完成独立附件写入并核对元数据后）、validated。模型请求与两种文件工具按观察顺序各最多出现一次。仅返回受控的运行环境摘要。
- delta.text 仅包含顶层 reply 的新增文字，不传模型推理、参数、文件内容或完整 JSON。没有增量时只等待本次请求的最终结果。
- preview.patch 仅在本次根运行已核实且已提交、完整回复尚未接收时出现。字段更新如 `{"field":"name","value":"时间提取"}`，文件增量如 `{"path":"SKILL.md","text":"# 时间提取","complete":false}`。文件按路径追加，先路径后内容；complete 表示当前文件对象已结束。拒绝路径越界、同文件结束后追加、未知字段、运行前和运行后事件。进度来自真实分片，缺少增量时不回放伪造。内容只供当前对话以纯文本预览，不进入历史、保存、下载、脚本运行或发布，最终以 done.result.document 为准。错误和断连时丢弃临时内容。
- 支持会话文件的 Responses 创建助手使用结构化文本导出。独立附件由平台在核对输出和隔离会话关闭后写入同一请求的私有会话存储，记录 exported。此路径不注册运行时读写工具，不产生 write_text 记录。其他协议沿用实际工具事件。附件正文不进入进度或工具日志。缺少会话文件能力时不导出。
- done.result 与同一请求的 JSON 回执一致。模型的文件修改须通过整包校验。网关开启会话文件时可另行生成文本附件，按 requestKey、runId、文件 ID 在原用户空间下载。会话产物与候选包分开，只有明确保存才能写入 Skills。回放可以只返回 done。
- 受理前失败沿用 HTTP 状态。流内失败为 error.status 和 error.error。中断、乱序、请求号不匹配时只能 GET 核对原回执，不能重发。

## 保存、发版和脚本验证

沿用 POST /api/skill-workspaces 新建、PUT /api/skill-workspaces/{id} 更新和 POST /api/skill-workspaces/{id}/publish 发布。更新校验 expectedRevision，从无草稿的已发布版本开始还需 basePublishedRevision。发布重新核验保存的修订、内容摘要、入口和工作空间的执行环境。既有 Agent 版本绑定保持不变。

| 只读请求 | 返回 |
|---|---|
| GET /api/skill-workspaces/requests/{key}?action=create | 新建草稿原回执 |
| GET /api/skill-workspaces/requests/{key}?action=save&id={id} | 保存草稿原回执 |
| GET /api/skill-workspaces/requests/{key}?action=publish&id={id} | 发布原回执 |

POST /api/skill-workspaces/{id}/sandbox-run 使用[试运行请求](../schemas/skill-sandbox-run.v1.schema.json)，包含已保存草稿的正整数修订字符串 expectedRevision、contentDigest 和 JSON 对象 input（序列化后最多 65,536 字节）。仅支持已通过校验的 Python 脚本，按所有者、包哈希、脚本入口、策略版本、镜像执行约束。执行经[独立节点](skill-sandbox-execute-v1.md)，禁止网络和宿主执行。GET /api/skill-workspaces/{id}/sandbox-run/{key} 只读核对原回执，仍核对原版本归属和执行环境。成功为 status=succeeded、operationId、contentDigest、packageHash、output。工作区 capabilities.scriptExecution 只说明服务配置。静态检查 runtimeVerified 始终为 false。

SANDBOX_RUNTIME_NOT_AVAILABLE、SKILL_SCRIPT_NOT_APPROVED、SKILL_VALIDATION_FAILED、SKILL_EXECUTION_BUSY 等均不表示脚本运行成功。SKILL_EXECUTION_UNKNOWN 表示结果未确认。所有工作区核对接口的 SKILL_RECEIPT_MISSING 表示未查到回执，不能据此重放。

## 反复调试和功能评测

- 已登录且有当前空间访问权的账号可使用默认禁网沙箱，无需按人配置草稿授权。GET /api/agent-sandbox/policies 对当前用户可用的每条策略返回 draftExecution。缺少该字段时不提供预览。其他专用环境继续支持原有的 draftGrants。资源的访问控制与沙箱可用性独立核验。
- POST /api/skill-workspaces/sandbox-preview/validate 仅接收 `{"document": SkillDocument}`，读取权限后执行文件检查，返回 SkillPreviewValidation，包含 packageHash 和 runtimeVerified=false。未启用脚本节点时仍可检查文件。检查结果不会授予执行或发布权限。
- POST /api/skill-workspaces/sandbox-preview 使用[预览试跑请求](../schemas/skill-sandbox-preview.v1.schema.json)，输入为当前文档、用户本次指定的包内 Python 路径和沙箱环境，以及 JSON 对象。可直接试跑未保存预览。仅执行受限、禁网的节点调试，静态规则和文件摘要每次校验。每次主动试跑使用新的 Idempotency-Key，GET /api/skill-workspaces/sandbox-preview/{key} 核对原回执。成功回执沿用 SkillSandboxReceipt。不会保存或发布 Skill。
- 预览的 POST 和 GET 在节点明确报告失败时返回 HTTP 422 与 SKILL_PREVIEW_SCRIPT_FAILED 或 SKILL_PREVIEW_TIMEOUT。该次操作已结束，可调整后用新请求号试跑。未知状态只允许核对原请求。未授权为 SKILL_DRAFT_EXECUTION_NOT_AUTHORIZED，策略变化后不能读取旧输出。
- 评测中心使用 mode=skills、skillId、skillVersion 和可选的 skillDigest 读取已发布的固定快照，禁止导入草稿。进入评测不会自动运行。功能对比使用文档和样例进行离线模拟，实际 Python 输出需查看沙箱验证。
