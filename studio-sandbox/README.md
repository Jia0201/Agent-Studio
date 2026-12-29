# 隔离节点与会话沙箱

平台与运行网关默认选择[仅执行时隔离](../studio-contracts/docs/execution-isolation-v1.md)。普通对话不访问节点。使用脚本时只需配置脚本身份与已批准的脚本镜像，按次启动容器。下述会话容器及会话镜像仅用于显式开启的 required 模式。

**在线会话与获批脚本的部署见[隔离节点运维说明](OPERATIONS.md)。** 内网节点通过独立身份接收网关的三底座会话与平台已批准的单次脚本。生产要求专用 Linux 和 runsc，开发机仅允许显式开启回环测试。会话存活期间使用同一独立容器，节点重启不会恢复会话。生产部署和完整权限边界仍需单独验收。下文离线探针与历史 Skill broker 是独立入口。

在线会话附件、文件生成、部署条件与验收见[会话文件说明](../docs/changes/2026-12-15-session-files.md)。平台逐轮授权，模型直接分析的图片与 PDF、可读文本和获批脚本的附件使用同一批文件。读取脚本附件使用注入的 `STUDIO_ATTACHMENTS`，写回调用 `studio_egress.save_artifact`。

## 三底座离线会话

可选 Maven 模块 [session-worker](session-worker/pom.xml) 和[隔离节点命令](studio_sandbox/session_probe.py) 使用合成输入执行两轮对话，覆盖 AgentScope Java Harness、Pi、Google ADK。该命令不通过 HTTP 开放，不读取模型密钥，不支持用户输入、工具或脚本。它复用本模块的 Linux、runsc、镜像预检和容器参数。AgentScope Managed Service 的实际会话仍由原服务执行。

构建、验证、镜像准入条件、未覆盖的权限边界和回退见[三底座会话沙箱说明](../docs/changes/2026-12-14-session-sandbox.md)。以下章节描述原 Skill 执行器。

## 边界

- 只在独立 Linux 节点通过 Docker `runsc` 执行，不在 Fastify、Agent Runtime 或宿主 Python 运行用户代码。
- 每次必须由控制面持久领取执行授权；没有接口、授权失败、非 Linux、无 runsc、未审核镜像都拒绝执行，不降级为普通 Docker 或宿主运行。
- 包不超过 128 文件、单文件 1 MiB、合计 2 MiB，逐文件及清单 SHA-256 校验。拒绝路径穿越、隐藏路径、别名和文件／目录冲突。
- 固定镜像 digest、`--pull=never`；不在任务运行时安装依赖。容器非 root、根目录只读、撤销 capabilities、禁止提权、512 MiB 内存、1 CPU、64 进程、64 MiB 临时目录，默认 60 秒，最大 300 秒。
- 不挂载 Docker Socket、数据库、平台配置或其他用户目录。只读挂载本任务的冻结包。broker 使用 Docker 引擎的权限只允许存在于隔离执行节点，不授予 API／Agent Runtime 或上传脚本。
- stdout/stderr 有界并保存私有结果对象；脚本通过 `studio_egress.save_artifact(name, bytes)` 显式上传产物。平台按本次执行验证、每文件 1 MiB、至多 8 个/合计 2 MiB，不扫描或挂载宿主输出目录。

## 旧版控制面的受控联网

本节只适用于旧版动态授权接口。Java 平台使用 [approved-executions](../studio-contracts/docs/skill-sandbox-execute-v1.md)，固定 Skill、自主编程与代码工具都只接受禁网策略。

所有脚本容器始终 `--network=none`，不能通过 `requests`、`urllib`、自建 socket、修改代理变量绕过网络隔离。

获批资源可在包中使用 SDK：

```python
from studio_egress import request

result = request("https://approved.example.com/reference")
print(result["status"])
print(result["body"].decode())
```

请求经容器标准 IO 到 broker 的 HTTPS 网关，再按被冻结的网络策略执行。网关只允许精确域名、443、GET/HEAD，限制次数、时长和响应大小；重定向直接拒绝，DNS 解析后拒绝任何非公网地址并固定连接地址，TLS SNI 保留原域名。不透传 Cookie 或认证头。请求前持久事件 ACK 失败就不访问外部。

