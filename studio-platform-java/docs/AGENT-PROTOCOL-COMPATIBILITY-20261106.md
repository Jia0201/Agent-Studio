# Agent 原生模型协议兼容：受控验收收尾

本批基于 `studio-v2` 的 `d58b8b27731f490b4feed3faca6bcf8fc19d7737` 工作区继续实现，尚未提交、推送或加载到共享服务。归档日期为 2026-11-06；批次目录中的 `20261104` 是既有批次标识，日志保留实际执行时间。

## 代码与旧行为对应

| 旧工程行为 | 本批实现 | 验收边界 |
|---|---|---|
| Python `factory.model_spec` 支持 Chat、Responses、Anthropic | `ExecutionResources` 固定 adapter，`PinnedModelProvider` 创建官方 Java 模型扩展 | 受控模型协议、官方 ReAct 和本机只读工具测试通过；未做 Live 联调 |
| Python 向固定 `request_url` 发请求 | 冻结 `requestUrl`；DNS 固定、精确许可、拒绝重定向与代理 | full-url 测试通过，不新增任意地址权限 |
| 各协议有自己的参数子集 | `AgentModelParameters` 在运行编译时校验；协议 transport 映射冻结参数 | 零值和 false 保留，模型参数不能注入 tools 或凭据 |
| Responses 的 `max_tokens`、`reasoning_effort` 映射 | 映射为 `max_output_tokens`、`reasoning.effort`；保持 `store:false` | 按旧子集接受，其他参数明确拒绝 |
| Anthropic 必须有正整数输出上限 | 保存可编辑配置，运行编译要求有效 `max_tokens` | 草稿有效性不冒充可运行性 |
| 旧工作台按参数方言映射思考选项 | `LegacyDefinitions` 保留 qwen 的 `enable_thinking` 及 deepseek/mimo/kimi 的 `thinking.type`；限制 reasoning 方言 | 新增 3 个实际数据库映射用例，覆盖正反方言及往返保存 |
| 请求不能因结果未知透明重放 | SDK 和官方执行选项均设单次尝试，取消与超时传递到底层 HTTP | 500、提交断开、取消、超时均有受控用例；不重放旧 UNKNOWN |

参考旧源码：`studio/apps/agent-runtime/src/ai_studio_agent_runtime/factory.py`；工作台参数方言的旧序列化实现保留在 `studio/`，本批没有启动该工程。模型操场与 Agent 原生执行仍是不同入口。

AgentScope 继续承担 ReAct、上下文和已注册工具执行；厂商 SDK 是官方模型扩展的通信依赖。`SingleAttemptModel` 只固定重试/超时和采集实际返回元数据，不增加执行循环或运行状态机。平台继续管理固定配置，官方完整 Service 管理真实运行。

## 依赖与补丁

官方源码锁定 `v2.0.4` / `0b6743b263ba8e39eb417e35048026f1e0196548`。OpenAI Java SDK `4.52.0`、Anthropic Java SDK `2.52.0` 来自同版官方依赖定义。额外的 12 个运行 JAR 由插件内的 `studio-model-capabilities.json` 明确列出，`local_stack.py` 仅在未来启动时读取，不扫描并加载未声明 JAR。

- `0001`—`0008`：已有 Service 补丁，保留原验收与未加载说明。
- `0009`：官方 Anthropic 扩展的受信客户端注入；解析错误显式传播、缺少 `message_stop` 报不完整流。
- `0010`：官方 Responses 扩展的客户端注入；缺失用量保持未知、缺少真实终止事件报不完整流。
- 后两项仅用于两个官方模型扩展，生成版本 `2.0.4-studio.2`。`build_model_extensions.py` 校验原提交、原文件与补丁指纹，隔离复制并构建，不修改共享上游。

SDK 的部分用量字段是数值原始类型，缺失时仍可能规范化为 0；响应元数据中的 `providerMetadata.usage.reported` / `not_collected` 标识实际采集情况，消费者不能把缺失值显示成实测 0。整体用量未提供时保持 null。Debug 请求仍是 SDK 规范化 messages/tools/显式参数，不是逐字节 HTTP 报文，也不代表所有协议字段都已在页面展示。

## 验收结果

| 独立检查 | 结果 | 证据 |
|---|---|---|
| 最终 Agent 插件及新扩展 | 20 项通过，打包成功 | `agent-qualified/surefire-reports`、`qualified-agent.log` |
| 最后参数修改后的平台候选 | 22 项通过，打包退出 0 | `platform-final/surefire-reports`、`platform-build-command.json` |
| 官方 PropertiesLauncher + 新 studio.2 包 | 退出 0；Chat、Responses、Anthropic 各请求 1 次，各得到 1 个 ModelCallEnd | `qualified-bundle-smoke-command.json`、日志 |
| Java / Node 合同 | Java 1 个方法与 Node 2 个测试通过；共用同一批 7 个参数正反例 | 两份 contracts 日志；不重复累计样例数量 |
| 声明式依赖解析 | 5 项通过 | `bundle-resolver-tests.log` |
| 平台包内合同 | 36 个 Schema 与当前源码逐项同指纹 | `artifact-inventory.json` |

以上分别计数，不合并旧 51/125、旧扩展 18 项等历史批次。Agent 的已有 20 项证据复用经过源码逐文件比较，没有重复下载依赖或重跑整套旧工程。其原 Maven 日志明确 `BUILD SUCCESS`，单独进程退出回执未保留；归档将该字段记为 null，不补造退出码。新平台构建与新加载测试有独立的命令、起止时间和退出 0 回执。

