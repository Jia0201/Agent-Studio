# Agent Studio 官方执行集成

本工程是官方 AgentScope Java 2.0.4 / 完整 AgentScope Service 的适配扩展，不是另一套 ReAct 服务。官方源码、组件与补丁版本见 `components.lock.json`；控制面、数据面、队列、会话和运行事件仍由完整 Service 管理。

## 当前资源绑定

1. Java 平台保存 Agent 配置时，冻结每个模型的 deployment、provider、credential 版本。客户端请求幂等回执先检查，再解析依赖，重试不会切换版本。
2. 平台产生带 SHA-256 指纹的模型配置文件；文件只包含配置与固定凭据引用，没有模型 API Key。`PinnedModelProvider` 通过官方 `ModelProvider` SPI 加载它。
3. SPI 用独立内部服务身份调用平台 `/internal/agent-models/{fingerprint}`。平台校验既存指纹、租户/空间/用户归属、固定版本及当前撤销状态后返回凭据；浏览器登录态不能调用该接口。
4. 指令型 Skills 通过官方 Workspace API 写入 `skills/{name}/SKILL.md`，发布不可变 Workspace revision 后绑定官方 Agent。仅在创建请求中增加 `definitionFiles` 不会生效，因此平台实际完成 Workspace 文件写入和发布。
5. MCP 通过独立 Java 网关授予的绑定级消费身份调用。上游端点与只读工具必须经过网关服务端审批；管理员凭据不下发给 Agent。运行定义固定资源版本与工具目录，不能绕过网关直连上游。

模型创建、ReAct、Skill 加载、工具调用和状态均由官方框架执行。只有配置了 Skills 时，才为官方 `load_skill_through_path` 增加读取权限；它按本次运行过滤后的 SkillCatalog 查找框架实际公布的 `skill-id`（来源后缀由官方仓库合并顺序确定，不能只按名称推测），本工程只发布 SKILL.md 正文，不提供宿主路径或脚本。未授权的宿主 Shell、文件工具、动态团队及 Skill 修改工具保持关闭。

## 网络与超时

`PinnedModelTransport` 使用官方 `OkHttpTransport` 扩展点。公开 HTTPS 模型地址先解析并检查全部 IP，再把该地址集合固定到实际 OkHttp DNS 回调，防止检查后再次解析导致 DNS 重绑定。连接不使用代理，不跟随重定向，不做连接失败自动重试。隔离测试 HTTP/私网端点必须精确出现在运行环境批准列表中。

`requestTimeoutMs` 限制单次模型 HTTP 调用，上限为 600 秒（10 分钟 / 600000ms）。解析旧部署 `endpointConfig.chat.timeoutMs` 和编译静态资源时，所有大于等于 1000ms 的值均接受；超过 600000ms 的旧配置（包括 `Long.MAX_VALUE`）自动收敛到 600000ms，再取 Agent `limits.timeoutMs` 的较小值，继续编译且不报 422。原部署记录不改写；只有小于 1000ms 的值仍返回 422 `INVALID_MODEL_REQUEST_TIMEOUT`。Agent `limits.timeoutMs` 与固定团队 `timeoutMs` 最多可保存 600000ms。官方 `GenerateOptions.ExecutionConfig` 设为最多一次尝试。它**不是整次 Agent 运行的总超时**。多个推理轮次和工具调用仍可能使总运行时间超过单次调用限制，不能把此项当作总 Run 预算已实现。

## 构建与运行

要求：JDK 17 及以上、Maven 3.9.11、Python 3、Git。首次构建需要访问 Maven Central 和 GitHub。以下命令均在本仓库根目录执行，不启动任何服务：

```sh
mkdir -p .local
git clone --no-checkout https://github.com/agentscope-ai/agentscope-java.git .local/model-upstream
git -C .local/model-upstream checkout --detach 0b6743b263ba8e39eb417e35048026f1e0196548
python3 studio-agent-java/build_model_extensions.py \
  --upstream .local/model-upstream --output .local/model-extensions
mvn -Dmaven.repo.local="$PWD/.local/maven-repository" -f studio-agent-java/pom.xml test package
```

