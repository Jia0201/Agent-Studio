# 执行时隔离 v1

默认 execution 网关的模型窗口、成员摘要、重复调用拦截、completionPolicy 与运行租约见[执行可靠性及升级步骤](../../docs/changes/2026-12-27-harness-reliability.md)。

平台和多运行时网关使用相同的 STUDIO_SESSION_SANDBOX_MODE。省略配置采用 execution。显式空值和未知值拒绝启动。模式由部署方决定，客户端不可更改。

| 配置 | 底座目录 sessionIsolation | 会话 isolation | 会话 ID | 执行方式 |
| --- | --- | --- | --- | --- |
| execution | execution | execution | exec_ 加 32 位小写十六进制 | Harness 和 ADK 在 JVM 执行，Pi 使用受控 Node 子进程。用户脚本只在独立沙箱执行 |
| 历史 AgentScope Managed 会话 | execution | 原生回执不含此字段 | 原生 ID | 独立连接到官方 Managed Service，平台会话返回 runner=managed |
| required | required | session | sbx_ 加 32 位小写十六进制 | 整会话在隔离节点执行，脚本另用一次性沙箱 |
| off | off | 沿用原生服务 | 原生 ID | 沿用原生服务，关闭这两种受控会话能力 |

## execution 下的原生协作与历史 Managed 会话

新会话统一使用执行网关。主智能体使用执行模型规划和选择授权成员，底座原生工具执行子任务，模型请求复用模型网关。详见[三底座原生协作](../../docs/changes/2026-12-26-native-teams.md)和[成员续聊及互通](../../docs/changes/2026-12-27-team-conversations.md)。主从协作和 AI Teams 均支持在同一聊天内复用成员历史和共享结构化任务记录。仅 AI Teams 允许已授权成员互相询问，主智能体负责对外回复。团队保留工具名包括 agent_send、team_state_get、team_state_put 和 sendMessage。

以下说明仅适用于原有 Managed Service 绑定。此路径通过平台专属 STUDIO_AGENT_NATIVE_INTEGRATION_FILE 接入，使用独立的 baseUrl、runtimeBaseUrl、token 和 internalToken，按所有者动态分配命名空间。原功能开关及版本校验继续生效。STUDIO_AGENT_NATIVE_RESOURCE_TOKEN 用于模型、知识及下述受限的本轮回调，不能直接调用网关文件或脚本执行接口。

平台返回的该类会话增加 `runner=managed`，原生服务签发会话与 Run 标识。缺少原生配置时返回 `AGENTSCOPE_NATIVE_UNAVAILABLE`。仅服务端决定执行位置，禁止静默切换。required 继续使用隔离网关。

### 原生工作台本轮授权

工作台可通过部署方指定的 `defaultSandboxPolicyId` 共用禁网沙箱。默认环境开放给有当前空间访问权的登录账号，无需按人或按包审批。历史会话、固定包摘要、入口成员、请求与文件归属仍由服务端核验。个人脚本的三档执行偏好由用户选择。

工作台通过 `GET /api/agent-session-files` 的 `enabled` 和 `managed` 确定是否显示文件入口，通过 `GET /api/agent-python` 单独检查当前配置和身份。旧会话、外部消费身份和子成员不能继承权限。原生会话没有网关关闭入口。

1. 平台按用户、租户、空间、配置修订、会话和请求键暂存附件。对话 API 沿用 `fileAccess`、`attachments` 和 `scriptMode`。平台只向官方会话发送带一次性授权标识的消息，插件在模型调用前移除标识。
2. 数据面用独立凭据 POST `/internal/agent-models/native-tools`，提交 `action=open`、`sessionId` 和 `grantId`。平台需核对已受理回执及官方唯一输入事件与运行开始事件。回包含 `runId`、`attachments`、`fileAccess`、`python`、`skills`，有媒体时可含 `media`。
3. 调用时提交 `action=invoke`、上述会话与授权标识、真实 `runId`、唯一 `operationId`、`toolName` 和 `arguments`。平台从固定授权恢复身份、入口成员和资源版本，复核官方运行仍有效后转交现有文件或独立沙箱服务。响应封装在 `result`。审批沿用工作台接口，确认单绑定实际 Run 和源代码摘要。每轮 Python 最多一次，auto 无附件须确认，confirm 每次确认，full 仍限沙箱。固定 Skill 仍校验包摘要、版本和审批。
4. 授权最多十分钟，等待人工确认最多 150 秒，超时、取消、服务重启或结果不明均不自动重发。授权和待确认源码只存在当前平台进程，回调和审批须路由到同一实例。文件索引通过已受理回执关联实际 Run，下载仍校验原会话所有者。

## 网关会话

execution 和 required 的网关会话共用 isolated-gateway-v1.md 的服务鉴权、/internal/isolated 前缀、所有者校验和工具授权。平台核验目录、会话标识和模式，模式不符时拒绝继续。沿用 sandbox-files-v1.md 的本轮文件授权及 agent-python-v1.md 的个人调试条件。两者均禁止将用户脚本交给宿主执行。脚本不可用时按原授权和失败语义处理，禁止自动回退。要求整会话隔离的 Builder 不能使用 execution。execution 无需会话节点 URL 或令牌。脚本授权与节点配置独立保留。

GET /healthz 与 GET /api/v1/runtimes 的 sessionIsolation 一致。目录中 execution 使用 execution-isolation 能力，required 使用 session-isolation 能力，off 不声明这两项。受控网关会话中 AgentScope 的 runner 固定为 harness，Pi 和 Google ADK 使用对应底座 ID。创建与发送回执必须返回相同的 sessionId 和 runtimeSessionId。切换模式需新建会话。

## 网关历史与恢复

