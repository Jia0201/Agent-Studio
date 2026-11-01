# 20260927 Runtime 增量记录

## 已实现

- 冻结成员允许携带 `allowTargets`、`executionPolicy`、`contextPolicy`；缺省策略保持旧配置可读，禁止未知成员、自循环、重复目标和子成员递归委派。
- 主从模板不再“主管计划后静态启动所有成员”。主 Agent 的 AgentScope Toolkit 注册 `delegate_to_member`，只有实际模型工具调用触发被授权子 Agent；结果进入主管下一轮上下文。
- 委派生成真实 requested/completed/failed 事件，保留目标、主管、操作 ID。子成员失败时整次运行失败，不因主管随后产生文本而伪装成功。未选择成员不请求模型、不写新检查点。
- 最大轮次映射 AgentScope `ReActConfig.max_iters`；成员总超时独立于模型 HTTP 超时；超时与用户停止分开，保留已生成文本，不自动重试收费调用。
- 上下文策略映射框架 `ContextConfig`。触发比例上限 0.9、保留比例低于触发比例；压缩失败不静默截断。middleware 只观察框架真实状态变化，没有自建上下文裁剪器。
- 最终 HTTP 请求标记 `purpose=reply/context_compression`；原始 usage 同样标记用途。新增非流式 JSON 响应 usage 捕获，覆盖压缩辅助请求，未返回字段不伪造。

## 实际验证

`cd apps/agent-runtime && .venv/bin/python -m pytest -q`：39 项通过，包含新增正式 HTTP Runtime + 受控模型的按需委派、失败、超时，以及策略构造、真实框架压缩和 Toolkit → 沙箱 HTTP → 下一轮模型测试。

`ruff check` 针对本批 Runtime 代码：通过。仅存在已安装 Starlette TestClient 的弃用警告，未放宽断言或跳过失败测试。

本地 HTTP 模型与控制面使用测试传输，因此这些结果证明 **正式 Runtime 代码和 AgentScope 框架协作**，不等于 MySQL/BullMQ 全链路、真实厂商 Live 或 Docker 部署通过。

## 沙箱边界

新增 `apps/skill-sandbox` 严格 gVisor 执行器和受控只读 HTTPS 网关。第二批补上正式 Drizzle/MySQL 操作授权、固定包清单、MinIO 私有包/结果/产物及 API；当前 instruction-only Skill 保留原路径。

具体包括：

- `0017_agent_sandbox` 增量迁移：策略版本、Skill 包、执行账本、事件、私有对象意图五张表；没有删除旧数据。
- 平台管理员审批不可变镜像及网络策略，普通用户只能选择已审批版本。完整 Skill 包先在 MinIO 成功写入，再发布现有资源版本；manifest 摘要保护指令、包摘要和策略绑定。
- 执行前、claim、事件和finish逐次核验租户、当前成员资格、owner、冻结Skill、Run epoch及过期时间。未确认租户的旧空间不开放新脚本执行，但原指令型 Skill 不回归。
- 通用操作账本与沙箱执行同事务创建。同操作只派发一次；已领取/结果未知的任务不自动重新运行，过期未决查询收敛为unknown。
- 框架 Toolkit 实际产生工具调用后，Python Runtime 才请求平台执行；不在 API 或 Agent Runtime 宿主加载运行用户 Python。
- 事件连续序号和源 ID 去重；stdout/stderr 单独归档，产物显式上传且仅所有者鉴权下载，不暴露 MinIO 公网 URL。
- 私有包 GET 可供真实编辑器读取/导出；当前新增包创建独立 Skill，尚无原资源的 CAS 版本更新接口。

沙箱 Python 安全测试 **23 项通过**；新增 TS 单元 **16 项通过**、HTTP 合同 **3 项通过**（实际 Python broker → Fastify HTTP，明确使用受控引擎和内存账本测试替身）。`pnpm typecheck`、本批 ESLint 与 Ruff 均通过。

### 安全集成收尾（同日后续）

在保留上批测试记录的基础上，修复并验证：

- 私有执行结果、产物下载及导入/执行幂等重放必须同时匹配冻结租户、工作空间与 owner；空间改归其他租户后不隐式转移历史脚本资产。结果引用另外校验父执行与资产用途。
- 内部请求必须使用完整 Bearer 头；所有沙箱 API 响应禁止缓存，不回显内部异常或授权内容。
- 执行器只接受真正名为 `runsc` 的运行路径，兼顾 `--network=host` 和拆分的 `--network host` 拒绝；镜像声明 `VOLUME` 时拒绝，防止额外匿名可写卷绕过只读根和临时目录配额。
- 网关取得平台持久事件确认后才外呼；只接受未压缩响应并按原始字节限额读取，禁止在大小检查前自动解压。既有地址钉住、重定向拒绝、默认无网络逻辑不变。
- 只读复核了编译器到 `validateSandboxResource` 的连接、冻结 manifest 摘要、private MinIO 字节校验与 Run 身份/epoch；未运行连接数据库的集成测试。

收尾实测：Agent Runtime Python **39 passed**、沙箱 Python **35 passed**；TS sandbox 单元 **17 passed**、HTTP 合同 **3 passed**；`pnpm typecheck` 与相关 ESLint/Ruff 通过。HTTP 合同使用本机监听与显式受控引擎/账本；本次安全收尾没有连接现有 MySQL、Redis、MinIO 或真实厂商，没有启动 Docker/runsc。这些不是 Linux 安全隔离或私有桶策略验收。

已补真实 `tests/integration/agent-sandbox.test.ts`，要求显式 localhost MySQL/MinIO 测试配置；本机 Docker Desktop 需要系统授权，该测试本分工尚未运行。本分工仅生成迁移文件、没有执行迁移；全局执行曾进入外部迁移路径的情况，以总集成 `IMPLEMENTATION-20260927.md` 与 `TEST-ISOLATION-20260927.md` 的记录为准，不能据本分工结果推断全局没有数据库访问。

Linux runsc 实际执行、跨任务隔离、真实数据库/对象存储归档和故障恢复仍未验收。不可因此将 AT-05 或 AT-08 标整体 PASS。

## 尚未完成

- 包编辑 CAS 新版本与 ZIP 导入/导出；本批 API 支持完整 JSON 文件清单并作为独立资源导入。
- Linux 环境实际 runsc 部署、资源限制及网络绕行攻击验证。
- 超过 256 KiB 的检查点 MinIO 归档；当前明确拒绝，不静默截断。
- 更多 Agent 模型协议适配与写操作 MCP；保留现有 OpenAI Chat、只读 MCP 和记忆 CAS 路径。
- Live 厂商及完整 SQL/队列/浏览器部署验收，需由总集成按实际环境补齐证据。