**本版不开放 POST 等网络写操作、透明 TCP 代理和任意依赖下载**，因为对应的副作用授权／未知结果恢复策略尚未集成。允许受控联网不意味着允许任意外部写入。

## 历史控制面合同

以下 Fastify、Drizzle、MySQL 和 MinIO 路径来自旧平台。仅作接口迁移参考，不能据此判断当前 Java 控制面已经提供这些接口。

broker 接受 `POST /internal/sandbox/execute`：服务间 Bearer 身份 + `{executionId, grantToken}`。启用脚本且显式配置旧版控制面地址后才可调用。生产回调使用 HTTPS，开发和测试环境仅允许回环地址使用 HTTP。grant 不记日志、不传给脚本。

控制面入口 `apps/api/agents/sandbox.ts`，正式仓库 `packages/domain/agent-sandbox-repository.ts`，数据库迁移 `0017_agent_sandbox`：

1. `POST /internal/skill-executions/:id/claim`：校验租户／空间／用户／运行／成员／资源版本、固定网络与环境权限；MySQL 原子 claim，同一 operation 不可重复执行。返回 `{accepted, spec}`，spec 必须通过 `ExecutionSpec`。
2. `POST /internal/skill-executions/:id/events`：验证 grant、`leaseEpoch`、源 ID 和连续序号，按 operation 记录真实执行及出站事件。
3. `POST /internal/skill-executions/:id/artifacts`：受限二进制内容上传到执行所属账户的私有 MinIO 对象，同名/同摘要可重放，不覆盖另一内容。
4. `POST /internal/skill-executions/:id/finish`：验证 fencing，保存终态、stdout/stderr；断线或未知不自动重做脚本。

路由没有注册、存储不可用、租户归属不明确或审批策略未配置时明确不可用。broker 重启后只能查看持久状态，不能自动重新执行已领取或未知任务。当前没有对未知任务自动接管/重跑接口。

普通用户通过 `POST /api/agent-skill-packages` 导入完整 JSON 文件清单；服务端校验每个文件并在私有包写入成功后发布现有 Skill 资源版本。`GET /api/agent-skill-packages/:versionId` 仅当前所有者可读/导出。平台管理员通过 `/api/agent-sandbox/policies` 审批不可变镜像与网络版本，普通用户不能自行扩大联网权限。审批记录不代表实际 runsc 节点已经就绪。

API 进程通过环境变量 `SKILL_SANDBOX_URL`、`SKILL_SANDBOX_AUTH_KEY` 指向内网 broker；broker 使用 `SKILL_SANDBOX_CONTROL_PLANE_URL` 返回平台，并配置独立的已审核镜像 digest 允许列表。脚本容器不接收任何这些授权信息。

私有对象沿用 `{environment}/accounts/{ownerUserId}/sessions/{businessSessionId}/{YYYY-MM-DD}/attachments/{assetId}.bin`。仅通过带当前身份校验的 `/api/agent-sandbox/assets/:id/content` 下载，强制 attachment/octet-stream/nosniff，不返回公开 MinIO URL。

清单摘要算法：按 `path` 排序，取 `{path,sha256}` 数组，以 UTF-8 紧凑 JSON（`ensure_ascii=False`、无额外空格）计算 SHA-256。

## 开发验证

在仓库中执行本地测试，保留同级的 `studio-contracts/fixtures` 与根目录 LICENSE。生产镜像使用同一份锁文件。

```sh
cd studio-sandbox
uv sync --frozen
uv run --frozen pytest -q
```

未设置 `STUDIO_CHECK_*` 镜像变量时，测试使用合成输入和受控传输，验证安全策略，不会启动 Docker 或请求真实厂商。只有 Linux 节点实际验证 runsc、断网、超时杀进程、限额、跨任务隔离和重启未知语义后，才能标部署 PASS。

## 官方运行依据

- [gVisor Docker 配置](https://gvisor.dev/docs/user_guide/quick_start/docker/)
- [gVisor 网络隔离](https://gvisor.dev/docs/user_guide/networking/)

不能以容器内 `dmesg` 字样证明安全运行时；引擎配置、实际 HostConfig 和受控攻击验收需要同时核对。