`execution` 的网关会话按原引擎、版本、固定配置和所有者恢复。工作台请求格式不变，网关健康响应的 `sessionStorage=mysql` 表示已装配独立运行库。平台仍只持有路由和投递关联。官方托管会话不写网关检查点。

- 同一租户、空间、账号提交完成后，重新连接可用原会话和严格递增的 `seq` 从最后已消费事件之后读取。返回页按数量和体积限制，非空时用末尾游标继续读取。Redis 通知仅触发查库，不承载事件或授权。
- 写入示例为 A 轮成功，B 轮取消，C 轮恢复 A 的检查点，事件保留 A、B 两轮。成功终态和检查点一起提交。执行前占用若结果未知，禁止自动重放。
- 拒绝示例为不同所有者查询、已关闭会话提交、已受理运行号再次派发、旧运行迟到写入和引擎版本不匹配。超过上下文上限失败并保留上次成功检查点。

### 运行网关只读游标

- 保留原有 CP 事件对象及 DP 事件数组。仅在确有下一页时返回响应头 `X-Studio-Next-After`，值为本页最后一条事件的正整数 seq。DP 过滤流式片段，允许跳号。例：一页为 3、6，响应头为 6，下一次使用 after=6。若收到 3、6 而响应头为 3，拒绝拼接。禁止因翻页而重发消息。
- `GET /internal/isolated/api/v1/sessions/{sessionId}/cursor?tenant=…&namespace=…` 仅 execution 模式提供，控制面凭据与 X-Studio-Owner 必须同时匹配。返回 `{"sessionId":"exec_…","lastSequence":"0"}`。取会话已提交的最后一个事件序号，空会话为 0。提交前读取只用于确定观察起点，不能据此推断请求归属或重发。服务未升级、响应缺失或会话不符时中止新提交。禁止跨租户、空间或用户访问。
- `GET /internal/isolated/api/v1/sessions/{sessionId}/messages?tenant=…&namespace=…&before=0&limit=50` 使用原控制面服务身份及 X-Studio-Owner。仅返回本会话的 user.message、agent.message，按 seq 逆序，正文结构同控制面事件。首屏 before=0，有下页时返回末条的 nextBefore，再次请求须严格小于上一页游标。每页最多 200 条并受字节上限约束。例：{"messages":[],"nextBefore":null}。负游标、零条数拒绝，跨所有者与会话不存在都返回 404。关闭会话可查询，恢复运行仍要求原始底座版本。
- 仅 `execution` 进程内部可请求原生 SDK 的摘要模型调用。使用相同固定模型和取消信号，独立于对话工具、附件、脚本和流式回复。摘要不构成对话回复，不能触发工具，成功的底座状态随当轮一起提交。禁止把历史消息或摘要当作新的工具授权。

### 单会话原生压缩参数

`execution` 的网关路径只接受当前底座对应的可选配置，随 Agent 修订冻结。字段为整数，保留显式零值。跨底座配置、未知字段和无效范围均拒绝。托管和整会话隔离路径不应静默消费这些参数。

| 参数 | 约束与语义 |
| --- | --- |
| `harnessCompaction.triggerMessages` | 0 关闭按消息数触发，或 21 至 4096。省略沿用锁定 SDK 的默认值 50。Harness 按该成员的模型窗口计算 Token 触发阈值和保留量，仅在有可压缩历史时生成摘要。 |
| `adkCompaction.compactionInterval`、`overlapSize` | 间隔为 1 至 100，重叠量为 0 至间隔减 1。网关默认值依次为 8、0。 |
| `piCompaction.reserveTokens`、`keepRecentTokens` | 均为非负整数，总和小于每个执行成员的模型窗口。窗口来自部署版本，未配置时沿用 65536。 |

这些配置仅影响同一会话的模型输入。新会话不继承旧会话的恢复点或工具授权。

## 会话编程扩展

Agent 定义的 sandbox 对象携带 languages、mode、workspace、read、write、skills。平台和部署管理员共同限定允许列表。既有无此对象的版本保留原有调试权限。工具名为 studio_python、studio_java、studio_node、studio_shell。Python 延用原始 UTF-8 源码的 SHA-256。其他语言对工具名、一个零字节和原始 UTF-8 源码组合计算摘要。审批只对当前会话、运行、工具和代码有效。批准时平台再次校验账号、策略、配置、有效期及回执。

API Key 入口 POST /agent/chat_stream/{space}/{app} 的流式响应以 run.requires_action 提示确认，非流式返回同一结构。status 为 waiting_tool_confirmation，带 sessionId、runId 和 scriptApproval，后者含 language、approvalId、inputSha256、expiresAt、code。客户端只在可信的交互界面展示预览，不将源码写入日志或历史。用同一 API Key 向原路径追加 /approval/{sessionId}/{runId} 发起 POST，正文为 {"approvalId":"当前确认单 UUID","decision":"approve"} 或将 decision 改为 reject。省略 decision 可重新读取待确认代码。使用原始请求正文、原幂等键和最新游标继续观察，无需重新发起一轮。密钥、应用或会话不匹配、已失效确认、换语言和篡改代码一律拒绝。

工作区键只由平台按租户、空间、实际调用主体和运行会话派生，客户端不得指定。节点仅接受预先批准的镜像及固定入口。离线镜像部署及文件生命周期见 [沙箱运维说明](../../studio-sandbox/OPERATIONS.md)。

同一轮允许连续多步自主编程。每步都须在当前运行预算、文件权限和语言授权范围内。客户端应以 sessionId、runId、approvalId 共同识别一次确认。收到新的 run.requires_action 要展示新单，不能把上一单的决定复用给下一段代码。详见[逐步执行合同](agent-python-v1.md#同一轮的多次调用)。
