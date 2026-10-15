# G0 技术决策与验证证据

## 最新执行纠偏

先执行 [AgentScope底座落地修改令](AGENTSCOPE-CORE-CORRECTION.md)。原React/Fastify/Node与存储分工保留；不采用“替换为AgentScope原生控制面”的已撤回建议。当前依赖/测试/准入骨架不等于底座接通，下一批按R0～R5打通正式AgentScope执行，以AT-01～08分别验收。以下历史局部证据不升级为生产链路通过。

合同版本：`agent-contract/0.1.0`。状态：局部合同冻结；2026-09-22 复核发现完整内部 API 机器 schema 仍缺，G0 全量状态以 `G0-STATUS.md` 为准。后续变更必须更新 schema 版本、fixture 与本文件。

## 已冻结决定

1. **执行语言与框架**：Runtime 使用 Python 3.12.14，AgentScope 精确版本 2.0.8。部署锁文件由 WP-04 生成；不得无记录切换 Java 或自研 ReAct。
2. **服务边界**：React 只发命令/读投影；Fastify 是唯一控制面；Node Worker 负责 outbox、claim、对账；Python Runtime 只通过受保护内部 HTTP API 获取冻结定义、上报事件和访问受限资源。
3. **数据库权限**：Python Runtime 默认不持有 MySQL、Redis、MinIO 管理凭据。业务事实先持久化 MySQL，再发 Redis 唤醒。
4. **不可变版本**：平台管理的调试 Run 和发布 Run 均引用非空 `agent_application_versions.id`。草稿先 compile；`source_draft_revision` 仅追溯。
5. **模型调用唯一负责方**：
   - Agent 文本/视觉、完整 tool-call/tool-result 往返：Python AgentScope adapter 负责单次网络调用及重试；平台按 grant 下发单模型、单操作的最小解析配置和短期秘密。
   - 图像、音频、视频、Embedding、Rerank：继续由 Node `model-executor` 负责；Runtime 通过平台受控工具接口调用，不再次重试厂商请求。
   - 同一次网络尝试只能产生一个 `agent_model_call` 权威 usage 来源；若委托旧 attempt，仅保存关联，不重复计量。
6. **记忆**：首版采用平台 MySQL（元数据/小正文）+ MinIO（大正文）适配器，经内部 API 接入 AgentScope middleware；不把 Mem0/ReMe 设为必需服务。
7. **恢复**：仅承诺已持久化安全边界的恢复。活跃 socket、生成器、未知第三方写操作不做任意 token 级恢复；检查点记录 `resumability`。
8. **资产**：复用私有 `studio` 桶和现有对象路径；新增用途白名单与 `agent_asset_links`，不伪造旧 `attempt_id`。
9. **事件**：每 Run 的 `event_sequence` 是唯一提交游标，对外编码为十进制字符串；Redis 通知不参与事实排序。
10. **同会话并发**：首版一个 agent session 只允许一个活跃根 Run，事务占位冲突返回 409，不隐式排队。

## AgentScope 最小验证矩阵

| 项目 | 状态 | 证据/限制 |
|---|---|---|
| 本地源码版本 | PASS | `_version.py` 为 2.0.8；`pyproject.toml` 要求 Python >=3.11 |
| 系统 Python 包入口 | PASS（有限） | Python 3.13.2 可读取 `agentscope.__version__`；未安装 pydantic 等运行依赖 |
| 首轮测试尝试 | FAIL（环境） | 六个 unittest 均在导入阶段失败：`ModuleNotFoundError: pydantic`，无功能断言执行 |
| Python 3.12.14 隔离环境 | PASS（安装） | `/tmp` venv 可导入本地 2.0.8 与 pydantic；未修改 Studio 仓库 |
| 六项框架 Mock 测试 | PASS | `apps/agent-runtime/VERIFICATION.md`；锁定 service 依赖后 10 项测试通过，其中六项为强制 AgentScope Mock |
| model→tool→result→下一轮 | PASS（Mock） | 两次模型边界调用并断言 tool result 进入下一轮 |
| Skill 加载/函数 schema | PASS（Mock） | `LocalSkillLoader` 与 Toolkit 指令装载通过，未执行任意脚本 |
| 压缩辅助调用及 usage | PASS（Mock） | 辅助调用与 token/cache usage 均有独立断言 |
| 记忆注入 | PASS（Mock） | workspace/owner/member scope 隔离通过；生产仍使用平台适配器 |
| 取消/中断 | PASS（Mock） | 等待中的本地模型仅调用一次并进入 interrupted |
| 两成员边界 | PASS（Mock） | 模型、提示词和输入隔离通过；完整多模型 Live 不在 G0 内 |
| 本轮重新执行 | PASS（Mock/本地合同） | `uv run --frozen pytest -q` 15 passed；Python fixture PASS；与真实控制面持久握手不同 |
| 任意 token 检查点恢复 | UNSUPPORTED | 仅安全边界检查点，必须由 WP-04/06 再验证 |
| Live 模型/工具 | BLOCKED | 缺本轮明确凭据、操作和预算授权 |

## AgentScope 接口边界

### 2026-09-22 两个本地仓库与项目服务身份复核

本轮只读比较本地 README、pyproject、版本文件和 Git HEAD；未修改、安装或更新两个上游源码仓库，也未在线核验其当前仓库状态。