`--output` 必须为不存在的工作区内目录；重建时另选目录。脚本验证官方 commit 和补丁 SHA-256，仅在副本重放模型补丁 `0009`、`0010`。默认使用 PATH 中的 Maven、联网解析公开依赖，并安装到工作区私有 `.local/maven-repository`；可显式传入 `--maven`、`--repository`、`--settings`，缓存完整后才使用 `--offline`。后续 Maven 命令必须使用同一 `maven.repo.local`。不依赖机器上原有 `2.0.4-studio.2`。

修补扩展的坐标为 `io.agentstudio.patched:agentscope-extensions-model-{anthropic,openai-official}:2.0.4-studio.2`，与官方 `io.agentscope` 隔离。Java 包名仍与官方扩展相同，运行 classpath 不可同时加载同名官方扩展；需要加载候选时，应单独核对 Service 原有依赖及候选 bundle。禁止将旧 `io.agentscope:*:2.0.4-studio.2` 当作官方制品发布。

`mvn test` 自动运行 `ModelBundleSmokeTest`，调用 `ModelBundleSmoke`，用临时回环 HTTP fixture 验证三种协议的官方 ReAct 执行；单独入口为 `mvn -Dmaven.repo.local="$PWD/.local/maven-repository" -f studio-agent-java/pom.xml -Dtest=ModelBundleSmokeTest test`。这验证 Maven 测试 classpath，正式 Service 的 PropertiesLauncher 加载仍需独立验收。

复核本批契约、平台保存/编译反例和启动开关（仓库根目录；Node >=22.12；使用同一 Maven 仓库）：

```sh
python3 studio-contracts/generate_model_parameter_keys.py --check
python3 -m unittest discover -s studio-deploy/tests -p 'test_model*.py'
npm --prefix studio-contracts ci --ignore-scripts
npm --prefix studio-contracts test
mvn -Dmaven.repo.local="$PWD/.local/maven-repository" -f studio-contracts/pom.xml install
mvn -Dmaven.repo.local="$PWD/.local/maven-repository" -f studio-platform-java/pom.xml \
  '-Dtest=AgentModelParameterSaveTest,AgentModelParametersTest,ModelRequestTimeoutTest,ExecutionResourcesTest#eachRetainedAgentProtocolAndFullUrlRemainInTheirOwnFixedModelPin' test
mvn -Dmaven.repo.local="$PWD/.local/maven-repository" -f studio-agent-java/pom.xml test
```

完整 Agent HTTP 测试及 `ModelBundleSmokeTest` 需要允许临时回环端口；不需要启动共享服务或真实厂商凭据。

产物为 `studio-agent-java/target/studio-agent-java-0.1.0.jar`。`local_stack.py` 默认只保留原 OpenAI 扩展；读取候选描述文件并加载 Responses/Anthropic 整包必须显式传入 `--enable-candidate-model-extensions`，仅更新 JAR 或描述文件不会启用。授权加载前应核对 `target/extensions` 与构建 manifest；本次修复不执行启动或加载操作。

运行环境需提供：

- `STUDIO_MODEL_PIN_DIRECTORY`：平台产生的私有模型配置目录。
- `STUDIO_MODEL_ALLOWED_ENDPOINTS`：逗号分隔的精确隔离测试端点。
- `STUDIO_PLATFORM_RESOURCE_URL`：回环地址上的 Java 平台。
- `STUDIO_PLATFORM_RESOURCE_TOKEN`：独立内部服务令牌；不写入仓库或日志。

关闭新数据面及新网页入口即可停用新链路，不删除旧工程、旧会话或旧数据库记录。旧 Python 状态不能作为 Java 检查点加载。

## 已验证与限制

