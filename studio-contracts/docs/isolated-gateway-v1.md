# 会话隔离网关 v1

## 网关策略查询

平台管理员可通过 `GET /api/settings/agent-gateway` 读取当前网关的[策略快照](../schemas/agent-gateway-policy.v1.schema.json)。平台使用已配置的控制凭据和当前成员身份访问 `GET /internal/isolated/api/v1/gateway-policy`，禁止客户端指定目标。两个接口均不接收请求参数或正文。平台拒绝非管理员访问，网关不可用或快照不符合合同时返回 `503 AGENT_GATEWAY_UNAVAILABLE`，不展示旧值。

快照包含监听端口和范围、免认证路径、身份校验、会话隔离、启用的底座、白名单和容量上限。模型端点按完整地址精确匹配。仅展示豁免总数和最多 100 个去重源站，隐藏路径和认证资料。来源 IP 白名单和按时间窗口限流各自记录启用状态。HTTP 工作线程、连接等待队列和请求体大小分别计量。

## 逐轮版本

在 `execution` 模式，平台可在内部提交回合时携带已验证的 `applicationVersionId` 和 `expectedAgentId`。网关只接受当前会话绑定的智能体及小写标准 UUID，将版本写入该轮 `session.run_started.payload.application_version_id`。历史查询按执行时的底座和版本读取有权访问的同一应用修订，事件不参与后续路由。旧事件缺少版本证据时，不能通过底座名称猜测跨底座前的修订。

## 会话与隔离

### 授权体验复用已注册定义

隔离网关成功登记非内置智能体或由原注册者读取智能体时，内部回执顶层返回本次登记的随机 UUID `registrationRef`。同一网关进程中的同一绑定重复登记返回同一引用。平台只在已验证授权的同一空间内使用，禁止透传客户端参数、写入发布回执、日志或暴露给前端。

普通会话仍按原协议创建。授权体验调用 `POST /api/v1/chats` 时，`X-Studio-Owner` 和 `namespace` 属于会话使用者，`agentId` 指向发布者的冻结定义。平台成对提交 `registrationNamespace` 和 `registrationRef`，同时提交当前 `registrationEpoch` 和明确的底座。网关检查发布者与使用者的租户和工作空间相同、主体不同，并核实引用、进程代次和引擎。会话、历史、脚本工作区和检查点仍按使用者隔离。

- 正例为同一空间的两名已授权访问者各自新建会话，复用同一个发布者定义，产生两个独立会话。
- 反例包括只传一个引用字段、错误引用、旧进程代次、跨空间、指定其他引擎或借用内置助手。均拒绝创建，不退回使用者身份重新登记。

平台 DELETE /v2/sessions/{id} 仅允许当前所有者关闭空闲隔离会话。网关 DELETE /internal/isolated/api/v1/sessions/{sessionId} 仍要求 tenant、namespace、控制凭据和所有者。返回 200 及 {"status":"closed"} 才表示已确认回收。运行中须先取消，脚本已派发时不保证撤销外部副作用。关闭后保留平台审计索引，不可继续聊天。

创建会话成功时 chat.isolation 按[执行时隔离合同](execution-isolation-v1.md)返回 execution 或 session，chat.sessionId 与 chat.runtimeSessionId 相同。engine 延续既有版本兼容标识，AgentScope 的实际执行器为 Harness，目录及会话中以 runner 标明。

隔离网关注册、查询的回执不返回 MCP headers。平台按当前所有者核对脱敏后的工具配置。模型、工具和最终答复都使用相同的 run_id，平台按 user.message、session.run_started、agent.message 及 session.status_idle 投影结果。失败和取消分别以 session.error 和 session.interrupted 标识。网关另保留 session.run_finished、session.run_failed、session.run_cancelled 控制事件。

在 `execution` 模式，网关使用数据库时间和 `runtime_run.update_time` 管理执行权。受理时写入运行记录和原有 `session.run_started` 事件。心跳只更新仍处于活动状态且尚未到期的运行。数据库当前时间达到上次更新时间加租期时，执行权到期，同库网关须保持相同租期。

回收时锁定原会话和活动运行，再核对执行权是否过期。只有仍已到期的运行才会原子写入 `session.error`、`session.run_failed` 并释放占用，错误码为 `RUNTIME_RUN_INTERRUPTED`，业务状态为 `unknown`。后续对话从上次成功检查点继续，网关不重放中断操作。

