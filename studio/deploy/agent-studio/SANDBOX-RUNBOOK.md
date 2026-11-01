# Skill 沙箱部署前置检查

当前是部署说明与待验收执行器，**沙箱分工没有在服务器安装 gVisor、启动容器或执行远程迁移**；这不代表全局任务没有访问外部环境，全局情况以总集成实施与测试隔离报告为准。

1. 使用独立 Linux 节点及经审核版本的 Docker/runsc，不将该节点与 API、数据库或 Agent Runtime 共用宿主执行权限。
2. 按官方文档注册 `runsc`，禁止 `--network=host` 或等价拆分参数；可执行文件名称必须是 `runsc`。不要修改已有业务服务器的 Docker 配置来试验。
3. 在受信构建流程构建 `apps/skill-sandbox/Dockerfile.guest`；审核依赖、发布镜像并记录 digest。镜像不允许声明 `VOLUME`，避免自动挂载额外可写卷；任务使用精确 digest，禁止任务过程中拉镜像或 pip install。
4. 通过服务器私密环境文件注入 `sandbox.env.example` 的值。broker 身份与 Agent Runtime、控制面、厂商密钥不能共用。
5. 先在隔离测试库执行并验证 `0017_agent_sandbox`，注册平台沙箱路由。平台 API 使用自己的私密配置注入 `SKILL_SANDBOX_URL`、`SKILL_SANDBOX_AUTH_KEY`；broker 只接收本页示例的三项变量。通过平台管理员审批接口新增镜像/联网策略版本，不直接写表放宽普通用户权限。
6. broker 使用现有 `apps/agent-runtime/uv.lock` 锁定的 Python 3.12 依赖环境；无需升级 AgentScope。启动命令（仓库根目录）：

```sh
PYTHONPATH=apps/skill-sandbox apps/agent-runtime/.venv/bin/uvicorn studio_sandbox.app:app --host 127.0.0.1 --port 8092 --workers 1 --no-access-log
```

跨主机部署由内网 mTLS 代理转发，禁止直接将 8092 暴露公网；限制请求体 64 KiB，关闭访问日志中的请求体与授权头。执行器是持有容器引擎权限的可信代理，不给用户开放通用 Docker API。

## 上线门槛

- 指定脚本实际在 runsc 执行；普通 Python 和网络 socket 无法绕过执行器。
- 未审核镜像、非法路径、篡改摘要、过期 grant、旧 epoch、跨租户资源全部拒绝。
- `--network=none` 下原生联网失败；仅经 SDK 的批准 HTTPS GET/HEAD 可通过，私网 DNS、重定向和次数超额均失败。当前受控网关要求服务返回未压缩响应，不支持透明 TCP 代理、Cookie 或授权头转发。
- 用户脚本无法读取其他任务、平台秘密、宿主目录或 Docker Socket。
- CPU、内存、进程、输出和时长限制实测；超时容器停止并清理，不留下后台用户进程。
- broker 故障或 finish ACK 失败后，操作保持 unknown，不自动重复执行。
- stderr/stdout 经平台脱敏和资产权限处理；显式产物通过 MinIO 私有对象上传和当前 owner 鉴权下载，上传失败不能显示“已归档”。

以上需由实际 Linux/控制面集成证据勾选，当前本地 Python 测试不能替代。

## 本机隔离数据库/对象存储验收

新增 `tests/integration/agent-sandbox.test.ts`。仅接受显式 `AI_STUDIO_ENV_FILE` 且 MySQL、MinIO 都是 localhost 的测试配置；默认项目 `.env.test` 不会被该测试自动采用。

```sh
AI_STUDIO_ENV_FILE=.env.agent-test pnpm exec vitest run tests/integration/agent-sandbox.test.ts
```

测试创建独立随机租户、用户和空间，逐项验证批准权限、幂等导入、冻结编译、并发 claim、事件重放、旧 epoch、私有产物、终态和撤销；清理仅限本测试明确记录的资源。当前本机 Docker Desktop 还需要完成系统授权，因此此数据库/MinIO 测试标为 BLOCKED，不得将受控 HTTP 测试作为其通过证据。
