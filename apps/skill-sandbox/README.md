# Skill 独立隔离执行器

状态：已有严格执行器、内网 broker、AgentScope Toolkit、Drizzle 账本及 MinIO 私有包/产物接线；**Linux gVisor 隔离部署和真实 MySQL/MinIO 集成仍未验收，不能标为上线可用**。本机受控跨语言 HTTP 合同不等同于上述部署结果。

## 边界

- 只在独立 Linux 节点通过 Docker `runsc` 执行，不在 Fastify、Agent Runtime 或宿主 Python 运行用户代码。
- 每次必须由控制面持久领取执行授权；没有接口、授权失败、非 Linux、无 runsc、未审核镜像都拒绝执行，不降级为普通 Docker 或宿主运行。
- 包不超过 128 文件、单文件 1 MiB、合计 2 MiB，逐文件及清单 SHA-256 校验。拒绝路径穿越、隐藏路径、别名和文件／目录冲突。
- 固定镜像 digest、`--pull=never`；不在任务运行时安装依赖。容器非 root、根目录只读、撤销 capabilities、禁止提权、512 MiB 内存、1 CPU、64 进程、64 MiB 临时目录，默认 60 秒，最大 300 秒。
- 不挂载 Docker Socket、数据库、平台配置或其他用户目录。只读挂载本任务的冻结包。broker 使用 Docker 引擎的权限只允许存在于隔离执行节点，不授予 API／Agent Runtime 或上传脚本。
- stdout/stderr 有界并保存私有结果对象；脚本通过 `studio_egress.save_artifact(name, bytes)` 显式上传产物。平台按本次执行验证、每文件 1 MiB、至多 8 个/合计 2 MiB，不扫描或挂载宿主输出目录。

## 受控联网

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

## 已实现的平台合同

broker 接受 `POST /internal/sandbox/execute`：服务间 Bearer 身份 + `{executionId, grantToken}`。动态 grant 是密文传输数据，不记日志、不传给脚本。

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

复用已锁定的 Agent Runtime Python 3.12 环境，不安装另一套浮动依赖。在仓库根目录执行：

```sh
PYTHONPATH=apps/skill-sandbox apps/agent-runtime/.venv/bin/python -m pytest apps/skill-sandbox/tests -q
apps/agent-runtime/.venv/bin/ruff check apps/skill-sandbox
```

这些测试使用固定假输入和受控传输，验证安全策略，不会启动 Docker 或请求真实厂商。只有 Linux 节点实际验证 runsc、断网、超时杀进程、限额、跨任务隔离和重启未知语义后，才能标部署 PASS。

## 官方运行依据

- [gVisor Docker 配置](https://gvisor.dev/docs/user_guide/quick_start/docker/)
- [gVisor 网络隔离](https://gvisor.dev/docs/user_guide/networking/)

不能以容器内 `dmesg` 字样证明安全运行时；引擎配置、实际 HostConfig 和受控攻击验收需要同时核对。
