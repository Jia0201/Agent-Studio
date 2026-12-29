# studio-mcp

Agent Studio 的独立 Java MCP 服务，使用锁定的官方 Java MCP SDK 2.1.0、Tomcat 11.0.27。独立构建和启动；不实现 Agent ReAct，不读平台业务表，独立关系存储使用现有 MySQL 8.0 实例内专用逻辑库。

当前源码包含真实 Streamable HTTP 发现、固定目录、受限工具调用和持久操作账本；不再是 Maven 空工程。受控 HTTP 测试与正式厂商/业务接入、部署验收分别记录，不能互相替代。

## 构建与启动

```sh
# 在 project/ 根目录运行
./mvnw -pl studio-mcp -am clean verify
mkdir -p .local
test -e .local/mcp.json || install -m 600 studio-mcp/config/service.example.json .local/mcp.json
STUDIO_MCP_CONFIG_FILE="$PWD/.local/mcp.json" \
STUDIO_MCP_STORAGE_DIRECTORY="$PWD/.local/mcp-ledger" \
  python3 studio-deploy/run_backend.py mcp --profile development -- \
  java -jar studio-mcp/target/studio-mcp-0.1.0.jar
```

示例策略允许启动和查询健康状态。配置文件必须是服务账户所有的普通文件，禁止符号链接。macOS 和 Linux 使用权限 `0600`，Windows 使用仅当前用户可访问的 ACL。容器挂载时确认文件属主匹配容器运行用户。接入工具时，由管理员在独立的配置文件中提供身份、端点和授权。

配置文件由运维提供，不能提交真实 token。启动前检查端口范围、超时、授权列表类型和身份冲突。平台服务令牌不能与管理或消费令牌复用。配置由 `McpConfiguration` 加载，字段包括：`port`（默认 18105）、`storageDirectory`、`timeoutMs`、`allowedEndpoints`、`principals`、`platformServiceToken`、`approvedReadOnlyPolicies`。本地默认监听 `127.0.0.1`，容器可通过 `STUDIO_MCP_BIND_ADDRESS` 配置监听地址。健康检查 `GET /healthz`。端点精确匹配 allowlist，无代理/重定向；默认只接受 HTTPS 与明确允许的本机受控 HTTP。

`platformServiceToken` 是内部管理身份。`approvedReadOnlyPolicies` 是网关管理员独立批准的 endpoint→工具名集合；平台资源的白名单以及上游 `readOnlyHint` 均不能自行扩大这份策略。正式 Agent 的消费身份只能使用已绑定的资源版本。

## 全局工具限流

平台管理员可在「系统设置 → MCP 网关」调整所有 MCP 共用的每秒工具调用上限。具体请求、范围与超限行为见[策略合同](../studio-contracts/docs/mcp-gateway-policy.md)。限流按自然秒计算，默认 0 表示不限流。修改策略保留当前秒的已用额度。

MySQL 模式下，先在 MCP 专用库执行 [mcp-rate-limit.sql](src/main/resources/db/mcp-rate-limit.sql)，再更新服务。该脚本可重复执行，已有策略保持不变。服务账号需要该表的 SELECT 与 UPDATE 权限。所有网关实例必须连接同一个可写主库。计数基于数据库时间，使用条件更新原子占用额度，提交后才调用远端工具。缺少表、状态损坏或存储异常时拒绝新工具调用，禁止退回无限流。

开发及测试的文件模式在同一账本的 `operations/` 下通过文件锁和原子替换共享限流状态。迁移时保留 `rate-limit.json` 和 `rate-limit.lock`，离线迁移同步策略与修订号。不同本地目录间不共享额度。

## 新增管理测试边界

平台对外接口固定资源版本：

- `POST /api/agent-resources/{id}/revisions/{revision}/mcp/discover`，body `{}`。
- `POST .../test-calls`，`Idempotency-Key` 必填，body `{tool, arguments, catalogHash}`。
- `GET .../test-calls/{operationId}`，只读取旧结果，不重投工具。
- `GET .../test-calls?cursor=0&limit=20`，最大 50 条，返回 `nextCursor`；按登记顺序分页。

