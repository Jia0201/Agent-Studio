# 三底座会话沙箱第一阶段

2026-12-14 · 目标为独立 Linux 隔离节点、Docker 和 gVisor。当前交付是可单独构建的离线验收程序。线上会话、共享预览、正式镜像和数据库均未切换。

## 为什么保留隔离节点

[AgentScope Java 2.0.5 的 Harness 沙箱](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/zh/docs/harness/sandbox.md)提供文件与命令执行、状态、快照、并发保护等组件。[Managed 环境](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/zh/service/environments.md)将模型执行留在 Dataplane。直接切换环境不能把三个底座的 Agent 进程、模型和 MCP 流量一起放入隔离边界。

沿用 [studio-sandbox 执行器](../../studio-sandbox/studio_sandbox/executor.py) 与 [runsc](https://gvisor.dev/docs/user_guide/quick_start/docker/)，由节点控制容器生命周期和准入。隔离节点以外的 Java 服务和容器均不需要 Docker Socket。保留脚本原有参数和授权门槛，脚本的文件描述符上限仍为 128。未引入第二套 Sandbox Service，未开放 Shell、远程调用、脚本发布或用户数据入口。

| 路径 | 本次代码实际覆盖 | 尚未覆盖 |
|---|---|---|
| AgentScope | 2.0.5 `HarnessAgent`、内存状态、关闭内置工具并核对模型可见工具为空 | Managed Service、固定团队、真实会话续接 |
| Pi | 现有 `PiRuntimeEngine`、事件和会话树 | 生产授权、流式调用、外部工具 |
| Google ADK | 已有 `GoogleAdkRuntimeEngine` 和 1.16.0 原生运行循环 | 生产凭据代理、外部工具、多副本恢复 |
| 隔离节点 | Linux 预检、审核镜像、受控启动、回包核验和精确清理 | 真实 runsc、主机故障后的回收、撤权和租约 |
| SDK 状态 | [真实 SandboxManager 单测](../../studio-sandbox/session-worker/src/test/java/io/agentstudio/sandbox/worker/AgentScopeSandboxTest.java) 在容器启动前验证三个状态槽的保存、重取和清除 | 快照落盘、跨节点互斥、容器启动 |

## 接口和权限

[命令入口](../../studio-sandbox/studio_sandbox/session_probe.py) 只能按固定顺序执行三种合成会话。既不接收 CLI 参数，也未注册为 HTTP 路由。原 `POST /internal/sandbox/execute` 仍只接收 Skill 任务。根 Maven 仅在 `-Psession-probe` 下加入 [session-worker](../../studio-sandbox/session-worker/pom.xml)。生产网关无新增依赖、配置项或会话路由。

1. 节点从专用的 `SESSION_PROBE_IMAGE` 读取完整镜像引用，要求 `仓库名@sha256:64位小写十六进制`，并核对独立管理的 `SESSION_PROBE_APPROVED_IMAGES` 逗号分隔清单。运行时不拉取镜像，未复用 Skill 允许列表。每个底座单独创建一个容器。
2. 限定 `runsc`、[无外部网络](https://docs.docker.com/engine/network/drivers/none/)、非特权用户 10001、撤销全部 capabilities、禁止提权、无宿主挂载、根目录只读、临时盘 64 MiB、512 MiB 内存、1 CPU、64 个进程或线程。容器创建后先检查引擎报告，再启动。镜像继承变量只接受指定 JVM、语言和路径字段。Java 进程允许 512 个文件描述符，堆上限 256 MiB。
3. [容器入口](../../studio-sandbox/session-worker/src/main/java/io/agentstudio/sandbox/worker/ContainerProbe.java) 在运行对话前核验 Linux 的 UID/GID、根文件系统只读、可写的 /tmp 为 tmpfs、只有 lo 接口且标准 Docker Socket 不存在。条件无法确认就退出。检查依赖受信任节点和镜像，不能替代实际隔离测试。
4. [请求和响应](../../studio-contracts/schemas/session-probe.v1.schema.json) 使用 UTF-8 JSON。每个进程只处理一个请求，写入后关闭输入。请求含 `version=session-probe/v1`、`runtime`、`slot`、`nonce`。slot 为租户、工作空间、用户、Agent、会话、底座六个合成标识组成的紧凑 JSON 数组的 SHA-256。nonce 为 16 个随机字节的小写十六进制表示。只接受 `agentscope`、`pi`、`google-adk`。
5. [会话程序](../../studio-sandbox/session-worker/src/main/java/io/agentstudio/sandbox/worker/SessionProbe.java) 向同一会话顺序提交 `first-<nonce>`、`second-<nonce>`。离线模型对底座传来的用户历史逐条以 LF 拼接后求 SHA-256。程序校验单轮和两轮，回送版本、底座、slot、`turns=2` 和 `proof`。节点复算并精确校验。两轮都由程序在同一次调用内触发，未验证相隔两次业务请求的恢复。摘要仅用于一致性检查，不能作为身份证明。
6. 每个进程交互最多 60 秒，每个输出流最多 4096 字节。成功、失败和超时均尝试精确删除本次容器。清理失败拒绝报成功，返回非零和错误码。不自动重试，不执行全局清理。进程崩溃、节点宕机和 Docker 创建结果不明时仍需管理员对账。

## 复现离线验证

从 `project/` 运行。使用仓库 Maven Wrapper、已配置的 JDK 和独立的新输出目录。Node 与 Python 测试依赖按模块锁文件准备，Python 使用 3.12。构建所需本机回环接口仅用于原有 Java HTTP 测试。以下步骤不会运行 Docker 或访问模型服务。

```sh
export BUILD_ROOT="$(mktemp -d)"
./mvnw -Psession-probe -pl studio-sandbox/session-worker -am \
  -Dstudio.build.directory="$BUILD_ROOT" -DargLine=-XX:TieredStopAtLevel=1 verify
(cd studio-contracts && npm test)
(cd studio-sandbox && .venv/bin/python -B -m pytest -q -p no:cacheprovider)
(cd studio-sandbox && SESSION_PROBE_BUILD="$BUILD_ROOT" .venv/bin/python -B -m pytest -q -p no:cacheprovider tests/verify_session_package.py)
(cd studio-deploy && python3 -B -m unittest discover)
```

仅对本项目刚构建且可信的制品运行 [JAR 验证](../../studio-sandbox/tests/verify_session_package.py)。测试直接运行固定的离线协议类，并单独确认受保护的容器入口在普通宿主机拒绝执行。该测试入口只存在于测试目录，隔离节点没有回退到普通 JVM 的逻辑。

| 验证 | 本次结果 | 明确限制 |
|---|---|---|
| AgentScope Java 2.0.5 上游 Harness | 10 个相关测试类共 61 项通过 | 使用带项目补丁的隔离副本，跳过格式检查，无容器 |
| 项目 Maven 校验 | 现有 Agent 19 项、新模块 10 项通过 | JDK 23.0.2，编译目标 17。并行构建期间原 HTTP 150 ms 测试一次超时，单独重跑通过，未放宽超时 |
| 合同 | Node 187 项通过，含新增 12 个样例 | 仅 JSON 与语义合同 |
| 沙箱 Python | 89 项通过，Ruff 通过 | Docker 与传输使用模拟实现，Starlette 有一条弃用警告 |
| 打包后 JVM | 5 项通过 | 三条双轮对话、非法请求、容器入口拒绝普通宿主。无真实模型或 runsc |
| 部署脚本 | 12 项通过 | 仅单元测试，未部署 |

在本机将 Java 子进程限制为 128 个文件描述符时，215 个依赖 JAR 的类路径出现 `NoClassDefFoundError`。改为 512 后三个底座均可运行。容量和 JVM 实际内存峰值仍需在生产同规格节点测量。

## Linux 验收步骤，尚未执行

仅在获准的隔离构建环境与专用测试节点操作。准备与目标架构匹配、已审查的基础镜像和 JRE 21，使用本次 Maven 独立输出目录中的 `image/` 作为唯一构建上下文。禁止以整个仓库为上下文。镜像构建和分发走已有审核流程，发布前确认基础镜像摘要、依赖清单和最终镜像摘要。

```sh
docker build --network=none -f studio-sandbox/session-worker/Dockerfile \
  -t studio-session-probe:verification "$BUILD_ROOT/studio-session-probe/image"
```

受控分发后，在装有 Docker CLI、runsc、项目锁定 Python 依赖的独立 Linux 节点，由节点管理员分别配置审核清单及镜像引用。禁止从本次请求动态生成审批清单。确保镜像已用审核摘要预置并可通过摘要查询。执行账户只在此节点有引擎权限。

```sh
cd studio-sandbox
.venv/bin/python -B -m studio_sandbox.session_probe
```

只有退出码 0、`status=passed`、三个固定底座和 `turnsPerRuntime=2` 同时成立才记录探针通过。还须逐项取得以下独立证据。

- 核对真实引擎、runsc、网络、只读和资源限制。用两组独立合成会话同时验证文件、进程和历史互不可见，临时文件随容器销毁。
- 验证无授权时宿主、内网、云元数据与公网出口均不可达。模型与 MCP 后续只能走受控代理，并另验租户归属、工具版本、参数权限、审计、撤权和取消。
- 覆盖超时、内存和进程限额、创建中断、节点重启和残留容器核对。未知结果只对账。禁用 runsc、撤销镜像审批时必须拒绝，不能降级。
- 在生产入口接入前单独验证 AgentScope Managed 的事件、固定团队、子 Agent、历史恢复、文件授权和停止语义。Pi、ADK 也要逐一验收多轮真实请求，未通过的底座禁止标注为已隔离。

## 回退

停止使用专用探针命令，撤销专用镜像准入并省略 Maven profile 即可。若测试节点异常，只核对该批次创建的容器，不清理共享资源。没有数据库迁移，不需要重启或回滚现有应用，也不应更改历史会话的引擎。