所有新检查仅使用冻结源码、随机 H2 内存库和临时回环端口。官方加载器测试将 `loader.main` 指向 `ModelBundleSmoke`，复用既有官方 DP 中的核心类，执行后退出；没有启动 Spring、CP、数据库或新的持久 Java 实例。日志末尾的 JVM shutdown hook 属于该临时测试进程，不是关闭共享服务。

## 历史失败如实保留

`history/truncation-before-fix.log` 的 Anthropic 断流用例复现了“预期异常但未抛出”。同一旧记录中 Responses 失败为“预期请求 1 次、实际 0 次”，原因没有独立定位，不能归为 Anthropic 同因。新 studio.2 的两条独立用例均验证实际请求 1 次且抛出异常，见最终 XML。

其余历史包括客户端地址判断、SDK 可选用量字段、受控工具流缺少参数 delta，以及依赖下载中断、DNS、首次同路径 POM 安装失败。原日志保留，不把中间失败覆盖成全程成功。编译中的 Anthropic 弃用提示和平台 shade 重复 META-INF/module-info 警告也保留；本批不扩展成全依赖重构。

## 候选与当前共享服务

| 候选 | SHA-256 | 共享加载状态 |
|---|---|---|
| Agent 插件 | `fa574115892a13faa8d0825db675af5b7ab9e3a6f37dafc3697584ad73c262da` | 未加载；仅临时测试使用 |
| 最终 Java 平台 | `af9e93830f59c01c12408db243426d8551bc051667964dd2a9b50709a00e33a6` | 未加载 |
| Anthropic studio.2 扩展 | `1086266343f597ddf8e5ede1e204b1cbfcdfaa8414be6c7d8c7f13d6f9783e96` | 未加载；仅临时测试使用 |
| Responses studio.2 扩展 | `437391f16608ccb3357bdd1aba5691b024b2619763339ac0b673b02265db2295` | 未加载；仅临时测试使用 |

所有旧候选、锁定 SDK、其余依赖及加载器 JAR 的路径和完整指纹见本地制品清单 `output/local/2026-12-12/studio-deploy/evidence/agent-protocols-20261106/artifact-inventory.json`（相对仓库根目录，未入库）。旧平台 `d696a049…` 的 19 项只适用于最后参数修改前。本次候选采用上表新平台哈希。

本批没有检查进程清单或重新验证共享运行制品。此前记录的平台 `9a46a1df…`、MCP `d0c95e49…`、DP `e69ec002…` 仅为历史观察，不能凭本次候选或暂态测试断言共享服务已经更新。前端预览保持原状，本批不操作 Chrome 或内置浏览器。

## 可复现命令

以下只构建和测试；使用新的输出目录，不能覆盖已归档候选。依赖缓存已就绪时 Maven 使用 `-o`。第一次在新机器执行需按锁文件获取构建依赖。

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
export JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home
MVN="$PWD/.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn"
REPO="$PWD/.local/toolchains/mcp-java/repository"
SETTINGS="$PWD/.local/toolchains/mcp-java/settings.xml"

# 新隔离目录中编译两个模型扩展；不启动服务
python3 studio-agent-java/build_model_extensions.py \
  --upstream "$PWD/.local/upstream/agentscope-java-v2.0.4" \
  --output "$PWD/.local/verification/agent-protocol-recheck/extensions"

"$MVN" -o -s "$SETTINGS" -Dmaven.repo.local="$REPO" \
  -f studio-contracts/pom.xml \
  -Dstudio.build.directory="$PWD/.local/verification/agent-protocol-recheck/contracts" \
  -Dtest=AgentParameterContractTest install
(cd studio-contracts && node --test test/agent-definition.test.mjs)

"$MVN" -o -s "$SETTINGS" -Dmaven.repo.local="$REPO" \
  -f studio-agent-java/pom.xml \
  -Dstudio.build.directory="$PWD/.local/verification/agent-protocol-recheck/agent" package

"$MVN" -o -s "$SETTINGS" -Dmaven.repo.local="$REPO" \
  -f studio-platform-java/pom.xml \
  -Dstudio.build.directory="$PWD/.local/verification/agent-protocol-recheck/platform" \
  -Dtest=LegacyDefinitionParametersTest,ExecutionResourcesTest,RuntimeResourcesApiTest,AgentPublicationsTest,CompiledTeamDefinitionTest,AgentApplicationsApiTest,AgentModelParametersTest,ConfigurationApiTest package
python3 -m unittest discover -s studio-deploy/tests -p test_model_extensions.py
```

本次实际冻结目录、官方加载器完整 classpath、清空环境规则和执行回执都记录在本地验收汇总 `output/local/2026-12-12/studio-deploy/evidence/agent-protocols-20261106/verification-summary.json`（未入库），无需启动共享栈来复现短生命周期测试。正式加载仍须用户明确授权。在此之前无需停用或回退共享服务。若未来启用，应成套锁定插件和依赖，仅将后续运行交给新候选，保留历史制品和固定版本，不重放 UNKNOWN、不向 Java 恢复 Python 检查点。

未运行：新候选的完整官方 CP/DP 持久链路、Live 厂商、远程基础设施、Docker、浏览器视觉和本轮全平台测试。知识服务暂停，脚本沙箱、记忆共享和团队记忆权限边界保持待确认；本批没有新增这些能力。