平台先验证资源 owner、tenant、workspace 和类型，读取固定修订，再结束数据库读取并请求网关。endpoint、策略与作用域不由浏览器指定。测试参数最多 32 KiB；返回只投影业务字段，不暴露管理 token、consumer token 或凭据引用。

网关内部端点：

| 身份 | 路径 | 行为 |
|---|---|---|
| 服务管理 | `POST /internal/v1/management/discover` | 真实目录发现，独立策略允许状态 |
| 服务管理 | `POST /internal/v1/management/test-bindings` | 固定目录和工具集合，签发 test-only capability |
| 服务管理 | `POST /internal/v1/management/audit` | 读取指定操作或有界分页 |
| 测试消费 | `POST /v1/management-tests/{bindingId}/calls` | 授权、目录漂移和 schema 校验后的真实工具调用 |

管理测试采用 `ResourceTestScope(tenantId,workspaceId,actorId,resourceId,revision,purpose=management-test)`，不伪造 applicationId。`mcptest1` 与正式 Agent 的 `mcp1` 使用不同签名域和验证入口；管理服务 token 不能直接调用工具；测试 token 不能调用正式 MCP transport 或管理 API。

同一资源修订不能替换绑定目录。目录变化返回冲突，须显式更新资源版本。每次新调用仍核对目录与当前网关策略；撤销批准后旧 capability 也不能执行。已完成操作按相同幂等键直接读取固定结果，不连接上游；同 key 不同参数冲突。派发后断线或结果未知不能重放；`state=completed` 只表示已持久化工具结果，业务错误仍由实际 `result.isError` 表达。

## 持久化、审计和回退

新测试数据在 `storageDirectory/management-tests/<scope hash>/`。一个固定 binding 文件、独立操作账本和 65 字节固定宽索引；分页按偏移读取最多 50 条，不扫描整个存储目录，不后台轮询。旧 Agent bindings 与 operations 原文件保持兼容，不迁移或删除。

审计只覆盖通过前置校验并进入工具派发账本的管理测试；未授权、schema 错误、目录漂移等派发前拒绝直接返回错误，不伪造已执行记录。索引或日志存储失败时返回错误，不自动重试工具。开始记录先落盘，完成记录保留实际开始/结束时间；未知没有结束时间。列表不返回参数/结果，详情对常见凭据字段及 Bearer 值脱敏；原始私有账本仅服务可读。正式 Agent 工具事件仍由执行域 Debug 读取，不混入管理测试列表。

回退：停止接收管理测试，保留存储目录；退回上一版 MCP 产物和平台产物即可，旧版本不会读取新 management-tests 数据。不能清空未知操作后重发。单实例本地账本不是多副本分布式协调，尚未实现 OAuth、跨节点存储与自动归档。

## 验证范围

`ManagementCallsTest` 使用受控本机 MCP HTTP 上游验证真实 SDK 调用、0 值、重复提交、scope 隔离、purpose token 隔离、未知结果重启不重放、目录漂移、权限撤销、schema、脱敏和有界审计。保留原 Gateway、Capability、ServiceBoundary 测试。

共享合同位于 `studio-contracts/schemas/mcp-management-*.v1.schema.json`，同一批 18 个正反例供 Java 和 JavaScript 验证：

```sh
node --test studio-contracts/test/mcp-management.test.mjs
```

平台 HTTP/H2 边界由 `McpManagementApiTest` 验证；根工程统一运行平台 Maven。尚未修改 MCP 页面按钮，尚未进行本轮浏览器验收，也未调用真实厂商或用户业务接口。服务重启/部署由整体验收统一安排。

## MCP 工作区与同步 HTTP 工具（2026-11-02 增量）

Java 平台的工作区 API 保存在 `mcp-workspace` 资源修订中；草稿、目录证据、测试操作、示例、输出候选和正式 `agent-resource` 分开。管理端先保存固定修订，再发现/测试；浏览器不能直接提交任意 URL 给网关执行。正式发布后的资源在 `PlatformMcpBindings` 中重新核对 owner 与固定修订，使用原 `sourceCatalogHash` 注册正式消费绑定，复用 `/mcp/{resourceId}/{revision}` 官方 Java MCP SDK transport。测试消费身份不能作为正式 Agent 身份。

