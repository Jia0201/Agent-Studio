# 测试与部署基线

日期：2026-09-22。状态：正式源码执行链已接通；Docker 部署 `BLOCKED`（daemon 不可连接）。逐项证据与缺口以 [本轮底座报告](AGENTSCOPE-CORE-REPORT.md) 为准。

## 当前事实

- 本地开发继续直接连接既有 MySQL、Redis、MinIO；Mac 不安装本地数据库/Redis/MinIO，也不以 Docker 代替开发依赖。
- 本轮新增 `apps/agent-runtime/Dockerfile`、局部 `.dockerignore`、`deploy/agent-studio/compose.runtime.yaml`、私密环境模板及 RUNBOOK；仅服务器交付，不在 Mac 安装/启动 Docker。
- 现有 Node 构建产物包括 Web/API、Model Worker 和独立 Agent 队列消费者；Python 已执行真实 AgentScope。个人受保护发布与回滚接口已接入，新增镜像未实际构建，不等于 Docker 发布闭环通过。
- 服务器私密配置通过交互脚本写入私密 env 文件；仓库和示例文件不得包含真实地址、端口、账号、密码、Redis DB、MinIO 密钥或签名 URL。
- Agent 部署最终允许使用 Docker，但 Compose 只能描述应用服务，不得重复创建或管理现有生产 MySQL、Redis、MinIO。

## 计划服务单元

| 单元 | 当前状态 | 后续交付 |
|---|---|---|
| Web/API | 已接应用、冻结、执行、事件、资源和个人发布接口 | Live 与服务器部署验收 |
| Model Worker | 已存在 | 旧模型回归、停止领取与排空 |
| Agent Worker | 受控 HTTP 模型正式持久路径 PASS | Live 与部署故障演练 |
| Python Runtime | 独立进程实际 AgentScope 执行 PASS | 镜像构建、启动、部署 BLOCKED |
| 受限 Skill 执行器 | NOT RUN | 仅在脚本支持范围明确后独立部署 |

## 首批部署门槛

1. 当前已接持久 claim/register/snapshot/events/finish、资源和操作账本；复杂故障与 Live 仍须独立验收，不以本地通过替代。
2. WP-01 在隔离空库和已有 schema 副本完成迁移验证；迁移不得随服务副本并发启动。
3. 所有应用服务使用无密钥模板和运行时 secret 注入，Runtime 不持有存储管理员密钥。
4. readiness 区分进程存活、数据库/队列可用、合同版本匹配和 Runtime 可接单。
5. 优雅关闭先停止领取，再在安全边界完成、交接或明确中断；杀进程不等于取消上游任务。
6. 备份恢复必须同时覆盖数据库、对象与加密主密钥引用；Redis 不是唯一业务备份。
7. 回滚不清库、不删桶、不重写历史 Run；切换只影响新 Run。

## 本轮验证与未决项

- `uv lock --check && uv build`：PASS，104 包锁解析，wheel 与 sdist 成功。
- Compose 语法和必填身份：PASS；测试占位身份 `config --quiet` 成功，缺身份按预期拒绝。未打印展开后的敏感配置。
- Docker CLI 27.5.1 存在，daemon 不可连接；镜像构建、启动、部署验证仍 NOT RUN，没有尝试启动或安装 Docker。
- Agent 物理 DDL：总集成人已将开发/测试库升级至0015，测试库重复迁移PASS；持久应用接口在随机独立scope完成真实MySQL 3/3，HTTP合同9/9，精确测试数据已清理。生产未改。
- 固定版本、个人登录保护发布、CAS 部署指针及追加版本回滚：本地真实 MySQL 验证；外部调用令牌和容器 observed 健康：NOT RUN。
- 部署主机资源、内网端口、TLS、并发与保留期：BLOCKED，尚无本轮确认。
- Live 模型和真实外部 Agent：BLOCKED，尚无本轮凭据、操作及预算授权。

## Runtime 片段的明确限制

`agent-runtime` profile 沿用既有服务器宿主 Node 部署：Linux host 网络，Runtime 仅绑定 `127.0.0.1:8091`。不注入存储管理员凭据；容器非 root、只读根目录、受限临时目录、cap-drop、no-new-privileges。内部令牌、控制面地址和实际构建摘要必填；仅使用一个 Uvicorn worker。Mac 本地源码验证不冒充该部署形式。

`/health/live` 表示进程存活；`/health/ready` 检查执行所需版本与配置，不保证厂商可访问。执行接口返回 `202` 表示持久登记已受理，不表示完成；只有持久终态代表结果。基础镜像使用精确版本标签，部署前仍须记录实际构建/拉取摘要及来源。

TS/Python 共用生成式机器 schema 和固定 fixture；检查点通过 AgentState 恢复并受版本/hash/安全边界约束。当前大检查点 MinIO 归档、脚本 Skill、stdio MCP、压缩辅助调用与完整部署故障演练仍未完成。启动与回退见 `deploy/agent-studio/RUNBOOK.md`。

## 禁止误报

文档、镜像可构建、健康接口 200、Mock Run 成功分别只是局部证据。只有迁移、启动、发布调用、故障恢复、备份恢复、回滚及旧功能回归在获授权环境留下证据后，才能写“部署通过”。
