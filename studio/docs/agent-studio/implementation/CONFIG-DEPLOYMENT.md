# G0 配置与部署合同

状态：合同冻结；未部署。

## 服务单元与网络

- Web/API：现有构建链；API 对外业务接口。
- Model Worker：保留旧 `runs` consumer。
- Agent Worker：独立 `agent-runs` consumer，访问 Fastify 内部 API 和 Runtime。
- Python Runtime：内网 HTTP，只接受轮换内部身份，不公开访问，不直连三种存储管理面。
- MySQL/Redis/MinIO：复用既有服务；Compose 不重复创建生产实例。

端口由部署环境显式注入，不在源码合同硬编码。内部 API 仅内网/mTLS 或等价服务认证；HTTPS 入口统一终止外部流量。

## 配置项

延续现有 MySQL/Redis/MinIO/加密配置，新增：

- `AGENT_RUNTIME_URL`、`AGENT_RUNTIME_AUTH_KEY`（秘密）、`AGENT_RUNTIME_TIMEOUT_MS`
- `AGENT_QUEUE_NAME=agent-runs`、现有 `REDIS_KEY_PREFIX`
- `AGENT_LEASE_MS`、`AGENT_HEARTBEAT_MS`、`AGENT_EVENT_BATCH_MAX_COUNT=100`、`AGENT_EVENT_BATCH_MAX_BYTES=1048576`
- `AGENT_EVENT_PAYLOAD_MAX_BYTES=65536`
- `AGENT_RUNTIME_IMAGE_DIGEST`、`AGENTSCOPE_VERSION=2.0.8`、`AGENT_CONTRACT_VERSION=0.1.0`
- Agent 各类资产大小/保留期（无业务决定时必须显式配置或阻止发布，不猜生产值）

秘密只通过本地私密 env/secret manager 注入；示例文件不含地址、账号、密码或真实令牌。Runtime 仅取得单 Run grant 允许的最小秘密。

## 健康、关闭与容量

Readiness 检查合同版本、Runtime、数据库和队列可用性；上游模型不可用不应伪报平台完全健康。优雅关闭先停止领取，续租现有执行至安全停止/交接。杀进程不等于取消任务。

连接池预算按 API+Workers+迁移余量统一计算。事件体积、Run 并发、保留期和对象配额尚无授权指标，状态为 BLOCKED；不得编写 SLA。

## 部署证据门槛

必须具备镜像 digest、无密钥配置清单、迁移单次执行记录、健康/优雅关闭、重启恢复、备份恢复和回滚报告。当前均 NOT RUN，不能写“部署通过”。

