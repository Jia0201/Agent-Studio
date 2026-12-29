# 隔离节点部署与回退

平台和运行网关的[会话策略](../studio-deploy/BACKENDS.md#三底座会话隔离)默认采用 `execution`。先按实际用途选择要部署的资源。

| 用途 | 所需资源 |
|---|---|
| 默认普通对话、已授权文本附件读写、模型和 MCP 调用 | 三套底座由网关管理，Pi 使用受控 Node.js 子进程，无需部署本节点、启动 Docker 或配置会话节点地址及身份。 |
| 默认对话执行获批程序、代码工具或固定 Skill | 只需脚本节点与获批的脚本镜像。每次派发启动单独的禁网容器。省略会话镜像、会话令牌和会话预检。 |
| `required` 整会话隔离 | 需要会话节点、获批的 JVM 镜像及独立会话身份。需运行脚本时再部署脚本资源。 |

仅启用脚本时，请仅开放脚本接口。平台保留策略审批与文件授权，网关和平台均无需访问 Docker socket。节点不可用时拒绝脚本，禁止转到宿主执行。

同一节点沿用 `8092`。只允许网关访问[会话接口](../studio-contracts/docs/session-sandbox-v1.md)，只允许平台访问[获批脚本接口](../studio-contracts/docs/skill-sandbox-execute-v1.md)。不要面向浏览器、公网或 Agent 容器开放。跨主机调用必须由内网 TLS 入口校验对端身份，限制到已授权调用方。节点后端默认使用 HTTP，生产环境可以将 `UVICORN_HOST` 覆盖为 `127.0.0.1`，在同机终止 TLS。

## 构建与准入

从仓库根目录 `project/` 执行。仅在已授权的构建机操作，先核对目标架构、基础镜像版本与批准的 digest，预置对应镜像。使用 Python 3.12 和 uv 检查节点。启用脚本时，使用流水线生成的候选镜像标签 `SKILL_CANDIDATE` 构建脚本镜像。

```sh
set -eu
(cd studio-sandbox && uv sync --frozen && .venv/bin/python -B -m pytest -q -p no:cacheprovider)
docker build --network=none -f studio-sandbox/Dockerfile.guest \
  -t "${SKILL_CANDIDATE:?}" studio-sandbox
```

仅整会话隔离或单独验证离线探针时执行以下步骤。使用项目 Maven Wrapper、支持当前工程的 JDK、Python 3.11 或更高版本、未复用的构建编号 `BUILD_ID` 和候选镜像标签 `SESSION_CANDIDATE`。从仓库根目录运行。

```sh
set -eu
BUILD_ROOT="$PWD/output/session-worker/${BUILD_ID:?}"
test ! -e "$BUILD_ROOT"
./mvnw -Psession-probe -pl studio-sandbox/session-worker -am \
  -Dstudio.build.directory="$BUILD_ROOT" verify
python3 -B studio-deploy/release_java.py --service studio-session-probe \
  --build-root "$BUILD_ROOT" --output "$BUILD_ROOT/studio-session-probe/image/java-notices.zip"
docker build --network=none -f studio-sandbox/session-worker/Dockerfile \
  -t "${SESSION_CANDIDATE:?}" "$BUILD_ROOT/studio-session-probe/image"
```

JVM 镜像上下文只包含本次构建的 `worker.jar`、`lib/` 和 `java-notices.zip`。许可脚本从执行网关清单出发，按[会话进程依赖差异](session-worker/gateway-delta.tsv)移除未使用的库、复用其他服务的声明，再加载[专用库清单](session-worker/java.tsv)。其中 MCP 0.17.2 的[上游许可](https://github.com/modelcontextprotocol/java-sdk/blob/v0.17.2/LICENSE)与网关的同名许可文本一致。脚本核对本次构建的网关和契约 JAR、所有运行库文件及其摘要，检查失败时停止打包。运行镜像在 `/opt/studio/notices/java-notices.zip` 保留声明。

同一镜像可供两条入口使用，在线由节点固定选择 `ContainerSession`，离线探针仍使用 `ContainerProbe` 和原有单独准入。脚本镜像仅包含获批 Python 环境和运行器，执行时只读挂载本次校验的包。发布前核验依赖、镜像内容和分发摘要，逐个审批使用的镜像，禁止将调用请求或构建产物直接当作审批依据。

## 节点配置

优先级为进程环境、节点私密配置文件、[环境模板](config/)，启动器按指定 profile 设置 `STUDIO_ENV`。以下命令中的 `NODE_ENV_FILE` 是仅节点账号可读、位于代码库外的私密配置文件路径。格式为每行一个 `KEY=value`，不使用 shell 引号或变量替换。不要导入网关或平台的整份配置。

| 变量 | 配置要求 |
|---|---|
| `STUDIO_SESSION_SANDBOX_TOKEN` | 仅整会话。网关与节点专用的随机 Bearer 身份，32 至 4096 个可见 ASCII 字符。通过密钥管理或私密配置注入 |
| `STUDIO_SESSION_SANDBOX_IMAGE` | 仅整会话。待运行的单个会话镜像，必须出现在下一项 |
| `STUDIO_SESSION_SANDBOX_APPROVED_IMAGES` | 仅整会话。独立维护、逗号分隔的已批准会话镜像 |
| `STUDIO_SESSION_SANDBOX_LOCAL_DOCKER` | 默认 false。仅在受控本机测试设置为 true |
| `STUDIO_SKILL_SANDBOX_ENABLED` | 默认 false。需执行获批脚本时设为 true，并在平台和网关启用对应审批链路 |
| `SKILL_SANDBOX_AUTH_KEY` | 平台与节点专用的独立随机身份，格式与会话身份相同，禁止复用。旧版 Skill broker 沿用此变量 |
| `SKILL_SANDBOX_APPROVED_IMAGES` | 逗号分隔的已批准脚本镜像，和平台冻结的镜像匹配 |

模型密钥、工具端点、MCP 请求头、平台数据库配置都不属于节点配置。轮换身份前先停止接收新会话，排空并关闭在途会话，再同步更新两端、重启节点并复核准入。禁用访问日志，代理也必须关闭敏感路径、请求体、凭据和查询串记录。

### Linux 生产

使用独立 Linux 节点，安装 Docker CLI 和已注册为 `runsc` 的 gVisor，预置批准的 `仓库名@sha256:64位小写十六进制` 镜像。只允许隔离节点账号访问 `/var/run/docker.sock`。使用下列原生进程入口，启动器加载 [production.env](config/production.env)。保持单个 worker、开启生命周期管理、关闭访问日志和代理头。禁止自动重载、轮询分发到多实例、退回 runc 或宿主执行。

```sh
cd studio-sandbox
uv sync --frozen --no-dev
.venv/bin/python -B ../studio-deploy/run_backend.py sandbox --profile production \
  --env-file "${NODE_ENV_FILE:?}" -- .venv/bin/python -B -m studio_sandbox.app
```

仍支持现有 `studio_sandbox.app:app` 和 [broker Dockerfile](Dockerfile)。如使用容器化节点，仅在专用机授权节点容器访问 Docker socket。节点需能以非 root 账号访问该 socket。执行脚本时还须将节点的专用 `TMPDIR` 以同一绝对路径映射到宿主，确保 Docker 引擎能找到冻结包。严禁将 socket、平台配置和其他会话目录挂入工作容器。

### macOS 回环测试

仅在已授权的 Docker Desktop 上使用独立合成身份和数据。节点固定使用当前用户的 `~/.docker/run/docker.sock`，无需创建系统级链接。先在对应引擎查看需要使用的候选镜像的完整 ID，经独立审批后再配置测试白名单和镜像。此模式只接受 `sha256:64位小写十六进制` 的本机镜像 ID。以下示例用于脚本节点。整会话测试对 `SESSION_CANDIDATE` 另做同样的镜像检查。

```sh
docker --host "unix://$HOME/.docker/run/docker.sock" image inspect \
  --format '{{.Id}}' "${SKILL_CANDIDATE:?}"
cd studio-sandbox
uv sync --frozen
STUDIO_SESSION_SANDBOX_LOCAL_DOCKER=true UVICORN_HOST=127.0.0.1 \
  .venv/bin/python -B ../studio-deploy/run_backend.py sandbox --profile test \
  --env-file "${NODE_ENV_FILE:?}" -- .venv/bin/python -B -m studio_sandbox.app
```

只有 `test` 或 `development` 可显式选择此模式。直连回环地址，禁止通过代理发送转发头。旧版 `/internal/sandbox/execute` 和离线探针仍只接受 Linux/runsc。本地测试不能代替生产 gVisor 验收。

## 验收与回退

1. `/health/live` 仅说明 HTTP 进程存活。仅整会话节点使用已配置身份的服务客户端调用 `GET /internal/sandbox/ready` 验证预检。仅脚本节点通过下文获批脚本文件验收检查实际执行。生产指定 `X-Required-Runtime` 为 `runsc`，显式本地测试指定 `runc`，核对每次 step、脚本成功响应的 `X-Sandbox-Runtime`。不匹配时必须拒绝。不得把 Bearer 值放在命令行。
2. 默认模式验证三套底座的普通对话均无需会话节点。整会话模式分别验证两个独立会话、两轮历史、模型与已授权工具往返、取消和删除。节点内会话按单进程内存表管理，最多 8 个，单会话不并行。每次容器交互上限 60 秒，每条消息最多 1 MiB。等待模型或工具回复达到 360 秒、两轮之间空闲达到 1800 秒即拒绝续用，后台每 10 秒检查回收。脚本另限 1 个并发，只允许 `deny`，按[文件合同](../studio-contracts/docs/sandbox-files-v1.md)逐次开启附件与产物功能。核对未经授权及跨身份请求未触发容器创建和上游调用。
3. 会话映射不跨进程恢复。创建时设置随机 `studio.sandbox.attempt` 标签。创建或删除回执丢失时按该标签查询全部状态，只删除已核实的完整容器 ID。结果仍不明确时保留占用并按日志标签核对。工作区权限异常不会停止会话回收，恢复后自动继续过期检查。正常停机先停止派发，再由网关 DELETE 清理。节点宕机、清理失败或操作结果未知时，由管理员按本节点记录和容器 ID 对账，禁止清理共享资源或自动重放。回退时先停止新请求并排空，对齐原镜像审批、配置和网关版本后再恢复入口。要求隔离的现有会话不能静默改由普通运行时续接。

## 获批脚本文件验收

启用前重建、重新审批并固定包含新版 `guest/runner.py` 的脚本镜像。仅在平台同时提供 `attachments` 和 `collectArtifacts:true` 时暴露 `STUDIO_ATTACHMENTS`。附件按顺序给出节点分配的只读路径，脚本使用 `studio_egress.save_artifact(name, bytes)` 显式提交产物。节点不扫描输出目录。每批独立限制 8 个文件、单个 1 MiB、总计 2 MiB，失败不交付部分文件。不要打印附件正文、文件字节或私密信息，脚本 stdout 对代理可见。

在已授权、使用合成数据的本机测试节点上，从 `studio-sandbox/` 运行以下命令。测试直接读取权限为 `0600` 的独立节点配置文件，不合并环境模板或启动器参数。请在文件中逐行配置 `STUDIO_ENV=test`、`STUDIO_SESSION_SANDBOX_LOCAL_DOCKER=true`、`UVICORN_HOST=127.0.0.1`、实际 `UVICORN_PORT`、`STUDIO_SKILL_SANDBOX_ENABLED=true`、`SKILL_SANDBOX_AUTH_KEY` 和只含一个已批准镜像 ID 的 `SKILL_SANDBOX_APPROVED_IMAGES`，不留空行或注释。测试执行一次含空文件和二进制产物的成功请求及一次无效产物请求。

```sh
PYTHONPATH=. .venv/bin/python -B tests/manual_files_docker.py "${NODE_ENV_FILE:?}"
```

## 经授权的会话编程

默认仍使用仅执行时隔离。会话运行时负责历史和恢复。执行节点每次新建禁网容器，独立保存工作区快照。节点部署要保持单实例单 worker，并将同一会话路由回同一持久存储。

1. 使用 Go 1.26.10 和 Docker BuildKit，按[程序镜像说明](guest-launcher/IMAGES.md)在 `studio-sandbox/` 运行 `./build-programs.sh`。四个目标均为 `linux/amd64`，使用同架构节点。检查镜像内依赖、许可、组件清单和扫描结果。生产策略使用仓库摘要，开发机只使用审核过的本地镜像 ID。不要将网关或会话 worker 镜像加入脚本白名单。
   离线 Java 构建使用 `./build-programs.sh --prepare-context` 和单独的 JDK、运行库与配套 POM，详见上述镜像说明。
2. 从已有策略的副本生成候选配置。首次部署复制[起始策略](config/policy.example.json)到仓库外的私有 `current.json`，权限设为 `0600`。填写目标租户和空间 UUID，用已审核的禁网 Skill 镜像替换无效占位地址。生产使用仓库摘要，本机测试使用 `sha256:` 加 64 位小写十六进制本地 ID。为环境和网络策略分配新的 UUID，并同步更新默认引用。默认环境可被有权限的其他空间复用，平台会重新派生环境标识。仅部署固定 Skill 时无需生成四种语言配置。模板须已有禁网的 `defaultSandboxPolicyId`。使用 `python3 program_policy.py current.json candidate.json --python "$PY" --node "$NODE" --java "$JAVA" --shell "$SH"`，开发机额外传 `--local`。保留原策略、审批和 Skill 授权。新策略的 `languagePolicies` 将四种语言映射到独立 policy ID，`maxScriptMode` 缺省上限为 `auto`，包括手写配置。需要 `full` 的既有部署必须经审核显式设置。管理员可删除语言映射或将上限改为 disabled、confirm、auto、full。对已授权工作空间生效。应用显式选择的权限仍受此上限约束。
3. 平台使用审核后的 `STUDIO_SKILL_SANDBOX_POLICY_FILE`。在节点的 `SKILL_SANDBOX_APPROVED_IMAGES` 中追加同一组固定摘要。只给节点配置 `STUDIO_SANDBOX_WORKSPACE_ROOT`，使用持久卷上的绝对路径，节点用户独占且权限 0700。未配置时带工作区的请求会被拒绝。监控磁盘容量并配置卷加密。工作区快照按用户及会话区分，只保存未加密的临时文件归档（ZIP 存储模式，0600），不写入业务会话记录。恢复时校验路径、权限和容量，不在宿主机解压。每次成功后原子替换，上次使用满 7 天后拒绝恢复，并在启动和定时任务中清理。清理范围不含聊天记录和另存到附件服务的下载文件。
4. 在 Agent 编排的沙箱权限中配置并保存。发布渠道需要发布新版本。历史版本不会自动扩大权限。仅使用已认证的渠道，公开体验的 guest 不获得自主编程授权。保留现有对 MCP、长期记忆、非入口成员及不兼容底座的限制。Skill 仍需冻结文件和原有审批。
5. 验收时检查拒绝执行、变更代码或语言、错误密钥、过期审批、同会话换语言读取、不同会话隔离、节点重启和过期清理。用独立镜像执行 `STUDIO_CHECK_SHELL=... STUDIO_CHECK_NODE=... STUDIO_CHECK_PYTHON=... STUDIO_CHECK_JAVA=... .venv/bin/python -m pytest tests/test_programs.py`。本机测试仅证明 Docker runc 行为，生产仍要求 Linux runsc。

### 等待时间和回执

会话节点的 `STUDIO_SESSION_SANDBOX_PENDING_TTL_SECONDS` 默认 360 秒。调整时需覆盖网关单次回调超时和恢复开销。固定 Skill 最长 300 秒，平台额外预留 15 秒，网关默认 325 秒，仍受整轮剩余时间限制。节点一次接收一个脚本。容量已满时只对未启动的请求返回[容量回执](../studio-contracts/docs/skill-sandbox-execute-v1.md#容量与输出)。平台不会自动重发。失联或无法确认退出情况时按结果未知处理。

新授权每轮最多顺序执行 6 次自主脚本，跨语言合计，旧授权仍限 1 次。需要确认时逐次审批。每次执行的源代码上限 16 KiB，最长 30 秒。工作目录为 /tmp/workspace。scripts/ 保留执行成功的脚本，outputs/ 复用本会话的导出文件，同名导出取最新版本。工作区至多 128 个常规文件，每个不超过 1 MiB，总量 16 MiB。禁止符号链接。超限、异常退出、执行超时均不提交快照。下载文件在 /tmp/outputs 中写入，本轮可输出 8 个，合计 2 MiB。Python 还可用 studio_egress.save_artifact。只有获准读取的本轮附件才进入 /attachments。脚本只获得预装环境，不能通过包管理器在线或离线安装依赖。允许任意源代码意味着它能解释自行构造的数据或模块，不能将工具权限视为对任意代码行为的静态证明。