定向单测验证了配置指纹、参数零值、内部凭据接口鉴权、固定 DNS、私网拒绝以及禁用重定向/自动重试。受控整链及浏览器结果以本轮 `studio-deploy` 验证报告为准；这些测试不代表 Live 厂商联调或公网部署成功。

当前源码已增加 OpenAI Chat、OpenAI Responses、Anthropic 及精确 full-url 适配，保留旧 Python 的协议参数子集；参数边界及共享正反例见 [模型参数契约](../studio-contracts/fixtures/agent-model-parameters.json)，本地构建和测试入口见上文。

Agent 定义仅含模型资源引用，因此通用 schema 保留兼容 Chat 的 `thinking: {type: "enabled"}`；平台保存时解析 adapter，应用 schema 内相应 `*Parameters` 子定义，并额外比较 Anthropic 的预算与 `max_tokens`。启用 Anthropic thinking 必须带正整数预算且小于输出预算，并禁止同时设置 `temperature` / `top_p`；Responses 仅接受 fixture 声明的推理强度，不接受 `max`。

共享服务尚未加载本批候选，不能据源码认定在线能力已更新。固定主从团队已增加受控装配，详见下节；其他拓扑、自定义上下文压缩、完整记忆资源接入和单 Agent 整次运行总预算/超时尚未完整承接。指令型 Skill 的加载不代表代码型 Skill 沙箱已完成；默认框架策略也不等同旧平台的全部自定义策略。

Responses 和 Anthropic 继续使用官方模型扩展；锁定的厂商 SDK 仅负责模型协议通信。`build_model_extensions.py` 在全新隔离目录重放 `0009`、`0010`，生成 `2.0.4-studio.2` 扩展，包含客户端注入、缺失用量标识及流终止事件校验。它不修改共享上游，也不替换官方 ReAct。构建顺序与测试入口见上文，依赖及补丁版本见 `components.lock.json`；不得直接把扩展模型补丁当作 Service 数据面补丁应用。

## 模型观测适配

`ModelEvidenceMiddleware` 通过官方 `MiddlewareBase.onModelCall` 观察现有执行流。补丁 `0004-model-evidence.patch` 将它的脱敏数据附加到官方持久化模型 span 事件：请求为 SDK 规范化 messages/tools/显式参数，响应来自实际模型块增量，不是原始 HTTP 报文。事件保留真实 reply ID，并由官方运行管理器关联真实 run ID，仍使用原有 epoch 写入检查。每次调用的请求、响应分别限制为 65536 字符；超出明确标记 truncated。模型报错或取消没有正常 end 时，不伪造完整响应。只有官方数据面重新构建并加载插件后，此采集才会生效，历史日志不会被补造。

## 固定主从团队（默认关闭）

补丁 `0005-fixed-supervisor-teams.patch` 在官方完整 Service 的数据面装配固定团队，仍由官方 `SubagentsMiddleware`、`DefaultAgentManager`、`AgentSpawnTool` 和 ReAct 执行。平台编译 `studio/fixed-team.json`，文件进入官方不可变 Workspace/Agent definition；其中每个成员独立固定模型参数、指令 Skills 和 MCP 绑定。只支持主成员按需选择配置白名单内的叶子成员，未选成员不会执行；顺序/固定并行模板、多层委派明确拒绝。固定注册表不加载 `general-purpose` 或工作目录动态子 Agent。

平台默认拒绝多成员运行，返回 `FIXED_TEAM_RUNTIME_NOT_ENABLED`。仅在官方数据面已应用并重新构建全部补丁、确认实际加载新 JAR 后，才可为 Java 平台设置 `STUDIO_FIXED_TEAM_ENABLED=true`。此轮未重启共享数据面，远程未知结果运行未重放，开关仍关闭。关闭此开关阻止新的多成员配置准备；停用已有新团队消费入口仍需停止派发并等待官方在途运行终态，不可只把开关当作取消操作。

