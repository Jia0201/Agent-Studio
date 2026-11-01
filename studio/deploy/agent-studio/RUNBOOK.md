# AgentScope Runtime 服务器交付

日期：2026-09-22。适用于现有 **Linux 服务器宿主 Node API＋Worker** 部署。保留 React/Fastify、外部 MySQL/Redis/MinIO，不启动新的数据库、Redis 或 MinIO 容器。本机 Mac 不安装或启动 Docker。

Runtime 已是正式执行代码：持久 register → 冻结 snapshot → 真正的 AgentScope `Agent.reply_stream`、Toolkit 和 middleware → 持久事件 → checkpoint → finish。不能再把它描述为只返回 204 的内存准入骨架。接口返回 202 仍不表示运行成功，成功必须读取控制面 Run 终态。

## 1. 文件与网络

- `apps/agent-runtime/Dockerfile`：Python 3.12.14、AgentScope 2.0.8、uv 0.12.10；精确锁文件、非 root、单 Uvicorn worker。
- `apps/agent-runtime/.dockerignore`：仅允许 Python 包源码/锁文件进入构建上下文，不包含根目录 env、测试产物和本机 venv。
- `compose.runtime.yaml`：`agent-runtime` profile；Linux host 网络、仅监听 `127.0.0.1:8091`。不发布公网 Runtime 端口，不另建存储服务。
- `runtime.env.example`：无真实连接信息的 Runtime 配置示例。私密文件放仓库外，权限 `0600`。

host 网络是为了复用当前宿主 Node 部署，不是通用容器集群模板。API 若也在容器中，应由运维审核同一私有网络及内部 DNS，不能直接照抄 localhost，也不能为了接通而公开 Runtime。

反向代理只暴露既有用户 API/Web；禁止向公网转发 `/internal/`。Runtime 不持有数据库、Redis、MinIO 管理密钥或控制面签名主密钥。单次模型密钥仅从经过运行范围授权的 snapshot 接收，不能写入部署文件或日志。

## 2. 配置分工

保持原 `.env.server-test` 的存储、认证和加密配置，**不要重新生成已有凭据加密密钥**。API 与 Worker 使用同一份 Agent 配置：

| 环境变量 | API / Worker | Python Runtime |
|---|---|---|
| `AGENT_RUNTIME_ENABLED` | `true`；未完成验收前可保持 `false` | 不需要 |
| `AGENT_RUNTIME_URL` | `http://127.0.0.1:8091` | 不需要 |
| `AGENT_RUNTIME_AUTH_KEY` | 随机至少 32 字符，与 Runtime 一致 | 相同服务身份 |
| `AGENT_CONTROL_PLANE_KEY` | 独立随机至少 32 字符，仅 Node 签发每运行令牌 | **不要传入** |
| `AGENT_RUNTIME_IMAGE_DIGEST` | 当前实际构建身份 `sha256:…` | 相同实际身份，注册时独立对比启动描述符 |
| `AGENT_CONTROL_PLANE_URL` | 不需要 | 当前 API 的内部环回地址，例如服务器测试默认 `http://127.0.0.1:3100` |
| `AGENT_MODEL_TEST_ORIGINS` | 不需要 | 正式使用留空；受控 HTTP 模型测试才填精确 origin |

API/Worker 的原有 MySQL、Redis、MinIO 私密配置不复制给 Runtime。开发与服务器测试必须继续使用独立数据库、Redis 目标/前缀、MinIO 前缀。

服务身份与控制面签名密钥必须分别生成，通过服务器 secret manager 或隐藏输入写入私密 env；不要在 shell 命令行、截图、Git、普通日志中写入明文。仅允许有部署权限的人修改这些文件。

## 3. 构建与启动顺序

所有命令在仓库根目录执行；本节是服务器执行手册，不是本轮已经执行的部署记录。

先按 `docs/SERVER-DEPLOYMENT.md` 完成获授权测试库校验、备份、单次迁移和 Node 构建。不要把数据库迁移写入 Runtime 容器启动入口；不要自动运行真实模型生成测试。

```bash
pnpm install --frozen-lockfile
pnpm server:test:check
pnpm build

RUNTIME_IMAGE=ai-studio-agent-runtime:0.1.0
docker build -f apps/agent-runtime/Dockerfile -t "$RUNTIME_IMAGE" apps/agent-runtime
docker image inspect --format '{{.Id}}' "$RUNTIME_IMAGE"
```

