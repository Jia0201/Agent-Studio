# 个人 Agent 对话的 Python 分析工具 v1

工作台 `GET /api/agent-python?applicationId=<uuid>` 返回 `{"enabled":true}` 或 `{"enabled":false}`。已登录的用户在本人工作台调试当前修订时，可使用工作空间的默认禁网沙箱，无须个人白名单。在 `execution` 模式下，三种底座的个人调试均可使用沙箱。团队仅向当前会话的入口成员授予本轮权限。含 MCP 或长期记忆绑定的配置不授予自主 Python。访客、外部调用与已发布的消费会话不继承个人调试权限。

已有会话附加 sessionId 查询参数。平台同时检查会话归属、服务端创建来源和当前配置修订。新会话首次提交 scriptMode 时在预留会话的同一事务写入 origin:python_debug。这个操作键含冒号，外部消息的幂等键无法覆盖。已存在的无标记会话不能升级，仍可普通聊天。调试会话不能转为发布渠道会话。更改修订后不能再申请旧版本脚本派发，在途审批仍按原始内容核对。

POST /api/agent-runs 兼容可选 scriptMode。平台策略缺省上限为 auto，显式配置 maxScriptMode=full 才可授权 full。auto 默认按需，模型选择调用时有本轮附件可自动执行，无附件需确认。confirm 每次确认。full 最大权限仅在禁网沙箱内自动执行。三档都须模型实际选择，按服务端签发的本轮步数上限串行执行，不继承到别的角色和会话。显式无权请求和非法枚举拒绝。前端不能传送工具授权、代码、文件路径或环境。

平台发往隔离网关的 turn 可增加 scriptContext，基础字段为 mode、requestKey（[A-Za-z0-9_-] 1 至 64）、grantId（小写 UUID）。grantId 就是本轮 runId，有 fileContext 必须相等。网关使用 fileContext.attachments 非空判断有附件，只有 fileAccess 没有附件时仍需按 auto 确认。未带 scriptContext 不得向模型下发 studio_python。模型只填 {"code":"..."}，不超过 16384 UTF-8 字节，禁止空白和 NUL。预留名字 studio_python，禁止 MCP 或固定 Skill 冒名。

网关用现有会话事件 session.requires_action 挂起，最长 180 秒。沿用 tool-confirmation.md 的字段与回执，inputSha256 为源码 UTF-8 的 SHA-256。平台向受信网关回送 user.tool_confirmation 事件，payload 含 tool_use_id、allow、approvalId、run_id，网关核对未过期单次票据、会话、身份、运行及调用后返回 [event]。拒绝、过期、取消均不派发。代码不进入事件或日志。

网关复用 STUDIO_SKILL_SANDBOX_ENABLED 和 STUDIO_SKILL_EXECUTION_TOKEN 服务身份，请求 POST /internal/agent-skills/python。请求见 agent-python-execution.v1.schema.json。runId 等于 grantId，首步 operationId 等于 grantId，后续步骤使用独立 UUID。需确认时还须传 approvalId，小写 UUID，平台按原始代码摘要复核同一运行的同意记录。自动执行不带此字段。返回 {operationId,output,artifacts?}，文件元数据沿用 sandbox-files-v1.md。平台只从本轮投递记录获取权限、文件范围和已固定策略，复核身份、版本和操作，成功回执加密，失败未知禁止重放。脚本只在独立、固定镜像、禁网的一次性沙箱执行，不能借用宿主权限。

网关运行目录返回 pythonAnalysis=true 表示支持本协议。未传 scriptMode 的旧请求不下发工具。撤销部署授权后拒绝新调用，即使已有旧会话。审批模式仅在个人调试时生效，与创建草稿策略互相独立。

等待审批受 `STUDIO_RUNTIME_APPROVAL_TIMEOUT_MS` 和本轮剩余时间共同约束，审批上限为 180000 毫秒。审批先超时返回 `RUNTIME_APPROVAL_TIMEOUT`，体验端使用 `failureReason=approval_timeout`，明确该脚本尚未派发。仅在通过审批且准备发出执行请求时标记写入待确认。已派发后结果不明时要求用户核对，禁止自动重放。

## 查看待审批脚本

工作台仅在用户点击时调用 `GET /api/agent-python/approvals/{approvalId}?sessionId={sessionId}&runId={runId}`。平台检查当前身份、会话归属、运行与待审批票据，再用内部事件身份请求 `GET /internal/isolated/api/sessions/{officialRuntimeSessionId}/python-approvals/{approvalId}?runId={runId}`。控制面身份不能单独调用。

返回 `{code, inputSha256, runId, approvalId}`，对应 [preview](../schemas/agent-python-execution.v1.schema.json) 定义。只在等待确认期间可读。网关暂存原始字符串，服务端与页面核对未裁剪 UTF-8 字节的 SHA-256 和同一票据。响应设置 no-store。页面仅渲染纯文本，校验不符时禁止同意，保留拒绝。预览不触发执行。只通过已有工具审批端点提交决定，拒绝、过期、取消、已决定后不得继续预览。

## 同一轮的多次调用

平台在新授权中固定 stepLimit 为 6，并给网关 scriptContext 增加 stepLimit 和布尔值 workspace。未携带扩展的旧授权仅允许一次。授权上限由四种语言共同使用。一次模型响应最多请求一个脚本，收到前一步结果才能继续。内部请求可带 step（整数 1 至 6），缺省为旧版单次。回执按主体、会话、运行及步骤去重，绑定操作、源码和审批。确认模式逐次发新票，每次用新的 approvalId 续接同一 run。拒绝后停止提供脚本，取消或执行结果未知时禁止继续。文件总配额按整轮累计，导出名不可重复。

只有自主脚本请求携带 X-Studio-Program: 1。节点只对确认已退出且未提交工作区的脚本错误返回 422、运行时响应头和 {executionId,error,line?}。error 限 SCRIPT_ERROR、FILE_NOT_FOUND、SYNTAX_ERROR、IMPORT_ERROR、TYPE_ERROR、VALUE_ERROR、KEY_ERROR、INDEX_ERROR、NAME_ERROR、ZERO_DIVISION、PERMISSION_DENIED，line 为 1 至 16384。平台确认匹配后记录失败回执，给网关返回 {operationId,error,line?}。不传 stderr、堆栈、异常消息或文件内容。传输或节点异常均视为结果未知。绑定 Skill 和预览协议不变。

沙箱以 STUDIO_INPUT_0 等环境变量提供有序附件引用。启用工作区后 STUDIO_HISTORY_DIR 指向已有导出目录。Python 仍支持 STUDIO_ATTACHMENTS 和 save_artifact，其他语言通过 STUDIO_OUTPUT_DIR 输出文件。文件授权、路径映射、宿主存储位置均不由模型指定。历史目录可能尚无文件。工作区仅在脚本成功后更新。

节点拒绝未启动请求时遵循[容量回执](skill-sandbox-execute-v1.md#容量与输出)。不可把网络错误当作可重试的容量拒绝。