来源分为 `remote_mcp` 与 `http`。远程来源使用 SDK 的 initialize、tools/list、tools/call，保留上游 inputSchema/outputSchema。HTTP 来源把配置转换为实际 MCP Tool；HTTP 来源的 discover 只返回 `configuration_validated`，不声称已调用上游业务接口。只有真实测试调用产生成功结果后，平台才能保存返回示例及候选 schema。

HTTP 支持同步 JSON 和最多 32 个工具、100 项输入映射。输入按 RFC 6901 JSON Pointer 映射到 Path/Query/Header/Body，保留 0、false、空串与 null，根指针空串可复制完整输入或包装根响应。Path 仅作为单一段编码，禁止路径穿越；禁止重定向、动态 host 和配置外端点。超时 100—30000 ms，响应最大 1 MiB，完整响应读取受超时控制。输出按实际 JSON 验证 outputSchema；必须配置业务成功断言，HTTP 200 本身不等于成功。上游业务错误与 schema 不匹配返回真实 `isError`，不是成功样本。

HTTP 独立授权字段为 `approvedHttpToolDigests`，缺省空集合。摘要由 `Gateway.httpToolApprovalDigest(source, toolName)` 计算，包含完整工具定义，以及继承后的有效认证引用/版本，不包含凭据明文。更改 URL、方法、参数映射、业务断言、schema 或凭据引用都需要重新审批。HTTP 方法、平台 `readOnly` 标志、上游自报提示均不能代替独立管理员的只读策略批准。`allowedEndpoints` 仍须明确批准端点或 HTTP 来源的 origin。

上游凭据由平台独立 `mcp-credential` 资源加密保存；普通响应只含 id、十进制 revision、mask、revoked 与时间。创建凭据也不回显输入 secret。固定历史版本可用于旧资源，但当前凭据一旦撤销，所有修订立即拒绝平台解析。平台调用 `/internal/v1/credentials/revoke` 通知网关；通知失败会明确返回 `MCP_GATEWAY_REVOCATION_PENDING`，重复 DELETE 仅重发撤销，不重新执行工具。

网关秘密仅存有界内存，绑定文件只保存引用。重启后若尚未通过授权平台注册重新装载秘密，返回 `CREDENTIAL_UNAVAILABLE`，不会猜测或降级无认证。已收到撤销通知的现存测试和正式绑定会拒绝旧秘密。实际秘密、常见凭据字段、JSON 文本中的敏感字段都在工具结果入账前脱敏。密钥不进入模型参数、普通响应或调试样例。

本增量在受控临时 loopback HTTP/MCP fixtures 下完成 20 项 MCP 测试，包含 8 项 HTTP/认证增量，全部通过，并完成 `test package`。覆盖真实 SDK tools/list/tools/call、映射值、根 JSON、业务失败、输出 schema、幂等、超时未知不重放、无批准拒绝、认证版本变更重新审批、远程目录漂移、认证传递、撤销与秘密脱敏。证据为 `target/http-workspace-verification.json` 和 Surefire XML；没有重启共享 18105，也未运行 Live 厂商或用户业务调用。本次构建产物不代表当前运行服务已经升级。

工作区跨语言 wire 合同在 `studio-contracts/schemas/mcp-workspace-*.schema.json`，同一批 16 个正反例供 Node 与 Java；可运行 `node --test studio-contracts/test/mcp-workspaces.test.mjs`。平台凭据/正式绑定测试为 `McpWorkspaceCredentialApiTest`，平台统一构建负责其最终结果。

停用本增量时保留工作区与全部操作记录，停止新 HTTP 来源绑定即可。旧原生 MCP 绑定可继续运行；已经创建的 HTTP/sourceConfiguration 绑定依赖本版适配器，不能假设旧 JAR 能消费新格式。不要删除 unknown 账本以制造重试。此增量尚不支持 OAuth 流程、异步任务型 HTTP 接口、流式 HTTP 上游、多副本网关账本或自动恢复已丢失的凭据缓存。