成员委派强制使用官方同步路径，不允许模型转后台或超时提升后台任务。父子模型/工具调用共用配置的绝对 deadline，超时作用于实际 publisher，不把公开事件流断开当作执行停止；CP 准备、排队及外部副作用撤销不属于该保障。主轮结束会关闭本轮创建的子成员/MCP 客户端，保留官方持久状态和证据。

真实成员边界持久为 `span.agent.start/end`，保留实际 `reply_id`、成员、子会话、source 和事件时间。重复委派使用不同官方子会话；文本缓冲按 source 隔离。子结果/推理存为 `agent.child_message/thinking`，根结果仍为 `agent.message`，公开聊天不混入子成员最终输出。当前没有采集根工具调用 ID 与子调用的直接关联字段，不补造该字段。

验证以 `verification/fixed-team-build-20261101.json` 为准。受控测试使用进程内确定性模型和本机临时 HTTP MCP，覆盖实际官方主 Agent → 指定子 Agent → 指令 Skill 加载 → HTTP 只读工具 → 根最终结果；不代表远程正式 Service、Live 厂商或浏览器多成员验收通过。

## 固定 Skill 包参考文件（0006，尚未加载到共享服务）

按 `components.lock.json` 依次应用 `0001` 至 `0005` 后，再应用 `patches/0006-fixed-skill-resources.patch`。补丁将固定子成员的 Skill 仓库改为只读内存快照：保留该成员已发布包内的参考文件和示例，禁止写入，不带 `originDir`，不允许宿主文件回退。继续使用官方 `SkillLoadTool` 和原有成员白名单、权限及执行循环，不新增 Shell 或脚本执行权限。根 Agent 的官方 `DefinitionStoreSkillRepository` 已支持同类资源读取。

二进制文件以 `base64:` 文本保留并返回，不能据此认定模型已支持图片、文档解析或代码执行。CP 发布会过滤的保留目录和路径必须在平台保存运行配置前明确拒绝，不能无声丢弃。

官方默认 WebClient 缓冲不足以接收合法 1 MiB 二进制文件编码后的配置。补丁只把内部 session resolve 响应缓冲设为 16 MiB，超过时明确返回 502；其他官方客户端路径保持默认。平台另执行聚合 `definitionFiles` 序列化后 8 MiB 总预算，单文件解码后 1 MiB、单 Skill 包解码后 2 MiB 限制不变。默认 JDBC DefinitionStore 使用 PostgreSQL TEXT；CP 的独立 KV HTTP 1 MiB 限额不是此默认存储路径。

`verification/skill-package-build-20261102.json` 记录实际命令、退出码、时间、补丁及隔离 JAR 哈希。隔离官方 reactor 的 **10 项测试通过并成功打包**：其中 2 项官方加载工具测试、2 项固定仓库测试、3 项实际主从/MCP及 deadline 回归、3 项真实本机 HTTP 配置大小测试。新链路实际经过子成员加载主指令、参考文件和二进制示例，再调用只读 MCP；未选成员没有执行。补丁已在临时目录实际重放，与构建源 7 个文件逐一比对一致。初次依赖解析、受控 fixture 和旧缓冲基线断言失败日志同样保留。

本轮只构建 `.local/verification/skill-package-20261102/upstream` 的隔离副本，未改共享上游源码、未替换运行制品、未重启服务。**共享 DP 尚未加载 0006，默认团队开关不变；不能把隔离测试通过当作已上线支持完整包。** 平台参考文件能力只有在确认实际数据面已加载对应补丁后才能启用。未验证远程完整 Service、Live 厂商及浏览器验收。停用新能力时停止新增相应配置派发，保留在途固定版本及历史数据；不要重放未知结果运行。

## 固定只读记忆（0007，尚未加载到共享服务）

