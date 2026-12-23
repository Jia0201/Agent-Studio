# 三引擎会话存储和 Redis

后续变更见[三套底座的原生会话格式与 Redis 恢复缓存](2026-12-23-native-session-storage.md)。下文记录 12 月 16 日的实现和当时的验证结果。

## 迁移顺序

1. 仅新增执行网关专库 `studio_runtime_test`。核对 MySQL 8.0、环境、连接身份、库及目标账号不存在，若重名停止。新库没有历史表可备份。切换前保留原预览制品及私密配置，已有平台、官方服务、观测和评测表均不改写。后续升级此库需在排空写入后做加密一致性备份、隔离恢复和游标核对。
2. 使用独立建库身份在空库运行 [schema.sql](../../studio-agent-java/src/main/resources/db/runtime/schema.sql)，不在业务启动时建表。为当前可信来源配置独立运行账号，要求 TLS，对七张表授予 SELECT、INSERT，仅对 runtime_session、runtime_run、runtime_checkpoint 和 runtime_compaction_policy 另授 UPDATE。保留独立 AES-256 密钥和唯一节点号。生产远程直连要求校验服务器身份，测试专库的连接条件见[部署说明](../../studio-deploy/BACKENDS.md)。
3. 验证专库七张表、权限、会话加密、合成消息、重复派发、失败回退、游标续读、空闲回收和重建网关续聊。验收完成后再替换网关。停旧进程会丢失其仅存于内存的上下文，不能将旧 ID 或派发回执当作可恢复的消息。先排空旧会话，无法恢复的历史不自动重放。
4. 回退时阻止新建会话，排空并停止新实例，保留专库和密钥，恢复原配置和制品。旧制品不能续接已落库的新会话，需恢复新实例后按原引擎读取。Redis 通知失效时查询 MySQL 游标，不因缓存故障改变事件、权限或重发操作。

## 消息与当前上下文分开读取

新装包含五张会话表和两张[对话压缩钩子表](2026-12-22-context-compaction-hook.md)。已有五表的库只需安装钩子增量。先期三表测试库只有受控消息。停止写入后，先加密备份原三表并复核行数，执行 [增量安装](../../studio-agent-java/src/main/resources/db/runtime/upgrade-messages-checkpoints.sql)，将消息事件索引和当前恢复点填入新表。对两张新增表授 SELECT、INSERT，对 runtime_checkpoint 另授 UPDATE。保留旧表、原始 ID 和既有行。执行 [四项关联核对](../../studio-agent-java/src/main/resources/db/runtime/verify-messages-checkpoints.sql) 均为零后才允许新服务写入。DDL 独立提交，失败停止并核查。未开始新写入可直接切回原制品，已有新写入需停写，将当前恢复点核对并回填旧列后再回退。

runtime_message 按会话和顺序号索引用户及智能体消息，正文仅随事件加密保存在 runtime_event。事件还包含部分流式片段、工具事件和运行状态。runtime_checkpoint 每会话保留最近成功的原生状态。该状态用于续聊，用户查看历史不依赖压缩后的模型输入。未决操作保留运行号，不在重启后自动重试。

## 每次对话保留哪些内容

平台的 `studio_agent_session` 负责列表、所有者和版本路由。网关的五张核心会话表各有职责。runtime_session 固定租户、空间、用户、会话和底座版本，runtime_run 记录各轮受理与去重。消息、事件和恢复点按上节分开读取。[游标、分页和压缩参数](../../studio-contracts/docs/execution-isolation-v1.md)有独立约束。Redis 负责通知和部分热点查询缓存。进程执行一轮时需要工作内存，30 分钟空闲回收只影响热对象。成功终态和新恢复点同事务提交，失败或取消保留前一次成功状态。未决运行不自动重放。

