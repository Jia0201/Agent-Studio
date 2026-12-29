# Agent Studio 官方执行集成

默认[仅执行时隔离](../studio-contracts/docs/execution-isolation-v1.md)。网关在 JVM 内运行 AgentScope Java 2.0.5 Harness 和 Google ADK，使用受控 Node 子进程运行 Pi SDK。此模式下对话无需 Docker。三套底座均支持[主智能体规划与原生多智能体协作](../docs/changes/2026-12-26-native-teams.md)，主、子智能体共用模型网关。选择 [整会话隔离](../docs/changes/2026-12-15-session-sandbox.md) 后会话由独立节点执行。手动设置 `off` 则沿用旧的直连配置。会话固定底座、身份和修订，具体开关见[部署说明](../studio-deploy/BACKENDS.md#三底座会话隔离)。

旧版部署还支持完整的 AgentScope Service，由官方 Service 管理控制面、数据面、队列、会话和运行事件。源码版本与补丁见[组件锁文件](components.lock.json)，本地构建、会话兼容与回退见 [2.0.5 升级记录](../docs/changes/2026-12-13-agentscope-2.0.5.md)。

源码快照、运行库校验和许可材料见[分发说明](distribution/README.md)。三套底座和内置助手的验证范围见[开源专项记录](../docs/changes/2026-12-30-agent-runtime-readiness.md)。

## 当前资源绑定

执行网关从 [runtime/application.yaml](src/main/resources/runtime/application.yaml) 加载默认引擎、监听参数、上游地址和持久化超时。环境变量优先于 `SPRING_CONFIG_ADDITIONAL_LOCATION` 指定的单个绝对路径 YAML 文件，再使用包内默认值。外部 YAML 只接受网关列出的非密键。模型授权、存储身份和 Redis 凭据保留原有独立入口。评测使用该网关的[容器编排与配置关系](../studio-deploy/README.md#评测链路的容器配置)。

1. Java 平台保存 Agent 配置时，冻结每个模型的 deployment、provider、credential 版本。客户端请求幂等回执先检查，再解析依赖，重试不会切换版本。
2. 平台将固定模型快照写入 MySQL。快照含配置与固定凭据引用，不含 API Key。网关与官方 `ModelProvider` SPI 通过[内部模型接口](../studio-contracts/docs/internal-model-pin.md)读取快照并核对 SHA-256 指纹。
3. SPI 用独立内部服务身份调用平台 `/internal/agent-models/{fingerprint}`。平台校验既存指纹、租户/空间/用户归属、固定版本及当前撤销状态后返回凭据；浏览器登录态不能调用该接口。
4. 所有 Skill 从 `skills/{name}/SKILL.md` 开始。平台通过官方 Workspace API 写入文件，发布不可变 Workspace revision 后绑定官方 Agent。仅在创建请求中增加 `definitionFiles` 不会生效。
5. MCP 通过独立 Java 网关授予的绑定级消费身份调用。上游端点与只读工具必须经过网关服务端审批；管理员凭据不下发给 Agent。运行定义固定资源版本与工具目录，不能绕过网关直连上游。

模型创建、ReAct、Skill 加载、工具调用和状态均由官方框架执行。只有配置了 Skills 时，才为官方 `load_skill_through_path` 增加读取权限。它按本次运行过滤后的 SkillCatalog 查找框架实际公布的 `skill-id`（来源后缀由官方仓库合并顺序确定）。Agent 先查看 SKILL.md 和文件清单，再按需读取参考文件。读取不会执行脚本，也不会暴露宿主路径。未授权的宿主 Shell、文件工具、动态团队及 Skill 修改工具保持关闭。

## 网络与超时

`PinnedModelTransport` 使用官方 `OkHttpTransport` 扩展点。公开 HTTPS 模型地址先解析并检查全部 IP，再把该地址集合固定到实际 OkHttp DNS 回调，防止检查后再次解析导致 DNS 重绑定。连接不使用代理，不跟随重定向，不做连接失败自动重试。隔离测试 HTTP/私网端点必须精确出现在运行环境批准列表中。

`requestTimeoutMs` 限制单次模型 HTTP 调用；官方 `GenerateOptions.ExecutionConfig` 设为最多一次尝试。它**不是整次 Agent 运行的总超时**。多个推理轮次和工具调用仍可能使总运行时间超过单次调用限制，不能把此项当作总 Run 预算已实现。

## 执行网关 WebSocket

内部入口 `/internal/isolated/api/turns/ws` 使用 Netty 处理握手、分片和控制帧。平台在同一连接提交消息、接收回执和读取后续事件。网关只在确定未受理时返回[明确拒绝帧](../studio-contracts/docs/gateway-event-socket.md#受理与拒绝)，中断后按已消费序号恢复订阅。仅允许平台经内网访问，沿用已有控制面与数据面身份。

下列配置均为非密整数，使用 [runtime/application.yaml](src/main/resources/runtime/application.yaml) 或同名环境变量，重启执行网关后生效。端口变更需同步平台。

| 配置 | 默认值 | 范围 | 用途 |
| --- | ---: | --- | --- |
| `STUDIO_AGENT_EVENT_WS_PORT` | 18208 | 1–65535 | 内部推送监听端口 |
| `STUDIO_AGENT_EVENT_WS_IO_THREADS` | 2 | 1–128 | Netty 事件循环线程数 |
| `STUDIO_AGENT_EVENT_WS_LIMIT` | 512 | 1–16384 | 同时保持的连接上限 |
| `STUDIO_AGENT_EVENT_WS_HANDSHAKE_SECONDS` | 5 | 1–60 | 升级握手超时，秒 |
| `STUDIO_AGENT_EVENT_WS_IDLE_SECONDS` | 45 | 1–600 | 读空闲与单次写入超时，秒，应大于平台心跳间隔 |
| `STUDIO_AGENT_EVENT_WS_SHUTDOWN_SECONDS` | 2 | 1–60 | 事件循环停止等待上限，秒 |

## 构建与运行

默认执行网关使用 JDK 17 及以上和仓库自带的 Maven Wrapper。首次构建时 Maven 自动下载官方 AgentScope 2.0.5，固定团队通过公开的 `SubagentsMiddleware` 注册。新电脑无需单独安装补丁或下载上游源码。请使用独立缓存，避免旧版 Service 的同版本补丁构件进入默认网关。

```sh
# 在 project/ 根目录运行。Windows PowerShell 使用 .\mvnw.cmd
./mvnw "-Dmaven.repo.local=$PWD/.local/runtime-maven" -pl studio-agent-java -am "-Dmaven.test.skip=true" package
python3 studio-agent-java/distribution/assemble.py
```

在干净的源码目录打包，按[分发说明](distribution/README.md)核对构件和随附许可。Docker 的 `runtime` 构建使用独立的官方依赖缓存，校验与本机相同的清单。旧版 `control`、`scheduler`、`gateway` 和 `dataplane` 保留锁定的源码补丁，使用单独的构建阶段。

成员的模型快照可分别设置采样参数、输出长度和文本输入上限，详见[成员模型参数](../studio-contracts/docs/internal-model-pin.md)。使用官方数据面插件时，需同时加载构建生成的 `target/extensions/jtokkit-1.1.0.jar`。执行网关在 `runtime-libs` 加载同一依赖。

执行网关的主类为 `io.agentstudio.agent.runtime.gateway.AgentRuntimeMain`，运行时需同时加载 `studio-agent-java/target/studio-agent-java-0.1.0.jar` 和同目录下 `runtime-libs` 中的依赖。完整受控栈的本地启动使用 `../studio-deploy` 中的脚本。

### 历史 Managed 会话的原生服务

仅在部署旧版 AgentScope Service 时，按[从源码构建](../docs/changes/2026-12-13-agentscope-2.0.5.md#从源码构建)应用组件锁中的补丁，并将网关 JAR 作为插件加载到官方数据面。

新建会话统一走执行网关。以下配置仅适用于保留的官方 Managed Service 绑定。部署方可[手动配置专用身份](../studio-deploy/BACKENDS.md#手动配置)并预置每个所有者的命名空间授权。运行账号不能使用管理员身份。官方数据面与普通运行网关使用各自的模型回调授权。

本机测试预览还可选择[预览工具](../studio-deploy/BACKENDS.md#本机测试预览工具)，不要与手动方式混用。先准备测试库、官方组件和运行网关，在 `project/` 下执行 `python3 studio-deploy/native_preview.py check` 核对作用域数量。确认范围后运行 `python3 studio-deploy/native_preview.py sync` 预置授权，首次启用时重新加载 `data,platform`。新所有者需要再次同步。已核验的同一账号可执行 `python3 studio-deploy/native_preview.py renew` 热续签，仅更新登录令牌。工具仅用于本机，停用时先排空会话，移开 `.local/v2-runtime/preview-native.enabled` 并重启上述两个组件。

原生会话通过 `runner=managed` 识别。同步升级平台和数据面插件后，工作台新建的个人调试会话可通过[本轮沙箱授权](../studio-contracts/docs/execution-isolation-v1.md)读写附件、使用禁网沙箱运行 Python 或调用入口成员绑定的固定版本 Skill。新绑定带有 `selectPath: true` 时，Agent 仅在需要执行脚本时提交包内相对路径和业务输入。网关与原生工具均使用[同一参数结构](../studio-contracts/docs/skill-sandbox-execute-v1.md)，旧绑定仍使用固定脚本。脚本只在独立沙箱执行，团队其他成员不继承授权。原生服务不可用时不会切换或重复提交。

### 运行配置

运行环境需提供：

- AgentScope、Pi 和 Google ADK 通过[内部模型接口](../studio-contracts/docs/internal-model-pin.md)按 SHA-256 读取快照，无法读取时停止本次解析。运行时无需挂载历史目录。
- `STUDIO_MODEL_ALLOWED_ENDPOINTS`：逗号分隔的精确隔离测试端点。
- `STUDIO_PLATFORM_RESOURCE_URL` 指向 Java 平台。非回环地址须同时设置完全一致的 `STUDIO_TRUSTED_PLATFORM_ORIGIN`。
- `STUDIO_PLATFORM_RESOURCE_TOKEN`：独立内部服务令牌；不写入仓库或日志。

关闭新数据面及新网页入口即可停用新链路，不删除旧工程、旧会话或旧数据库记录。旧 Python 状态不能作为 Java 检查点加载。

## 已验证与限制

定向单测验证了配置指纹、参数零值、内部凭据接口鉴权、固定 DNS、私网拒绝以及禁用重定向/自动重试。受控整链及浏览器结果以本轮 `studio-deploy` 验证报告为准；这些测试不代表 Live 厂商联调或公网部署成功。

AgentScope 的模型协议包括 OpenAI Chat、Responses 和 [Anthropic Messages](https://platform.claude.com/docs/en/api/messages/create)。平台端固定模型、凭据版本和最终地址，详见[模型快照约定](../studio-contracts/docs/agent-builder.md#创建助手和-agentscope-的模型协议)。支持模型声明允许的 `temperature`、`top_p` 和 `max_tokens`。

- Messages 通过 AgentScope 现有模型 SPI 和隔离网关共用的传输适配器发送。平台配置基础地址时应包含版本路径，例如 `https://api.anthropic.com/v1`。未指定 `max_tokens` 时采用 4096。Pi、ADK 仍拒绝此协议。
- Messages 仅处理文本、受控内联图片和 PDF、普通函数工具及结果。收到 [message_stop](https://platform.claude.com/docs/en/build-with-claude/streaming) 前不得执行工具。流中断、超过输出上限、未授权调用、签名思考块和服务端工具按失败处理。保留用户原始请求，不自动重发。

固定主从团队已增加受控装配，详见下节。其他拓扑、自定义上下文压缩、完整记忆资源接入和单 Agent 整次运行总预算/超时尚未完整承接。读取 Skill 和申请沙箱执行分别授权，默认框架策略也不等同旧平台的全部自定义策略。

## 模型观测适配

`ModelEvidenceMiddleware` 通过官方 `MiddlewareBase.onModelCall` 观察现有执行流。补丁 `0004-model-evidence.patch` 将它的脱敏数据附加到官方持久化模型 span 事件：请求为 SDK 规范化 messages/tools/显式参数，响应来自实际模型块增量，不是原始 HTTP 报文。事件保留真实 reply ID，并由官方运行管理器关联真实 run ID，仍使用原有 epoch 写入检查。每次调用的请求、响应分别限制为 65536 字符；超出明确标记 truncated。模型报错或取消没有正常 end 时，不伪造完整响应。只有官方数据面重新构建并加载插件后，此采集才会生效，历史日志不会被补造。

## 官方 Service 的历史固定主从团队配置

补丁 `0005-fixed-supervisor-teams.patch` 在官方完整 Service 的数据面装配固定团队，仍由官方 `SubagentsMiddleware`、`DefaultAgentManager`、`AgentSpawnTool` 和 ReAct 执行。平台编译 `studio/fixed-team.json`，文件进入官方不可变 Workspace/Agent definition；其中每个成员独立固定模型参数、指令 Skills 和 MCP 绑定。只支持主成员按需选择配置白名单内的叶子成员，未选成员不会执行；顺序/固定并行模板、多层委派明确拒绝。固定注册表不加载 `general-purpose` 或工作目录动态子 Agent。

在非 execution 模式下，平台默认拒绝多成员运行，返回 `FIXED_TEAM_RUNTIME_NOT_ENABLED`。仅在官方数据面已应用并重新构建全部补丁、确认实际加载新 JAR 后，才可为 Java 平台设置 `STUDIO_FIXED_TEAM_ENABLED=true`。本机预览工具启用后默认打开该开关，可在启动平台时显式设为 `false`。关闭开关会阻止新的多成员配置准备。停用已有团队消费入口仍需停止派发并等待在途运行终止。

成员委派强制使用官方同步路径，不允许模型转后台或超时提升后台任务。父子模型/工具调用共用配置的绝对 deadline，超时作用于实际 publisher，不把公开事件流断开当作执行停止；CP 准备、排队及外部副作用撤销不属于该保障。主轮结束会关闭本轮创建的子成员/MCP 客户端，保留官方持久状态和证据。

真实成员边界持久为 `span.agent.start/end`，保留实际 `reply_id`、成员、子会话、source 和事件时间。重复委派使用不同官方子会话；文本缓冲按 source 隔离。子结果/推理存为 `agent.child_message/thinking`，根结果仍为 `agent.message`，公开聊天不混入子成员最终输出。当前没有采集根工具调用 ID 与子调用的直接关联字段，不补造该字段。

历史验证记录仅保存在原验证机。下文的 `output/` 路径不随 Git 分发。

当时的验证以 `../output/archive/2026-12-12/studio-agent-java/verification/fixed-team-build-20261101.json` 为准。受控测试使用进程内确定性模型和本机临时 HTTP MCP，覆盖实际官方主 Agent → 指定子 Agent → 指令 Skill 加载 → HTTP 只读工具 → 根最终结果；不代表远程正式 Service、Live 厂商或浏览器多成员验收通过。

## 固定 Skill 包参考文件（0006，尚未加载到共享服务）

按 `components.lock.json` 依次应用 `0001` 至 `0005` 后，再应用 `patches/0006-fixed-skill-resources.patch`。补丁将固定子成员的 Skill 仓库改为只读内存快照：保留该成员已发布包内的参考文件和示例，禁止写入，不带 `originDir`，不允许宿主文件回退。继续使用官方 `SkillLoadTool` 和原有成员白名单、权限及执行循环，不新增 Shell 或脚本执行权限。根 Agent 的官方 `DefinitionStoreSkillRepository` 已支持同类资源读取。

二进制文件以 `base64:` 文本保留并返回，不能据此认定模型已支持图片、文档解析或代码执行。CP 发布会过滤的保留目录和路径必须在平台保存运行配置前明确拒绝，不能无声丢弃。

官方默认 WebClient 缓冲不足以接收合法 1 MiB 二进制文件编码后的配置。补丁只把内部 session resolve 响应缓冲设为 16 MiB，超过时明确返回 502；其他官方客户端路径保持默认。平台另执行聚合 `definitionFiles` 序列化后 8 MiB 总预算，单文件解码后 1 MiB、单 Skill 包解码后 2 MiB 限制不变。默认 JDBC DefinitionStore 使用 PostgreSQL TEXT；CP 的独立 KV HTTP 1 MiB 限额不是此默认存储路径。

`../output/archive/2026-12-12/studio-agent-java/verification/skill-package-build-20261102.json` 记录实际命令、退出码、时间、补丁及隔离 JAR 哈希。隔离官方 reactor 的 **10 项测试通过并成功打包**：其中 2 项官方加载工具测试、2 项固定仓库测试、3 项实际主从/MCP及 deadline 回归、3 项真实本机 HTTP 配置大小测试。新链路实际经过子成员加载主指令、参考文件和二进制示例，再调用只读 MCP；未选成员没有执行。补丁已在临时目录实际重放，与构建源 7 个文件逐一比对一致。初次依赖解析、受控 fixture 和旧缓冲基线断言失败日志同样保留。

本轮只构建 `.local/verification/skill-package-20261102/upstream` 的隔离副本，未改共享上游源码、未替换运行制品、未重启服务。**共享 DP 尚未加载 0006，默认团队开关不变；不能把隔离测试通过当作已上线支持完整包。** 平台参考文件能力只有在确认实际数据面已加载对应补丁后才能启用。未验证远程完整 Service、Live 厂商及浏览器验收。停用新能力时停止新增相应配置派发，保留在途固定版本及历史数据；不要重放未知结果运行。

## 固定只读记忆（0007，尚未加载到共享服务）

在 `0001`—`0006` 后应用 `patches/0007-fixed-readonly-memory.patch`。单 Agent 定义可携带 `studio/fixed-memory.json`（`studio-fixed-memory/1`）：1—8 个明确文档，每项固定 `ms_*` storeId、`seed.txt`、整数 `headVersion: 1` 和 UTF-8 正文 SHA-256。必须与官方快照 `defaultMemoryStoreIds` 和实际授权 memory mounts 完全一致。重复、额外 mount、路径越界及同时声明固定团队均拒绝；没有该清单的旧官方定义保留原行为。

`HarnessAgentBuildService` 在该受控分支将官方 `MemoryDocumentStore` 包装为固定只读视图，再复用官方 `MemoryStoreFilesystem` 与 `ManagedMemoryTools`。权限只应放行 **`memory_store_list`、`memory_store_read`**。每次读或列举都通过官方 session-scoped CP 客户端重新检查文档 store/path/version/hash；任何漂移立即失败，不把变化正文交给模型。列举只访问已固定文档，不扫描其余文档。`put/delete` 始终拒绝，官方写入/编辑工具也被只读 mount 拒绝，不开启 Shell、宿主文件工具或追加写。

这不是旧版本正文恢复：上游文档变成 v2 后，即使旧配置固定 v1，也会拒绝读取，直到平台另行发布明确的新配置；本轮采用不可变初始投影，不能把 v2 或运行中变化静默当作 v1。

实际受控验证见 `../output/archive/2026-12-12/studio-agent-java/verification/fixed-memory-build-20261102.json` 及同目录完整日志。隔离官方 reactor **8 项通过并打包成功**（6 项新固定记忆测试、2 项官方只读访问回归）。测试包含同一批跨语言合同正反例、真实官方 ReAct 调用 `memory_store_read`、真实 Toolkit 对漂移文档返回错误而不泄露正文、白名单/多成员/写入拒绝。无独立记忆循环或平台数据库读取。补丁在临时目录重放后，5 个文件与构建源逐字节相同。

产物仅在 `.local/verification/fixed-memory-20261102/upstream`；未修改共享上游、0006 已验证产物或运行 JAR，未重启任何服务。**平台固定记忆能力开关保持默认关闭，只有实际加载 0007 后才可启用。** 本轮不代表远程 CP 存取、真实厂商或浏览器记忆链路验收通过；追加写、自动记忆管理、多成员记忆权限均未开放。

## Debug 真实 Attempt 关联（0008，尚未加载到共享服务）

在 `0001`—`0007` 后应用 `patches/0008-run-attempt-correlation.patch`。只对官方 `session.run_started` 增加诊断字段：`attempt_id`、`turn_id`、`dispatch_generation`、`agent_task_id`。它们来自本轮获得租约时捕获的不可变 `ManagedExecutionScope`，不会重新解析当前会话，也不会采用其他重试的 Attempt。原 `run_id` 和官方 fencing、持久化、CP 镜像路径不变，不新增运行状态机。

只有实际已知字段才输出；非 managed 执行没有 scope 时仅保留 `run_id`。缺失的生成代数默认值 0、空标识和解析产生的字符串 `null` 不当作采集证据。事件不包含整个 taskContext、租户或凭据，历史事件不会被补写。这些关联字段用于管理端 Debug；公开访客/H5仍应只获得安全状态和根输出。

`../output/archive/2026-12-12/studio-agent-java/verification/debug-correlation-build-20261102.json` 记录隔离构建命令、退出码、完成时间、源码补丁和 JAR 哈希。**25 项定向测试通过并成功打包**：4 项新关联测试通过实际 `SessionTurnRunner`/`AgentRun` 及可控构建等待验证持久化，另含 7 项准入、1 项状态 fencing、12 项事件映射、1 项 CP scope 回归。初次测试夹具因 Mockito 重载歧义编译失败，修正为明确字符串参数后通过，失败日志保留。

未更改 0007 或共享上游源码/运行产物，未重启服务。新包仅在 `.local/verification/debug-correlation-20261102/upstream`；当前共享服务不能据此认定已有这些字段。独立 Debug 的定位/投影接口及前端接线另行验收，不将本轮构建称为远程或浏览器验证通过。

## 多底座并存运行时（AgentScope / Pi / Google ADK）

在保持原有官方 AgentScope 2.0.5 SPI（`PinnedModelProvider`、`PinnedModelTransport`、`ModelEvidenceMiddleware`）完全兼容的前提下，`studio-agent-java` 新增统一多底座网关（`io.agentstudio.agent.runtime.*`），支持三种 Agent 执行底座**同时并存**：

下表说明默认 `execution` 模式。注册、续聊和重启均须使用会话固定的引擎版本。

| 创建时的选择 | 原生处理及恢复内容 |
|---|---|
| AgentScope Java 2.0.5 | Harness 压缩上下文。直连网关恢复 AgentState 中的上下文、摘要、任务与计划。托管 Service 使用独立的 PostgreSQL，不能混用检查点。 |
| Pi Coding Agent 1.12.0 | [锁定的 SDK](pi-native/README.md) 使用 SessionManager 读写原生 JSONL，保存整棵会话树和活动叶节点。运行标识为 `pi-coding-agent-1.10.0`。 |
| Google ADK Java 1.16.0 | Runner 按 EventsCompactionConfig 调用 LlmEventSummarizer。网关实现 BaseSessionService，恢复 Session 中的事件、摘要和已经应用增量的状态。 |

网关以运行库 MySQL 的成功事务为续聊依据，Redis 缓存加密检查点 30 分钟。原生临时文件仅供本轮 SDK 读写。详见[三套底座的存储边界、权限与升级注意事项](../docs/changes/2026-12-23-native-session-storage.md)。

`off` 和 `required` 的旧 Pi 路径仍使用 `pi-agent-java-0.1.0`。旧会话只可在匹配的底座继续。内存中未迁移的对话不能靠 ID 恢复。已有 [执行记录](../docs/changes/2026-12-16-runtime-storage.md) 列出持久化范围、配置、迁移与回退。

### 工作空间上下文压缩开关

开关仅管理 `execution` 模式下启用运行库的会话。可信平台使用控制面令牌调用 `GET` 或 `PUT /internal/isolated/api/v1/hooks/context-compaction`。网关从 `X-Studio-Owner` 的租户和工作空间确定范围，同一空间的授权管理者共享设置和记录。首次读取为开启、版本 0。保存时提交 `enabled` 和当前 `revision`，版本冲突应重新读取。

每轮受理前读取一次开关，已开始的运行保持原设置。关闭后暂停三种底座的新摘要请求，保留已提交的原生检查点及会话原有阈值。再次开启时沿用原配置。每次实际请求摘要时创建一条记录，管理接口仅返回最近 50 条的标识、底座、时间和状态。记录随所属运行提交终态，只有运行成功且新检查点已提交才显示成功。

在独立的 MySQL 8 空库使用完整 [schema.sql](src/main/resources/db/runtime/schema.sql) 建立七张表。会话检查点密文只保存在 `runtime_checkpoint`。压缩策略表 `runtime_compaction_policy` 和触发记录表 `runtime_compaction_record` 均为必需，运行账号对两表需有 `SELECT` 和 `INSERT` 权限，对策略表另需 `UPDATE`。只有成功查询策略表且工作空间尚无记录时才采用初始设置。缺表、权限或连接异常会阻止新运行。

### 验证 Pi 原生多智能体协作

从仓库根目录运行下面一条命令。需准备 Python 3、JDK 17 及以上和带 npm 的 Node.js 24.18.0 至 24.x。Windows 可用 `py -3` 调用脚本。

```sh
python3 studio-agent-java/tests/check_pi_native.py
```

[验证脚本](tests/check_pi_native.py)按锁文件在临时目录安装 Pi SDK，保留运行中的 `pi-native/node_modules`。它为 Maven Wrapper 单独设置 `STUDIO_TEST_PI_NODE` 和 `STUDIO_TEST_PI_SDK_DIR`，使用本地模型和存储夹具验证 SDK 启动、主智能体规划、子任务和工具结果交接、会话恢复。任一测试失败、跳过、报告缺失或为空都会使命令失败。首次运行需要访问 npm 与 Maven 仓库。

仅运行 `npm test` 覆盖 Pi 进程自身。普通 Maven 构建允许未安装 Pi 的开发环境跳过相关测试。下面的 `STUDIO_PI_NODE` 和 `STUDIO_PI_SDK_DIR` 只用于运行网关。

### 启动时选择底座

[网关 application.yaml](src/main/resources/runtime/application.yaml) 声明默认底座与允许并存的底座集合。可通过外部配置、环境变量或启动参数覆盖。

```sh
# 1. 在 project/ 根目录构建并打包运行依赖
./mvnw "-Dmaven.repo.local=$PWD/.local/runtime-maven" -pl studio-agent-java -am package

# 准备隔离运行库和只读私密配置文件，详见运行与验证记录。Pi 需要 Node 24.18。
npm --prefix studio-agent-java/pi-native ci --ignore-scripts --omit=dev --no-audit --no-fund
export STUDIO_PI_NODE="$(command -v node)" STUDIO_PI_SDK_DIR="$PWD/studio-agent-java/pi-native"
export STUDIO_RUNTIME_STORAGE_FILE="$PWD/.local/v2-runtime/runtime-storage.json"
export STUDIO_RUNTIME_REDIS_FILE="$PWD/.local/v2-runtime/redis-runtime.json"

# 2. 三底座同时并存启动，默认使用 AgentScope（可在前端动态切换）
./studio-agent-java/bin/start-runtime.sh --runtime agentscope --enabled-runtimes agentscope,pi,google-adk

# 3. 启动时直接将默认底座切换为 Pi
STUDIO_AGENT_RUNTIME=pi ./studio-agent-java/bin/start-runtime.sh

# 4. 启动时直接将默认底座切换为 Google ADK
./studio-agent-java/bin/start-runtime.sh --runtime google-adk --port 18108
```

也可通过 Docker 目标 `runtime` 构建并启动：

```sh
docker build -f studio-agent-java/Dockerfile --target runtime -t studio-agent-runtime:0.1.0 .
```

### 多运行时网关的访问边界

多底座网关默认监听 `127.0.0.1:18108`，对外暴露与 `studio-platform-java` 兼容的控制面/数据面 HTTP 与 SSE 协议，并新增底座管理接口：

- `GET /api/v1/runtimes`：只返回底座公开信息和状态。隐藏私有网关地址和绑定明细，兼容字段 `bindings` 固定为空对象。
- `PUT /api/v1/runtimes/active`：切换新会话的默认执行底座（`{"runtimeId": "agentscope" | "pi" | "google-adk"}`）。
- `PUT /api/v1/runtimes/bindings/{agentId}` / `DELETE /api/v1/runtimes/bindings/{agentId}`：为指定 Agent 绑定或解除专属执行底座。

仅允许浏览器读取能力目录和基础健康状态。前端 `/agent-runtime` 路由不得注入任何服务端令牌。切换底座和修改绑定需由完成操作权限检查的可信平台服务发起。已创建会话保持原底座。未接入受信平台代理的页面不能直接执行切换操作。

生产或非回环监听须同时配置以下两个私密值，均为 32 至 4096 个可见 ASCII 字符。开发回环两项都缺失时仅开放 `GET /healthz` 和 `GET /api/v1/runtimes`。不得与上游网关、数据面或模型代理复用同一密钥。

- `STUDIO_AGENT_RUNTIME_TOKEN` 对应平台连接该网关时集成配置中的 token。平台通过 Bearer 头访问控制接口。Agent、工作区、对话和会话事件接口同时校验 tenant 和 namespace。工作区发布后以作用域、版本和摘要固定内容。定义接口供平台核对模型和工具绑定，不开放浏览器访问。
- `STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN` 对应平台连接该网关时集成配置中的 internalToken。仅用于 `/api/sessions/{runtimeSessionId}/events` 的读取和中断，通过 `X-Builder-Internal-Token` 认证，`X-Builder-Internal-User` 必须等于该会话的 `namespace:<tenant>:<namespace>`。
- 调用官方服务时单独使用 `STUDIO_AGENT_AGENTSCOPE_TOKEN` 和 `BUILDER_INTERNAL_TOKEN`。不会将平台入站令牌转发到上游。生产应在可信网络内通过 TLS 代理接入，禁止向公网暴露内部控制面。仅在平台选择该多运行时网关时更新集成 URL 和令牌；平台直连官方服务的配置保持不变。

## 开源项目与致谢

本模块集成并借鉴了以下优秀开源项目，在此标注来源、用途及许可证并致谢：

| 开源项目 | 仓库链接 | 版本 | 许可证 | 引入 / 借鉴内容 |
|---|---|---|---|---|
| **JTokkit** | https://github.com/knuddelsgmbh/jtokkit | `1.1.0` | MIT | 使用 o200k_base 在本地检查成员的文本输入长度。 |
| **AgentScope Java** | https://github.com/agentscope-ai/agentscope-java | `v2.0.5` | Apache-2.0 | 官方完整 AgentScope Service 控制面/数据面/调度器/网关及 `ModelProvider`/`MiddlewareBase` SPI 扩展体系 |
| **Google Agent Development Kit (ADK) for Java** | https://github.com/google/adk-java | `1.16.0` | Apache-2.0 | 通过 Maven 官方依赖 `com.google.adk:google-adk:1.16.0` 直接集成 `LlmAgent`、`InMemoryRunner`、`BaseLlm`、`BaseTool`、`RunConfig` 与事件流运行引擎 |
| **pi-mono**（Mario Zechner） | https://github.com/badlogic/pi-mono | — | MIT | 借鉴 `pi-agent-core` 极简多轮 Agent Loop、Steering 队列、`beforeToolCall`/`afterToolCall` 工具生命周期钩子与可分支树状 JSONL 会话设计 |
| **pi-mono-java** | https://github.com/MarcelLeon/pi-mono-java | — | MIT | 参考其在 Java 生态下落地 `pi-mono` 核心抽象（`pi-core` / `pi-session` / 工具权限边界）的模块化工程思路 |

### Pi 与 Google ADK 的 MCP 消费身份

STUDIO_TRUSTED_MCP_ORIGIN 指向唯一受信的 Studio MCP 网关，默认 http://127.0.0.1:18105。非回环目标必须使用 HTTPS，生产需显式核对与平台签发地址一致。仅消费 /mcp/{资源ID}/{固定修订} 以及该版本对应的 Authorization Bearer。模型只能看到发现成功且在已授权清单中的工具。发现失败、重名工具、内置 Skill 工具名冲突、错误回包或回显消费凭据时拒绝使用。第三方 MCP 的真实上游凭据只保存在 MCP 网关授权域。

### 旧版 Pi 分支历史的 MySQL 切换

默认 `STUDIO_SESSION_SANDBOX_MODE=execution` 使用[执行网关存储](src/main/resources/db/runtime/schema.sql)保存会话和检查点。启用原生 Pi 无需另建 Pi 专用数据库，也无需执行以下迁移。`required` 模式同样不加载旧版 Pi 分支库。模式选择见 [AgentRuntimeMain](src/main/java/io/agentstudio/agent/runtime/gateway/AgentRuntimeMain.java)。

以下步骤仅适用于 `STUDIO_SESSION_SANDBOX_MODE=off` 且启用 Pi 的旧版网关，迁移范围仅含 Agent Studio 自管的 Pi 会话树。AgentScope 私有表和模型固定配置保持原样。旧网关的在线会话注册表仍驻留内存，迁移历史不代表可恢复运行中的模型调用。

1. 暂停新会话并排空，备份只读 JSONL 目录和目标库。每个历史文件须由运维提供归属确认，在备份目录写入 owners.tsv，逐行用制表符分隔 sessionId、tenant、namespace、agentId，省略表头。不得根据文件名猜测身份。未知归属、重复或清单遗漏时禁止迁移。
2. 使用同一 MySQL 8.0 实例中的独立空逻辑库，手工执行 src/main/resources/db/pi-v1.sql，授予专用非 root 账号。通过私有配置设置 STUDIO_PI_JDBC_URL（如 `jdbc:mysql://host:3306/studio_pi_test?sslMode=VERIFY_IDENTITY`）、STUDIO_PI_JDBC_USER、STUDIO_PI_JDBC_PASSWORD 和唯一 STUDIO_PI_NODE_ID（1–1023）。
3. 在 target 下执行 `java -cp 'studio-agent-java-0.1.0.jar:runtime-libs/*' io.agentstudio.agent.runtime.pi.PiMigration inspect /backup/pi`，复核统计和 SHA-256。首次空目录也须执行审查。维护窗口内用相同命令改为 `apply /backup/pi SHA256`，无历史首次部署才使用 apply-empty。每棵树按父子顺序回读，参数按类型和值校验，核验完成方能切换。若提交结果未知，先核实迁移标记，不重跑。
4. 配置 STUDIO_PI_STORAGE_BACKEND=mysql 和 STUDIO_PI_MIGRATION_SHA256，使用已批准的摘要启动。停用数据库前停止写入并对账。尚无新增记录时可以使用旧模式和原备份，已有新增后须先导出并校验增量，禁止直接切回或删除数据库。

旧版 `off` 模式在 `STUDIO_ENV=production` 启用 Pi 时，必须显式设置 `STUDIO_PI_STORAGE_BACKEND=mysql`、完整连接属性和已审核的迁移摘要。连接 URL 只允许指定目标库和校验证书选项，不接受账号密码。开发和测试环境未配置数据库时可保留文件模式。

### 模型密钥的使用范围

AgentScope 数据面、Pi 和 Google ADK 的 `platform-version` 均沿用平台凭据代理与配置摘要校验。历史环境引用需要改为运维审批的别名。以 `credentialRef=EXAMPLE` 为例，将模型完整基地址同时加入 `STUDIO_MODEL_ALLOWED_ENDPOINTS` 和 `STUDIO_MODEL_APPROVED_EXAMPLE_ENDPOINT`，使用独立私密变量 `STUDIO_MODEL_UPSTREAM_EXAMPLE` 注入单一密钥。每个别名只绑定一个完整目标，非回环地址必须使用 HTTPS；禁用从任意同名系统变量取值。开发、测试环境保留 `CONTROLLED_MODEL_KEY` 供已列入清单的 `http://127.0.0.1:18107/v1` 合成测试端点使用。生产环境不启用该兼容入口。切换前更新数据面与运行网关，禁止将密钥写入配置示例、Pin 文件和启动参数。


## 托管会话输入事件回执

在 0008 后应用 `patches/0009-managed-chat-input-receipt.patch` 并重建 aistiod。官方托管会话的用户消息写入成功后，控制面将本次数据面响应中的 inputEventSeq 和可用的 inputEventId 返回前端。只有同一会话内的单个有效输入事件可作为回执。无法解析时保留原接收语义，不重新派发。工作台按 [运行回执约定](../studio-contracts/docs/agent-builder.md) 匹配提交和运行。此补丁不改变工具权限、应用发布、引擎选择或任务调度。

### 首页创建助手的记忆策略

按 [组件锁文件](components.lock.json) 顺序继续应用 [0010](patches/0010-builder-no-memory-hooks.patch)，重建 `service-dataplane`。平台使用独立的创建助手定义保存提案和草稿。数据面只在模型为平台固定引用且定义中包含指定标记时关闭自动记忆提取，避免提案结束后额外请求一次模型。普通 Agent 仍按各自配置使用记忆。验证步骤见[首页创建与团队委派](../docs/changes/2026-12-14-agent-tool-confirmation.md)。

执行网关启动时读入非敏感的会话绑定缓存配置，修改后重启网关。`STUDIO_RUNTIME_BINDING_CACHE_SIZE` 默认 512，范围 0–100000，设 0 关闭缓存。`STUDIO_RUNTIME_BINDING_CACHE_SECONDS` 默认 60，范围 1–3600 秒。缓存命中仍要求数据库会话锁、归属、版本和密文摘要匹配。过期后按原绑定重新校验。