### 旧管理端的上游凭据

只有在旧的 /v1/discover 或 /v1/bindings 使用 credentialRef 时才需要迁移配置。过去把请求中的引用作为任意系统环境变量名读取，现改为运维在服务配置内逐项授权。

```json
{
  "approvedCredentialBindings": [
    {"tenantId":"tenant-a","workspaceId":"workspace-a","applicationId":"agent-a",
     "endpoint":"https://example.invalid/mcp","credentialRef":"ORDERS"}
  ]
}
```

该地址还须列入 allowedEndpoints。仅 MCP 进程读取私密环境变量 STUDIO_MCP_UPSTREAM_ORDERS，引用与租户、空间、应用、完整端点精确匹配。无凭据接入及平台 UUID 凭据修订的请求格式保持不变。不要在配置示例、模型上下文或日志内加入密钥。

### 绑定与幂等回执迁移

使用独立逻辑库 `studio_mcp_*`，可在现有 MySQL 8.0 实例内建立。只迁移 MCP 自管运行绑定、管理绑定、操作回执及管理索引。平台业务库和 AgentScope 自管库不参与。当前默认文件模式，禁止服务启动时自动迁移或降级。以下均需在审批通过的维护窗口执行。

1. 停止 MCP 新请求并排空，在源目录离线制作只读备份，包含 operations、management-tests 和 binding-*.json。保存备份摘要及当前构建和配置。数据库管理员另行备份目标库。整个迁移期间保持唯一写入方停机。
2. 将专用目标库的连接配置通过私密环境注入 STUDIO_MCP_JDBC_URL、STUDIO_MCP_JDBC_USER、STUDIO_MCP_JDBC_PASSWORD，并分配 1–1023 唯一 STUDIO_MCP_NODE_ID。URL 格式为 `jdbc:mysql://host:3306/studio_mcp_test?sslMode=VERIFY_IDENTITY`。先在空库依次执行 `src/main/resources/db/mcp-v1.sql` 与 `src/main/resources/db/mcp-rate-limit.sql`。服务账号只授予本库必需读写权限。
3. 在打包目录执行 `java -cp studio-mcp-0.1.0.jar io.agentstudio.mcp.migration.McpMigration inspect /backup/mcp`，核对数量、来源和 SHA-256。确认后执行 `java -cp studio-mcp-0.1.0.jar io.agentstudio.mcp.migration.McpMigration apply /backup/mcp SHA256`。只接受空目标。历史缺失的 scope 不自行猜测，运行回执保留原始派发键。未知结果不重发。首次无历史才允许显式使用 apply-empty。迁移中每条回读校验，最后同一事务写入切换记录。连接异常时先核实切换记录，不自动重跑。
4. 将 STUDIO_MCP_STORAGE_BACKEND 设为 mysql，STUDIO_MCP_MIGRATION_SHA256 设为核对后的摘要。未迁移、摘要不符或连接失败均拒绝启动。切换后验证固定绑定、历史回执、重复调用和结果未知。新模式仍需 storageDirectory 供 Tomcat 临时目录使用。
5. 回退前停止写入。尚未在新库产生新记录时可恢复备份和旧配置。产生新记录后须先对账并恢复所有新增绑定和回执，尤其 unknown 记录，禁止直接切回旧副本。保留两侧数据，勿删除原表、文件或自动重放操作。

生产配置和对应 Docker 镜像使用 `STUDIO_ENV=production`。必须显式设置 `STUDIO_MCP_STORAGE_BACKEND=mysql`、完整连接属性和已审核的迁移摘要。连接 URL 只允许指定目标库和校验证书选项，不接受账号密码。开发和测试环境未配置数据库时可保留文件模式。

新回执及迁移写入的历史回执对入参、结果中的常见凭据字段和 Bearer 内容脱敏，包括工具返回的内嵌 JSON 文本。保留原备份、操作键、原始指纹和状态，按脱敏后的内容逐条回读核对。请单独限制未脱敏原备份的访问。