| 路径 | 下一轮从哪里恢复 | 记忆边界 |
| --- | --- | --- |
| AgentScope 完整 Service 2.0.5 | 官方 [Service](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-service/README.md) 在 PostgreSQL 中管理会话及执行状态。平台保存关联，不生成另一份网关恢复点。 | 现有平台支持按条件装配固定只读记忆。发布资源可能被多名用户使用，不允许写入私人内容。 |
| AgentScope Harness 2.0.5 | 网关保存 SDK 消息和滚动摘要。由 Harness 处理压缩。 | [原生工作区](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/en/docs/harness/workspace.md)区分会话状态和用户长期记忆。网关未启用个人工作区跨会话写入。 |
| Google ADK Java 1.16.0 | 通过 SDK 还原事件、状态增量和压缩事件，Runner 用原生摘要构造输入。 | [MemoryService](https://adk.dev/sessions/memory/) 是独立的长期记忆能力，未为网关接通个人记忆库。 |
| Pi Coding Agent 1.10.0 | Pi 原生格式为 [JSONL 会话树](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/session-format.md)。网关加密保存条目、叶节点和压缩记录，交给 SessionManager 恢复当前分支。 | 不共享本机目录，不把会话树用作跨会话用户档案。Node 每轮冷启动存在额外耗时。 |

### 跨会话记忆建议，尚未启用

同一个人新开会话从空的短期上下文开始。可选长期记忆建议限定到租户、空间、经验证的用户主体和稳定 Agent ID。渠道身份还需校验应用与客户绑定，匿名访客不按显示名或设备合并。修订号用于追溯来源。更换底座时不能反序列化另一底座的恢复点。

让底座在授权范围内读写其原生记忆。平台控制用户同意、来源消息、有效期、查看、纠正、删除及缓存失效。用户明确要求长期保留的偏好才纳入，历史摘要、工具授权和 Debug 内容不自动成为个人记忆。撤销后禁止再次召回或从旧摘要重建。当前未建跨用户共享记忆库。

## 容量与观测

一条会话有多轮运行，每轮可能有不同尝试和 Trace。按会话、运行和尝试关联实际观测标识。五张表未增加会话级 trace_id。观测导出依赖有效授权、连续事件及 15 分钟窗口，不能承诺历史运行都有 Trace。现有事件仍有流式片段和诊断负担。后续应在观测确认接收、满足断线续读窗口后，再单独归档冗余诊断内容。必须保留消息引用的事件、幂等记录及恢复材料。当前未自动清理。

按每天 10 万轮、每轮两条各 2 KiB 消息计算，30 天 600 万条，正文约 11.44 GiB，另计索引、加密、事件、日志、备份和副本。若恢复点平均 512 KiB，每天仅覆盖写入就有约 48.83 GiB 应用数据量。实际磁盘增量和峰值吞吐需实测。执行[聚合统计](../../studio-agent-java/src/main/resources/db/runtime/inspect-history-size.sql)宜选低峰或只读副本。

恢复点有 4 MiB 和 4096 条目边界。模型输入压缩之后，Pi 会话树和 ADK 事件仍可能增长。超限保留上次成功状态，不能承诺无限轮次。下一步应按底座原生事件增量持久化和活动分支游标恢复，保留摘要边界，避免每轮重写整棵树。验收应覆盖长会话、热点用户、分支恢复、跨租户拒绝、故障切换和撤销记忆。

## 2026-12-16 验证

隔离构建使用 JDK 23、Maven 3.9.11、Node 24.18。运行复验仅使用专用测试库。先在进程外为 STUDIO_TEST_GATEWAY_MYSQL_FILE、STUDIO_TEST_GATEWAY_REDIS_FILE 设置独立私密配置路径，未传入时测试使用本地夹具。运行库结构须事先安装。下列命令在仓库根目录执行。

```sh
(cd studio-agent-java/pi-native && npm ci --ignore-scripts --no-audit --no-fund && npm test)
export STUDIO_TEST_PI_NODE="$(command -v node)"
export STUDIO_TEST_PI_SDK_DIR="$PWD/studio-agent-java/pi-native"
./mvnw -pl studio-agent-java -am package
./mvnw -pl studio-platform-java -am package
(cd studio-contracts && npm test)
(cd studio-web && pnpm build && pnpm test:unit --maxWorkers=2)
```

- 网关工程 155 项通过，含 [GatewayResumeTest](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/GatewayResumeTest.java) 的三底座空闲回收、重建注册表后续聊和 ADK 压缩用例。模型响应与工具均受控。ADK 第三轮请求包含摘要，原始历史保留，新会话不带入旧内容。
- 云端隔离 MySQL 8.0、Redis 实测，14 个会话、40 次运行、80 条消息、370 条事件、14 个恢复点。未决运行与四项关联差异均为零。独立 JAR 已检查健康状态后停止。此样本不用于推断生产容量。
- 平台本轮定向 67 项、Java 合同 1 项、JS 合同 316 项、Pi 4 项、前端单测 546 项通过。前端类型检查和构建通过。浏览器用受控接口检查 1920、1440、390 三档宽度。以上平台命令为全量复验入口，平台本轮只执行定向用例。
- 包依赖检查仍报告平台 resources 与 execution、网关 model 与 runtime.support 双向引用。基线 6744071 已有相应导入。未验证 Docker、真实厂商、生产容量或共享预览切换。旧进程中的历史没有自动迁入。