下列执行网关配置均为非敏感项，修改后重启生效，默认值见[运行网关配置](../../studio-agent-java/src/main/resources/runtime/application.yaml)。

| 配置 | 默认值 | 有效范围 |
| --- | --- | --- |
| `STUDIO_RUNTIME_LEASE_SECONDS` | 90 秒 | 10 至 3600 |
| `STUDIO_RUNTIME_LEASE_HEARTBEAT_SECONDS` | 20 秒 | 至少 1，须小于租期 |
| `STUDIO_RUNTIME_LEASE_SCAN_SECONDS` | 20 秒 | 1 至 3600 |
| `STUDIO_RUNTIME_LEASE_THREADS` | 2 | 2 至 32 |
| `STUDIO_RUNTIME_TURN_TIMEOUT_MS` | 600000 毫秒 | 1000 至 600000，团队时限更短时取较小值 |
| `STUDIO_RUNTIME_PREPARE_TIMEOUT_MS` | 5000 毫秒 | 1 至 60000，只约束等待预热 |
| `STUDIO_RUNTIME_TURN_THREADS` | 8 | 每个底座 1 至 128，满载拒绝排队 |
| `STUDIO_RUNTIME_PREPARE_THREADS` | 2 | 每个底座 1 至 32，预热不占用计时线程 |
| `STUDIO_RUNTIME_WARM_SLOTS` | 32 | 每个底座 1 至 512 |
| `STUDIO_RUNTIME_SESSION_IDLE_MINUTES` | 30 分钟 | 1 至 1440 |
| `STUDIO_RUNTIME_SESSION_SCAN_SECONDS` | 60 秒 | 1 至 3600 |
| `STUDIO_RUNTIME_SHUTDOWN_SECONDS` | 22 秒 | 1 至 120 |
| `STUDIO_RUNTIME_MCP_DEFAULT_TIMEOUT_MS` | 15000 毫秒 | 1 至 MCP 超时上限 |
| `STUDIO_RUNTIME_MCP_MAX_TIMEOUT_MS` | 30000 毫秒 | 1 至 30000 |
| `STUDIO_RUNTIME_MCP_RESPONSE_BYTES` | 1048576 字节 | 1 至 1048576 |

主智能体和成员共用受理时确定的截止时间。预热、成员调用、审批和工具读取均受剩余时间限制。取消停止续租并通知在途请求。生成检查点后、发布成功事件前再核对截止时间、取消与执行权。失去执行权时保留 `RUNTIME_RUN_INTERRUPTED`，不得把后续网络取消异常作为失败原因。已发出的写操作不能凭中断判断已撤销。

网关按角色和轮次检查停滞。相同参数、相同结果的重复读取以及连续重复的调用序列触发重新规划。序列比对最多检查两段各 `STUDIO_LOOP_STOP_AFTER` 个调用，只保留摘要。新结果可以解除读操作拦截，同一轮写操作仍去重。原生计划工具也计入停滞检查，成员被拦截时记录 `span.loop_intervention` 并把原因交回主智能体。

平台与多运行时网关必须同时选择 execution 或同时选择 required 并使用独立的服务凭据。平台的执行服务与事件地址均指向此网关。所有现有执行路由在该模式限定于 /internal/isolated 前缀，保留原有控制与数据面独立认证。健康检查及不带私有信息的底座目录在原路径可读。网关拒绝没有此前缀的执行请求。普通服务不实现此前缀。

在场景级接口增加 X-Studio-Owner 请求头，格式为 tenantId/workspaceId/userId，三项均来自服务端验证的 WorkspacePrincipal，只允许 1 至 64 位 ASCII 字母数字、下划线和连字符。会话创建绑定身份和原始底座，发消息、查看事件、取消和关闭必须同时匹配原有命名空间校验和该身份。平台不得透传浏览器身份头。仅执行时隔离的 ID 采用 exec_ 加 32 位小写十六进制。整会话隔离 ID 采用 sbx_ 加 32 位小写十六进制。配置缺失、协议不匹配、工具未授权、失效租约和不支持的团队或记忆定义均拒绝，不能改走普通 Agent。生产配置为 runsc。本机 Docker 的 runc 模式仅允许显式开发或测试开关及本机回环。