| 对象 | 本地证据 | 当前决定 |
|---|---|---|
| 上游 AgentScope 框架 | `/Users/ahs/project/Agents/agentScope/agentscope`；HEAD `5ff52f877de12d66a30d55af279dd4f42b1590f3`；包名 `agentscope`，`_version.py=2.0.8`，Python `>=3.11` | 本项目执行底座；使用框架 Agent、Toolkit、Skill/上下文扩展，不自研 ReAct |
| 上游独立 Runtime 项目 | `/Users/ahs/project/Agents/agentScope/agentscope-runtime`；HEAD `22072fd7075ce0c6f43cb39509d6a14b0e60ddb5`；包名 `agentscope-runtime`，版本 `1.1.6.post2`，Python `>=3.10` | 暂不作为必需依赖；不能因名称带 Runtime 就默认同时安装 |
| AI Studio 自有执行服务 | 本仓库 `apps/agent-runtime`；包名 `ai-studio-agent-runtime`，版本 `0.1.0`，Python `==3.12.*` | 平台的 HTTP/授权/事件适配外壳；目标是包装真实 AgentScope 执行，不是另一套 Agent 框架 |

两份上游仓库本次 `git status --short` 均为空。当前应用 `pyproject.toml` 精确指定 `agentscope[service]==2.0.8`，`uv.lock` 使用 PyPI 工件及哈希，**不是**对上面本地 Git checkout 的 editable/path 安装。隔离 `.venv` 只读检查确认 distribution 与 module 均为 2.0.8，导入路径在 site-packages；`agentscope-runtime` 未安装。本地源码和锁包的版本号一致，但没有逐文件证明内容与 Git commit 相同，不能将本地 HEAD 当成已安装工件的构建来源。

独立 Runtime 的该 commit README 顶部有 Archive Notice，称其能力已并入 AgentScope 2.0，并推荐迁移；这是本地快照中的维护者说明，不代表本次已查询远端仓库归档状态，更不等于所有相关能力已在 AI Studio 验证。其 pyproject 还直接引入 docker、redis、kubernetes、celery 等部署依赖。AgentScope 主库已提供可选 `service` extra（FastAPI/Uvicorn/apscheduler/ag-ui-protocol），README 也描述框架服务入口。当前采用必要的主库 extra 与薄服务包装，可保持已有 Fastify 控制面、Node/BullMQ 调度及 MySQL/MinIO 所有权合同，避免无证据地引入第二套控制面与调度持久化。

### 测试与正式 HTTP 路径的区别

- 最小测试 `tests/test_agentscope_minimum.py` 实际构造 `agentscope.agent.Agent`、`Toolkit`、`LocalSkillLoader`，调用 `Agent.reply/reply_stream/compress_context`。模型使用本地 MockModel/BlockingModel，工具使用受控 EchoTool；证明框架扩展入口和本地往返，不能证明真实厂商/生产记忆接通。
- AgentScope 2.0 本地 README 与本项目测试使用的类名是 `Agent`；独立 Runtime 旧 README 示例使用 `ReActAgent`。不能将旧示例类名当作2.0生产代码已经调用的证据。
- 正式 `app.py` 的执行端点目前仅调用 `ExecutionRegistry.admit`；`runtime.py` 是进程内登记表，没有调用 `Agent.reply`、`ReActAgent` 或模型网络请求。HTTP 204、健康状态、测试实例成功都不表示真实生产 Agent 已运行。
- WP-04 尚需把平台冻结版本编译为真实 AgentScope 对象，经已授权模型/工具适配器执行，并接通持久身份、epoch、事件、资产与记忆；不允许用自研循环填补这一缺口。

### 独立 agentscope-runtime 的后续评估门槛

只有发现主库锁定版本无法满足的明确需求时再评估：

1. 列出需要的具体能力（例如某个部署适配或受限沙箱），核对主库2.0已集成入口、独立库当前维护状态及兼容版本，不把README宣传当实测。
2. 证明与2.0.8的Agent/工具/事件接口兼容、错误与取消语义一致；完整模型→工具→结果→下一轮和多成员验证仍需复跑。
3. 确定不复制用户/目录/配置/Run事实源，不引入竞争的队列重试或第二套可写持久化；Fastify仍为授权事实入口。
4. 评估依赖锁、许可证、镜像、网络、文件/脚本隔离与运维成本；不得默认安装Docker、挂Docker socket或给服务存储管理密钥。
5. 先形成带测试证据的技术决定，再变更明确版本依赖；缺口或不兼容时继续保留“未支持”，不伪造已完成。

- 平台定义编译为受控构造参数，不允许 definition JSON 携带 Python import/eval。
- 最终请求采集点必须位于 AgentScope 模型 adapter 发送前；仅记录 UI 参数或内部 Msg 不算实际请求。
- AgentScope 原生事件先映射到 `agent-contract/0.1.0`，再提交平台；框架内部类名不成为永久 API。
- Runtime 的内存状态和框架 session 不是平台历史主数据；消息、事件、操作和检查点以平台合同为准。

## 非目标

- 本阶段不实现 WP-01～WP-12，不声称可部署。
- 不新增向量库、商业租户、审批中心或第二套厂商目录。
- 不承诺上游业务副作用 exactly-once；`unknown` 必须先对账。
