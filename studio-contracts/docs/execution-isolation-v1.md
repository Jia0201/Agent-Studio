# 执行时隔离 v1

平台和多运行时网关使用相同的 STUDIO_SESSION_SANDBOX_MODE。省略配置采用 execution。显式空值和未知值拒绝启动。模式由部署方决定，客户端不可更改。

| 配置 | 底座目录 sessionIsolation | 会话 isolation | 会话 ID | 执行方式 |
| --- | --- | --- | --- | --- |
| execution | execution | execution | exec_ 加 32 位小写十六进制 | 网关进程内执行官方 Harness、Pi 或 ADK，仅脚本使用一次性沙箱 |
| required | required | session | sbx_ 加 32 位小写十六进制 | 整会话在隔离节点执行，脚本另用一次性沙箱 |
| off | off | 沿用原生服务 | 原生 ID | 沿用原生服务，关闭这两种受控会话能力 |

execution 和 required 共用 isolated-gateway-v1.md 的服务鉴权、/internal/isolated 前缀、所有者校验和工具授权。平台核验目录、会话标识和模式，模式不符时拒绝继续。沿用 sandbox-files-v1.md 的本轮文件授权及 agent-python-v1.md 的个人调试条件。两者均禁止将用户脚本交给宿主执行。脚本不可用时按原授权和失败语义处理，禁止自动回退。要求整会话隔离的 Builder 不能使用 execution。execution 无需会话节点 URL 或令牌。脚本授权与节点配置独立保留。

GET /healthz 与 GET /api/v1/runtimes 的 sessionIsolation 一致。目录中 execution 使用 execution-isolation 能力，required 使用 session-isolation 能力，off 不声明这两项。受控模式下 AgentScope 的 runner 固定为 harness，Pi 和 Google ADK 使用对应底座 ID。创建与发送回执必须返回相同的 sessionId 和 runtimeSessionId。切换模式需新建会话。
