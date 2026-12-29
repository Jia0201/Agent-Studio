# 固定版本脚本调用 v1

所有 Skill 从 `SKILL.md` 开始。Agent 按任务需要查看固定版本中的文件，仅当需要且已获授权时，才选择包内相对路径请求禁网沙箱运行。手选的草稿试跑设置不决定发布后的调用方式。部署方可以通过 `defaultSandboxPolicyId` 配置共享禁网环境。平台仍核对成员绑定、资源版本、包摘要、所选路径和执行权限。

原生团队在工作台调试时只向入口成员注册版本对应的工具别名。平台在收到[本轮回调](execution-isolation-v1.md)时按冻结的资源版本还原清单，原生注册对象不存放平台的内部脚本清单。

仅在 STUDIO_SESSION_SANDBOX_MODE 取 execution（默认）或 required，且 STUDIO_SKILL_SANDBOX_ENABLED=true 时可用。平台冻结文件 `studio/skill-scripts.json` 为数组，每项包含五个非空字符串 memberKey、name（工具名）、resourceVersionId、packageHash、description。工具名只允许字母数字下划线和连字符，长度 1 到 64。元数据须来自可信编译，平台重新核验。

- 新绑定可额外声明 `selectPath: true`。网关和原生工具都接收形如 `{"path":"scripts/report.py","input":{"total":15}}` 的参数。原生回调沿用外层 `arguments.input` 包装，平台解包后两条链路都将上述对象作为执行请求的 `input`。结构见 [selectedInput](../schemas/skill-sandbox-execute.v1.schema.json#/$defs/selectedInput)。只有内部的业务输入交给脚本。路径必须相对于本次绑定的 Skill，不能使用绝对路径、隐藏目录或父目录。此处固定 Skill 只支持 Python，自主编程另见[对话脚本](agent-python-v1.md)。
- 缺少该标志时保留旧版固定脚本和原有参数语义。请求中即使出现同名业务字段，也不能切换绑定方式或修改授权。模型不得提交执行策略、脚本内容或其他版本来替换冻结资源。

运行网关以单独 Bearer 鉴权，凭据变量为 STUDIO_SKILL_EXECUTION_TOKEN 向平台 POST /internal/agent-skills/execute。请求字段为 tenantId、workspaceId、userId、officialRuntimeSessionId、memberKey、resourceVersionId、runId、operationId、input。input 是 JSON 对象，其余均非空字符串，operationId 为 UUID。可选 fileAccess 必须为 true，传入时平台根据本轮授权取附件并在成功响应中增加 artifacts 元数据。普通请求成功返回 {"output":"受限文本"}。未授权、策略不可用、身份缺失、未启用、执行结果不明均不得回传成功。平台校验身份、会话归属、修订和执行环境并持久化唯一的派发记录。

平台持有 SKILL_SANDBOX_AUTH_KEY，以 Bearer 方式 POST /internal/sandbox/approved-executions，将经过授权的冻结 ExecutionSpec 作为请求体，字段沿用 studio-sandbox/studio_sandbox/contracts.py 的 skill-sandbox/0.1.0。节点只接收平台请求。不复用旧版动态授权接口。仅支持 network.mode=deny。默认不收发附件，开启本轮文件权限后，通过[沙箱文件协议](sandbox-files-v1.md)传入附件并回收显式生成的文件。返回 {"status":"succeeded","exitCode":0,"stdout":"..."}。stdout 必须按最大字节数截断或拒绝，禁止返回 stderr。失败为非 2xx，禁止自动重试。部署须显式启用独立沙箱并配置服务间密钥。

## 可选的草稿调试失败回执

仅平台的草稿调试请求使用单值请求头 `X-Studio-Skill-Preview: 1`。授权、镜像、禁网、资源限额及清理要求保持不变。只有未开启产物回收且执行器确认退出码为 1 至 124 或确认执行超时，节点才返回 HTTP 422、对应的 X-Sandbox-Runtime 及以下结构。禁止返回标准输出、标准错误或堆栈。

```json
{"executionId":"10000000-0000-4000-9000-000000000001","error":"SKILL_PREVIEW_SCRIPT_FAILED"}
```

超时的错误码为 `SKILL_PREVIEW_TIMEOUT`。只有本次 executionId、运行时、状态码和精确结构全部匹配，才可以记录确定失败并允许用户修正后另行执行。例如缺少 executionId、错误码未知、存在 stderr 字段、连接中断或旧节点返回 502 时，结果均保持未知。其他脚本调用沿用原协议。

## 容量与输出

平台和节点按紧凑 UTF-8 JSON 计算 input 大小，上限 65,536 字节。保留非 ASCII 字符，不添加分隔空格。平台按 UTF-8 正文校验脚本输出，最大 1 MiB。网关单独限制响应封装和转义开销，解码后复核正文。为会话帧预留空间，JSON 编码后超过 512 KiB 的输出只将注明截断的前段送入模型上下文，不修改平台完整回执。大结果应使用授权的文件通道。

节点完成鉴权、授权参数及镜像检查后，在派发前容量不足时，返回 HTTP 429、单值 `X-Sandbox-Runtime` 和[容量回执](../schemas/skill-sandbox-execute.v1.schema.json#/$defs/atCapacity)。JSON 只含本次 `executionId` 及 `error=SANDBOX_AT_CAPACITY`。平台严格核对状态码、运行时、结构及执行编号，只有全部匹配才保存 `not_started`。向调用方返回 HTTP 503，Skill 及自主编程使用 `SKILL_EXECUTION_BUSY`，代码工具使用 `TOOL_SANDBOX_BUSY`。网关报告未启动，不自动重发。显式重提须再次校验身份、授权、请求摘要和回执。未关联的 429、失联和结果不明仍禁止重放。