将实际输出的内容寻址镜像 ID 写入 API/Worker 与 Runtime 私密配置中的 `AGENT_RUNTIME_IMAGE_DIGEST`。本地 image ID 是构建身份，不冒充 registry manifest digest；若用 registry 发布，另外记录 RepoDigest、CPU 架构、来源及签名，运行配置必须与部署记录一致。不得填示例 `aaaa…` 或把请求期望值当作实际镜像测量值。

基础镜像版本已锁定标签，本轮尚未采集 registry digest；正式发行前须验证并记录基础镜像 digest。运行进程读取受信部署配置，不声称具备硬件远程证明。

配置 `RUNTIME_ENV_FILE` 为仓库外私密文件的绝对路径。命令只验证语法，不打印展开后的秘密：

```bash
RUNTIME_ENV_FILE=/absolute/private/path/agent-runtime.env
docker compose --env-file "$RUNTIME_ENV_FILE" -f deploy/agent-studio/compose.runtime.yaml --profile agent-runtime config --quiet
```

由既有进程管理器启动/重启 API，然后 Runtime，最后 Worker：

```bash
# 常驻进程一，由原 systemd/部署平台托管
pnpm server:test:start
```

```bash
docker compose --env-file "$RUNTIME_ENV_FILE" -f deploy/agent-studio/compose.runtime.yaml --profile agent-runtime up -d --no-build agent-runtime
docker compose --env-file "$RUNTIME_ENV_FILE" -f deploy/agent-studio/compose.runtime.yaml --profile agent-runtime ps
curl --fail http://127.0.0.1:8091/health/ready
```

```bash
# 常驻进程二，保留既有模型Worker；新增AgentEngine消费独立agent-runs队列
pnpm server:test:worker
```

这里只新增 Runtime 服务，不另起一套 API 或重复启动第二个 Worker。`runtime.env.example` 的 API 端口只是现有测试部署默认值；若服务器私密配置使用其他端口，只改私密 env，不改源码。

## 4. 验证与故障定位

- `/health/live` 200：进程存活。
- `/health/ready` 204：框架版本、服务身份、控制面地址和镜像身份已配置。**不是**模型或存储联调证据。
- 缺配置：503；服务身份错误或缺少每运行授权：401；镜像/持久准入冲突：409。
- Worker 在启动请求中提供 `X-Agent-Control-Token`；Runtime 对 Node 内部接口带每运行 Bearer、`X-Agent-Run-Id`、`X-Agent-Lease-Epoch`。不要手工复制业务用户 Cookie 冒充内部授权。
- Runtime 持久 register 仅 `accepted:true` 才启动；重启后的重复投递不会启动第二次生成。
- SSE 断线是前端订阅问题，不能作为取消模型或重新提交收费调用的依据。
- 事件归档失败不继续伪报完整成功；lease 丢失/进程关闭保留 unknown 语义，由平台对账，不自动重做未知副作用。
- 只读 Skills、MCP、记忆范围授权及 checkpoint 均复用平台；脚本/stdio 等未安全实现能力明确拒绝。

服务器验收必须保存脱敏 Run ID、dispatch/epoch、实际事件、模型请求及终态证据。测试收费厂商前单独取得操作、次数和预算授权。受控本地 HTTP 模型验证不等于真实厂商已接通。

## 5. 升级、停止与回退

先停止 Worker 领取新任务，再查看尚未终结的 Run；允许已运行任务完成，或按平台取消流程明确中断。停止 Runtime 会撤销本地受管理任务并尝试写 unknown，不冒称已取消上游收费任务。

```bash
docker compose --env-file "$RUNTIME_ENV_FILE" -f deploy/agent-studio/compose.runtime.yaml --profile agent-runtime stop agent-runtime
```

保留旧镜像身份、私密配置引用与应用发布记录。回退只切换新请求目标版本/镜像，并同步 API/Worker/Runtime 的镜像身份。禁止重置数据库、删除 MinIO 对象或反向改写历史运行。无需 `down -v`，不清空共享 Redis。

AgentState checkpoint 目前为已成功运行、相同 session/applicationVersion/member 的安全完成边界；超过 256KB 明确失败，大状态 MinIO 归档尚未接入。未知任务不从中间工具步骤自动恢复。

## 6. 实际验证状态

本轮 Python 正式入口本地 HTTP 契约、AgentScope 框架、资源和模板测试已经执行，平台真实 MySQL/Redis/BullMQ 纵向结果由总集成报告独立记录。这里不将 pytest 数量当成 Docker 发布通过。

本机 Docker daemon 不可连接时，镜像构建、容器启动、发布调用、滚动升级和回退演练统一记 **BLOCKED / NOT RUN**，不能启动或安装本机 Docker 绕过。Compose `config --quiet` 仅检查配置语法和必填项；服务器最终验收仍待授权环境执行。
