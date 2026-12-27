# 沙箱附件和生成文件 v1

适用于[仅执行时隔离与整会话隔离](execution-isolation-v1.md)。两种模式执行相同的本轮文件授权。execution 下，直接读写文本及转交模型识别图片或 PDF 均不需要 Docker。获批脚本读取附件或返回文件时仍须在独立脚本节点执行。

## 工作台 Agent 调试

`POST /api/agent-runs` 兼容原请求，新增可选 `attachments` 数组，每项只含 `name,contentBase64`，限额同下。可选 `fileAccess:true` 显式开启本轮文件工具，支持无附件时生成文件。带附件时隐含启用。拒绝普通运行时、缺少文件服务或发布权限的请求。请求体上限 4 MiB。投递幂等键绑定附件顺序、文件名称和内容。只处理文本请求时保持原行为。`GET /api/agent-session-files` 返回 `{enabled:boolean,scriptFiles:boolean}`，仅对经过认证且能使用隔离节点的工作台暴露相应能力。

`RunView` 新增可选 `attachments` 和 `generatedFiles`，均为文件元数据数组，每项只含 `id,name,size,sha256`。通过 `GET /api/agent-session-files/{sessionId}/{runId}/{fileId}` 使用当前登录身份下载，三项为平台 UUID，响应以附件形式返回。跨用户、空间、会话和运行均拒绝。普通运行事件和模型输出中的任意链接不构成下载凭据。

平台使用独立文件命名空间和已配置的对象存储。文本允许 txt、md、csv、tsv、json、jsonl、xml、yaml、yml、log，二进制允许 pdf、png、jpg、jpeg、gif、webp、docx、xlsx、pptx、zip、bin。文本内容必须为 UTF-8。仅显式读取的文本片段和获批脚本 stdout 作为工具结果提供给模型。外部链接不作为文件输入。

## 平台与网关

隔离 turn 请求可增加 `fileContext:{runId,attachments}`，runId 为平台生成的小写 UUID，attachments 为服务端校验过的元数据数组。此轮代理只能使用该上下文，严禁模型提供身份、运行 ID 或会话 ID。平台网关文件接口 `POST /internal/agent-session-files` 使用平台已有内部资源身份，携带 tenantId、workspaceId、userId、officialRuntimeSessionId、runId、operationId、action 及对应的顶级参数。read 仅允许本轮文件 ID 和偏移，write 仅允许安全名称和 UTF-8 正文。read 接收 id 与可选 offset，按 Unicode 码点返回最多 16384 个字符，未结束时附 nextOffset。write 接收 name 和 text，最多 64 KiB。两者返回 output 字符串及 artifacts 元数据数组。media 不接受额外参数，仅把本轮验证过格式的图片和 PDF 返回给模型代理，格式为 `{media:[{name,mimeType,contentBase64}]}`。代理只在发送给固定模型的最后一条用户消息上追加这些内容，分别使用 Chat Completions 的 image_url/file 和 Responses 的 input_image/input_file。模型须支持对应输入格式，不支持时不切换模型重试。脚本执行请求的可选 `fileAccess:true` 从同一上下文读取附件，脚本返回值可带同样的 artifacts 元数据。工具调用仍须核对模型原始授权及参数。

工作台调试、发布体验、H5、外部 API、`POST /v2/sessions/{id}/messages`、`POST /api/agent-builder/sessions/{id}` 的 start/message 共用文件输入。Builder 使用平台 Builder 会话 UUID 下载，回复的 turns 带本轮 runId、attachments 和 generatedFiles，仅允许文件读写工具，不能执行待创建智能体的业务工具。/v2 事件由顶级 runId 关联 user.message 的 payload.attachments 与 agent.message 的 payload.generatedFiles。受理回执中的 inputEventId、inputEventSeq 由实际写入的输入事件生成。普通文本轮不授权文件时，模型工具列表不提供文件工具。

## 平台与隔离节点

`POST /internal/sandbox/approved-executions` 沿用获批脚本的独立身份和运行时校验。可选扩展必须同时给出 `collectArtifacts: true` 和 `attachments` 数组。缺省沿用原协议，旧版动态授权入口不接收扩展。每个附件为 {id, name, size, sha256, contentBase64}。id 是服务端分配的小写 UUID。size 为解码字节数，sha256 为 64 位小写十六进制，contentBase64 为规范标准 Base64。空文件允许。请求最大 6 MiB。

脚本通过 `STUDIO_ATTACHMENTS` 读取按传入顺序排列的 {id,name,size,sha256,path}，path 由节点分配在只读 /attachments 下，原名不得直接作为路径。通过 `studio_egress.save_artifact(name, data)` 显式返回 bytes。脚本成功且产物全部通过校验时，节点在原 stdout 等字段上附加 `artifacts` 数组，元素为 {name,size,sha256,contentBase64}，未生成时返回空数组。禁止自动扫描临时目录和上传软链接。任何不合规输出拒绝整批。节点仅将文件字节交给平台，脚本 stdout 仍为代理可见的工具结果，不应打印私密内容。

输入和输出每批分别最多 8 个、单个不超过 1048576 字节、合计不超过 2097152 字节。文件名为 NFC，1 至 128 个 Unicode 码点，UTF-8 不超过 240 字节，禁前后空白、点开头、点结尾、路径分隔符、冒号、控制字符及双向控制符。每批 ID 和文件名唯一，禁止名称仅大小写有别。文件类型由平台另行收窄，文件始终以私有附件下载，禁止将 URL、路径或密钥当作文件参数。

## 发布与消费渠道

下列对话请求支持与工作台一致的 `fileAccess:true` 和 `attachments`，请求体最多 4 MiB。纯文本请求保持原行为。文件能力和下载均使用当前渠道的同一身份。

| 对话 POST 路径 | 文件 GET 前缀 |
|---|---|
| `/api/agent-deployments/{deploymentId}/runs` 和 `/api/studio/mobile-homes/{homeId}/runs` | `/api/agent-session-files` |
| `/api/mobile/channel/runs` | `/api/mobile/channel/agent-session-files` |
| `/api/mobile/experience-channel/runs` | `/api/mobile/experience-channel/agent-session-files` |
| `/agent/chat_stream/{spaceId}/{applicationId}` | `/agent/chat_stream/{spaceId}/{applicationId}/agent-session-files` |

手机端按需读取文件能力。普通文字省略 `fileAccess` 和 `attachments`。选择附件时附带文件并开启本轮文件能力，移除最后一个附件后恢复纯文本。无附件时可在回形针菜单选择「本轮生成文件」，仅该次提交带 `fileAccess:true`。发送成功或切换会话后清除选择。明确拒绝时保留选择，未知结果的核对沿用原请求。

直接 GET 前缀返回 `{enabled,scriptFiles}`。追加 `/{sessionId}/{runId}/{fileId}` 下载二进制附件，禁止查询参数、路径别名和跨渠道访问。移动入口重新验证当前消费者和会话绑定，体验入口同时验证原发布授权，外部 API 限定原 API Key 和应用。下载响应使用 `attachment`、`nosniff` 和私有禁止缓存策略。

发布体验的受理响应保留固定的 `applicationVersionId`，`receipt.studio.requestKey` 对应客户端提交的原始幂等键。透传执行端提供的 `receipt.inputEventSeq` 和 `receipt.inputEventId`，缺失时不推测。各渠道 Run 和外部 SSE 终态仅附带 `attachments`、`generatedFiles` 元数据，不包含文件字节或宿主路径。
