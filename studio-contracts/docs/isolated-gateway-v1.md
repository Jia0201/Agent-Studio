# 会话隔离网关 v1

平台 DELETE /v2/sessions/{id} 仅允许当前所有者关闭空闲隔离会话。网关 DELETE /internal/isolated/api/v1/sessions/{sessionId} 仍要求 tenant、namespace、控制凭据和所有者。返回 200 及 {"status":"closed"} 才表示已确认回收。运行中须先取消，脚本已派发时不保证撤销外部副作用。关闭后保留平台审计索引，不可继续聊天。

创建会话成功时 chat.isolation 按[执行时隔离合同](execution-isolation-v1.md)返回 execution 或 session，chat.sessionId 与 chat.runtimeSessionId 相同。engine 延续既有版本兼容标识，AgentScope 的实际执行器为 Harness，目录及会话中以 runner 标明。

隔离网关注册、查询的回执不返回 MCP headers。平台按当前所有者核对脱敏后的工具配置。模型、工具和最终答复都使用相同的 run_id，平台按 user.message、session.run_started、agent.message 及 session.status_idle 投影结果。失败和取消分别以 session.error 和 session.interrupted 标识。网关另保留 session.run_finished、session.run_failed、session.run_cancelled 控制事件。

平台与多运行时网关必须同时选择 execution 或同时选择 required 并使用独立的服务凭据。平台的执行服务与事件地址均指向此网关。所有现有执行路由在该模式限定于 /internal/isolated 前缀，保留原有控制与数据面独立认证。健康检查及不带私有信息的底座目录在原路径可读。网关拒绝没有此前缀的执行请求。普通服务不实现此前缀。

在场景级接口增加 X-Studio-Owner 请求头，格式为 tenantId/workspaceId/userId，三项均来自服务端验证的 WorkspacePrincipal，只允许 1 至 64 位 ASCII 字母数字、下划线和连字符。会话创建绑定身份和原始底座，发消息、查看事件、取消和关闭必须同时匹配原有命名空间校验和该身份。平台不得透传浏览器身份头。仅执行时隔离的 ID 采用 exec_ 加 32 位小写十六进制。整会话隔离 ID 采用 sbx_ 加 32 位小写十六进制。配置缺失、协议不匹配、工具未授权、失效租约和不支持的团队或记忆定义均拒绝，不能改走普通 Agent。生产配置为 runsc。本机 Docker 的 runc 模式仅允许显式开发或测试开关及本机回环。
