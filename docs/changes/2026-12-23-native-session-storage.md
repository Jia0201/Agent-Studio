# AgentScope、Pi、Google ADK 的上下文存储与恢复

## 2026-12-23 的决定

聊天记录用于展示和查证。底座的会话状态用于下一轮推理。平台沿用会话归属、聊天历史和版本路由，各底座决定如何组织上下文、何时摘要、保留哪部分内容。压缩不会删掉历史消息。跨会话的个人长期记忆需要单独的授权和存储，本次没有开启。

## 锁定版本的原生机制与本次接入

| 底座 | 官方实现 | Studio 默认 execution 模式 |
|---|---|---|
| AgentScope Java 2.0.5 | [AgentState](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/zh/docs/building-blocks/context.md) 由用户和会话标识定位，Harness 默认使用文件。可选择 Redis、MySQL 或 [PostgreSQL 扩展](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-extensions/agentscope-extensions-postgresql/src/main/java/io/agentscope/extensions/postgresql/state/PostgresAgentStateStore.java)。[Harness 负责压缩](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/zh/docs/harness/compaction.md)。 | 直连 Harness 每轮在隔离工作目录使用原生文件存储，向运行库提交可续聊的 AgentState 字段，包括消息、摘要、任务和计划。工作目录和工具授权不会随状态恢复。 |
| Pi Coding Agent 1.10.0 | [SessionManager](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/docs/session-format.md) 用追加式 JSONL 存树。分支通过父节点关联，[压缩条目](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/docs/compaction.md)保存摘要和保留起点。 | 每轮在私有临时目录创建或打开原生文件。提交文件内容、会话 ID 和当前叶节点。下轮由 SDK 重建选中的分支。旧 Pi Java 引擎的存档不能混用。 |
| Google ADK Java 1.16.0 | [Runner](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/runner/Runner.java) 默认使用内存会话服务，按配置压缩事件。[BaseSessionService](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/sessions/BaseSessionService.java) 处理完整事件及状态增量。 | 运行网关实现 [JournalSessionService](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/adk/JournalSessionService.java)，每轮读取和提交 ADK 原生 Session。沿用原标识、事件和已合并的状态，恢复时不重复应用增量。不依赖 Vertex AI。 |

AgentScope 托管 Service 路径继续使用 [JpaAgentStateStore](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-service/service-common/src/main/java/io/agentscope/builder/web/persistence/jpa/JpaAgentStateStore.java)。按[预览配置](../../studio-deploy/preview_environment.py)和[实体定义](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-service/service-common/src/main/java/io/agentscope/builder/web/persistence/jpa/AgentStateEntity.java)，状态表为 PostgreSQL 的 `dp.builder_agent_state`。本次不改变已绑定的执行路径，也不向网关复制托管状态。

## 网关如何续聊

1. [原有会话、消息、事件和检查点表](2026-12-16-runtime-storage.md)保持不变。网关加密本轮原生状态，异步提交 Redis 写入任务，同时在运行库 MySQL 的同一事务中保存回复、成功终态与 `runtime_checkpoint`。每会话只留最近一次成功的恢复点。两种写入的完成顺序没有保证，MySQL 提交决定本轮是否成功。
2. Redis 缓存密文 1800 秒。运行账号在原有通知权限外需对 `<prefix>:runtime:context:1:*` 具备 `GETRANGE`、`SET` 权限。只读缓存不能确认会话归属或提交结果。网关核对 MySQL 中的所有者、序号、加密随机数，并校验密文的认证标签后解密。缓存过期、内容损坏、权限不足或没有命中时，按已提交的数据库记录恢复。MySQL 不可用时不能单凭缓存继续。
3. 失败、取消或未提交的运行不能替换已提交状态。跨节点续聊会检查工具目录对应的序号，操作结果未知时不会自动重发。运行过程中 SDK 仍会占用工作内存。临时文件和 JVM 对象不承担跨进程持久化。
4. 网关单个检查点上限为 4 MiB，条目上限为 4096。Pi 的整棵树和 ADK 的历史事件可能随轮数增长，原生压缩主要缩短发给模型的输入。达到限制时保留上一成功状态，不静默截断或重新执行。

## 升级和验证

新代码兼容同引擎旧消息数组或 Pi 的旧 entries，读取后在下一轮成功时写入新格式。升级前排空旧网关和工作进程，保留原制品和对应的加密恢复点。旧进程无法读取新格式，避免混合写入。回退前停写并核对运行记录和恢复点版本，不能直接覆盖已完成的新轮次。

本地使用受控模型和隔离数据库测试重启续聊、跨节点切换、工具调用不重放、压缩与状态增量、旧会话升级和无效缓存回退。

### 云端测试实例联调

运行网关按测试环境配置直连 MySQL 8 和 Redis 7.2。MySQL 使用 TLS，七张运行表齐全。Redis 测试端口使用明文传输，仅限显式允许的测试配置，不能沿用到生产。网关连接池、Redis 跨实例通知和专用账号的读写已实测。修复了 `GatewayResumeTest` 未传入 `STUDIO_ENV` 的问题，测试直连仍需要显式指定 `test` 和两个私密配置文件。

原运行账号只有通知和连通性检查权限。按 [Redis ACL 选择器](https://redis.io/docs/latest/commands/acl-setuser/)增加仅限运行上下文前缀的 `GETRANGE`、`SET`，单独持久化该账号规则。用 [ACL DRYRUN](https://redis.io/docs/latest/commands/acl-dryrun/) 验证删除、写平台缓存、读取其他前缀和向其他频道发布均被拒绝。未修改平台账号或重启 Redis。回退时仅移除此选择器和配置中对应的授权片段，保留账号、密码和通知权限。

每组分别使用 AgentScope Harness、Pi 和 Google ADK 执行三轮。第一轮调用一次只读工具，第二轮模拟网关空闲 31 分钟后恢复，第三轮重建网关再恢复。每个会话核对 3 次运行、6 条消息、28 个事件和 1 个检查点，历史顺序、一致性、拒绝其他用户与工具不重放均通过。

| 场景 | 三套底座共六次续聊 |
|---|---|
| 调整前，Redis 上下文读写被拒 | 六次均通过 MySQL 恢复 |
| 调整后，正常缓存 | 六次读回的缓存密文均匹配上轮写入 |
| 第二轮后将本轮测试键提前设为过期 | 三次命中，三次重建后从 MySQL 恢复 |

本轮 9 个合成会话共 27 轮，使用受控模型响应和真实底座。每个会话在同一条云端 MySQL 连接的独立外层事务内运行，结束后回滚并核对会话行不存在，测试缓存已过期。该验证覆盖网关实例重建，不涵盖 MySQL 提交后换连接读取、物理机故障转移、托管 AgentScope 的 PostgreSQL 或真实厂商调用。主工程未重启、未部署。