在 `0001`—`0006` 后应用 `patches/0007-fixed-readonly-memory.patch`。单 Agent 定义可携带 `studio/fixed-memory.json`（`studio-fixed-memory/1`）：1—8 个明确文档，每项固定 `ms_*` storeId、`seed.txt`、整数 `headVersion: 1` 和 UTF-8 正文 SHA-256。必须与官方快照 `defaultMemoryStoreIds` 和实际授权 memory mounts 完全一致。重复、额外 mount、路径越界及同时声明固定团队均拒绝；没有该清单的旧官方定义保留原行为。

`HarnessAgentBuildService` 在该受控分支将官方 `MemoryDocumentStore` 包装为固定只读视图，再复用官方 `MemoryStoreFilesystem` 与 `ManagedMemoryTools`。权限只应放行 **`memory_store_list`、`memory_store_read`**。每次读或列举都通过官方 session-scoped CP 客户端重新检查文档 store/path/version/hash；任何漂移立即失败，不把变化正文交给模型。列举只访问已固定文档，不扫描其余文档。`put/delete` 始终拒绝，官方写入/编辑工具也被只读 mount 拒绝，不开启 Shell、宿主文件工具或追加写。

这不是旧版本正文恢复：上游文档变成 v2 后，即使旧配置固定 v1，也会拒绝读取，直到平台另行发布明确的新配置；本轮采用不可变初始投影，不能把 v2 或运行中变化静默当作 v1。

实际受控验证见 `verification/fixed-memory-build-20261102.json` 及同目录完整日志。隔离官方 reactor **8 项通过并打包成功**（6 项新固定记忆测试、2 项官方只读访问回归）。测试包含同一批跨语言合同正反例、真实官方 ReAct 调用 `memory_store_read`、真实 Toolkit 对漂移文档返回错误而不泄露正文、白名单/多成员/写入拒绝。无独立记忆循环或平台数据库读取。补丁在临时目录重放后，5 个文件与构建源逐字节相同。

产物仅在 `.local/verification/fixed-memory-20261102/upstream`；未修改共享上游、0006 已验证产物或运行 JAR，未重启任何服务。**平台固定记忆能力开关保持默认关闭，只有实际加载 0007 后才可启用。** 本轮不代表远程 CP 存取、真实厂商或浏览器记忆链路验收通过；追加写、自动记忆管理、多成员记忆权限均未开放。

## Debug 真实 Attempt 关联（0008，尚未加载到共享服务）

在 `0001`—`0007` 后应用 `patches/0008-run-attempt-correlation.patch`。只对官方 `session.run_started` 增加诊断字段：`attempt_id`、`turn_id`、`dispatch_generation`、`agent_task_id`。它们来自本轮获得租约时捕获的不可变 `ManagedExecutionScope`，不会重新解析当前会话，也不会采用其他重试的 Attempt。原 `run_id` 和官方 fencing、持久化、CP 镜像路径不变，不新增运行状态机。

只有实际已知字段才输出；非 managed 执行没有 scope 时仅保留 `run_id`。缺失的生成代数默认值 0、空标识和解析产生的字符串 `null` 不当作采集证据。事件不包含整个 taskContext、租户或凭据，历史事件不会被补写。这些关联字段用于管理端 Debug；公开访客/H5仍应只获得安全状态和根输出。

`verification/debug-correlation-build-20261102.json` 记录隔离构建命令、退出码、完成时间、源码补丁和 JAR 哈希。**25 项定向测试通过并成功打包**：4 项新关联测试通过实际 `SessionTurnRunner`/`AgentRun` 及可控构建等待验证持久化，另含 7 项准入、1 项状态 fencing、12 项事件映射、1 项 CP scope 回归。初次测试夹具因 Mockito 重载歧义编译失败，修正为明确字符串参数后通过，失败日志保留。

未更改 0007 或共享上游源码/运行产物，未重启服务。新包仅在 `.local/verification/debug-correlation-20261102/upstream`；当前共享服务不能据此认定已有这些字段。独立 Debug 的定位/投影接口及前端接线另行验收，不将本轮构建称为远程或浏览器验证通过。
