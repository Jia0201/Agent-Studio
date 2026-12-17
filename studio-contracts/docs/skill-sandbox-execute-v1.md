# 固定版本脚本调用 v1

部署方在平台策略中指定 `defaultSandboxPolicyId` 后，所有已登录且能访问当前工作空间对应资源的账号均可使用该禁网环境。保存草稿、静态校验、试跑、发布和绑定使用同一个环境标识。无需按用户或包版本审批。发布和调用仍须核对固定的包摘要、入口、策略摘要及成员绑定，绝不把已绑定的脚本替换为新版本。

原生团队在工作台调试时只向入口成员注册版本对应的工具别名。平台在收到[本轮回调](execution-isolation-v1.md)时按冻结的资源版本还原清单，原生注册对象不存放平台的内部脚本清单。

仅在 STUDIO_SESSION_SANDBOX_MODE 取 execution（默认）或 required，且 STUDIO_SKILL_SANDBOX_ENABLED=true 时可用。平台冻结文件 studio/skill-scripts.json 为数组，每项为 memberKey、name（即工具名）、resourceVersionId、packageHash、description。全部为非空字符串。工具名只允许字母数字下划线和连字符，长度 1 到 64。元数据须来自可信编译，平台重新核验，脚本内容不得进入模型。

运行网关以单独 Bearer 鉴权，凭据变量为 STUDIO_SKILL_EXECUTION_TOKEN 向平台 POST /internal/agent-skills/execute。请求字段为 tenantId、workspaceId、userId、officialRuntimeSessionId、memberKey、resourceVersionId、runId、operationId、input。input 是 JSON 对象，其余均非空字符串，operationId 为 UUID。可选 fileAccess 必须为 true，传入时平台根据本轮授权取附件并在成功响应中增加 artifacts 元数据。普通请求成功返回 {"output":"受限文本"}。未授权、策略不可用、身份缺失、未启用、执行结果不明均不得回传成功。平台校验身份、会话归属、修订和执行环境并持久化唯一的派发记录。

平台持有 SKILL_SANDBOX_AUTH_KEY，以 Bearer 方式 POST /internal/sandbox/approved-executions，将经过授权的冻结 ExecutionSpec 作为请求体，字段沿用 studio-sandbox/studio_sandbox/contracts.py 的 skill-sandbox/0.1.0。节点只接收平台请求。不复用旧版动态授权接口。仅支持 network.mode=deny。默认不收发附件，开启本轮文件权限后，通过[沙箱文件协议](sandbox-files-v1.md)传入附件并回收显式生成的文件。返回 {"status":"succeeded","exitCode":0,"stdout":"..."}。stdout 必须按最大字节数截断或拒绝，禁止返回 stderr。失败为非 2xx，禁止自动重试。部署须显式启用独立沙箱并配置服务间密钥。

## 可选的草稿调试失败回执

仅平台的草稿调试请求使用单值请求头 `X-Studio-Skill-Preview: 1`。授权、镜像、禁网、资源限额及清理要求保持不变。只有未开启产物回收且执行器确认退出码为 1 至 124 或确认执行超时，节点才返回 HTTP 422、对应的 X-Sandbox-Runtime 及以下结构。禁止返回标准输出、标准错误或堆栈。

```json
{"executionId":"10000000-0000-4000-9000-000000000001","error":"SKILL_PREVIEW_SCRIPT_FAILED"}
```

超时的错误码为 `SKILL_PREVIEW_TIMEOUT`。只有本次 executionId、运行时、状态码和精确结构全部匹配，才可以记录确定失败并允许用户修正后另行执行。例如缺少 executionId、错误码未知、存在 stderr 字段、连接中断或旧节点返回 502 时，结果均保持未知。其他脚本调用沿用原协议。
