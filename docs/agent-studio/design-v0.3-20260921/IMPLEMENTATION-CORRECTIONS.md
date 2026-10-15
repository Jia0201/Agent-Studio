# 实施前置修正与合同冻结要求

2026-09-22。此文件将源码审计结果转为开发规则，不代表DDL/接口或故障测试已经实现。与旧METADATA冲突的部分以本文件为准；WP-00须同步修订原文和关系图，WP-01产出物理schema。

## C1 草稿与发布共用不可变执行版本

采用已有 `agent_application_versions` 承载调试与发布均可引用的不可变定义，避免再造一套内容相同的 execution_specs 表。发布资格由发布记录和验证结果表达，不把“能运行的版本”限制为“已经发布”。

- draft保存可编辑正文及revision，使用CAS。
- compile在权限、模型、资源和编排校验通过后生成版本＋member/binding投影；同一数据库事务写入，正文不可原地修改。
- 平台管理的Run必须有非空application_version_id；source_draft_revision只用于追溯。外部Run按独立来源合同校验，不能强制伪造平台编译版本。
- 版本hash覆盖规范化定义、固定的资源/模型合同引用、编译器schema版本；若复用同hash版本，仍需重新校验当前授权和资源可用性。实际每次Run的动态请求、历史、记忆取用另记快照。
- model_call引用同版本下的model_binding，服务端验证run→version→member→binding关系，不接受任意UUID拼接。
- release引用经过校验的版本和镜像；运行中、已发布版本不随draft更新。

必测：未发布首次调试、同时保存和运行、内容不变重复编译、权限撤销后复用、旧Run对照新草稿。

## C2 Agent归档入口与现有资产兼容

证据：`studio/packages/domain/assets.ts`的allowed/put目前仅面向媒体，不能直接接收JSON/Markdown/ZIP。

- 保留旧媒体API行为；新增内部用途限定的Agent归档接口，共用对象存储、状态机、账号配额和审计。
- 合同列明 purpose→category→编码/MIME→结构校验→字节/文件限制→下载策略，禁止任意category/MIME透传。
- JSON/JSONL按schema校验；文本按UTF-8/长度校验；Skill包校验路径、软链接、解压上限和文件数，禁止自动安装或执行。
- 非媒体默认attachment或安全文本读取；不将用户HTML/SVG直接同源inline渲染。检查点采用受控格式，拒绝任意pickle等不可信对象反序列化。
- 归档重试、对账、下载均沿用同一用途合同，不能重试时又调用旧媒体put。
- asset引用与删除遵守同一锁协议：添加引用前锁asset并确认ready/nondeleted；删除时锁asset、检查所有活动引用/保留规则后标记deleting，再释放事务做外部删除。不能先检查、后无锁挂引用。
- 下载先验证应用资源grant，再由服务端解析真实account/session调用AssetStore；禁止信任客户端自填归属。

必测：JSON/文本/包归档及重试、恶意包、引用与删除竞争、跨账号读取、旧图片/视频/头像回归。

## C3 Agent产物幂等身份

证据：`assets.ts:reserveRemote`使用attemptId＋name＋parentAssetId；Agent不应填写假的旧attemptId。

- 增加用途明确的Agent产物/上传意图记录，其唯一范围包含workspace、owner、run或resource_version、生产操作ID、output_key。
- 运行产物的生产操作ID来自模型调用/工具操作账本；资源包来自资源修订和上传意图，禁止用文件名当唯一身份。
- 同键同请求摘要返回原状态，同键不同摘要返回409。重复回传不得重写ready对象；内容hash变化必须可解释为新版本或冲突。
- 不修改旧模型键含义；新命名空间防止与legacy键碰撞。
- 关系字段和最终唯一索引由WP-01确定到具体DDL，不能仅把上述内容塞入无约束JSON。

必测：两账号/两Run同名、同操作重放、相同键不同内容、上传失败重试、不引用旧attempt。

## C4 事件可重放顺序

agent_events主键不是可靠提交游标。新增每Run的event_sequence与next_event_sequence（具体列名可统一调整）：

1. 内部接收先验证来源身份、scope、epoch与schema。
2. 事务锁定Run/序列行，按稳定source_event_id去重并校验重复payload一致性。
3. 只给新事件分配连续sequence；写事件和状态投影，同事务推进游标并提交。
4. 提交后才发送Redis唤醒；Redis失败不回滚已提交事件，SSE可回查。
5. SSE按(run_id,event_sequence)补读；sequence对外为字符串。source_seq与occurred_at保留来源顺序/时间，不能取代提交序列。

事务不做模型/MinIO网络调用。批量大小、最大payload、源缺口、迟到事件、终态后的观测补报规则须写进事件合同。终态不能因迟到非终态被覆盖，观测完整性与业务状态分别记录。

必测：并发提交、事务回滚、重复批次、通知丢失、断线补读、迟到事件和终态竞态。

## C5 接管、取消、业务副作用

只增加lease_epoch列不能保证可靠执行。

- 控制面MySQL是执行授权的唯一事实源；claim使用条件更新递增epoch并记录lease_holder、expires_at、runtime_execution_id。
- dispatch_revision定义为调度启动代次，同代次重发必须映射同一个持久执行身份；接管/恢复是否启动新代次由对账结果决定，不能HTTP超时就加一。
- Runtime接受启动前通过内部API原子登记执行身份；重复启动不能在重启后变成新任务。心跳由Runtime确认实际活跃，经内部API续租；Worker负责分发和失联对账，不凭“进程活着”无限延长死任务。
- 续租、进度状态、记忆提交、终态和新业务操作携带epoch；旧持有者的状态写入被拒绝。旧执行迟到结果走专门对账记录，不假冒当前执行或直接丢失上游结果证据。
- 外部副作用使用稳定operation_id、请求hash、上游幂等键/请求ID和持久状态账本；接管后不能为同一操作生成新业务幂等键。
- 明确prepared/submitted/succeeded/failed/unknown等操作状态及允许转换；数据库事务不能包住第三方网络调用。unknown先核对，不自动重做。
- cancel_requested不是cancelled；已发出的模型/工具请求不能承诺撤销。暂停/恢复仅对实测安全边界开放。

无上游幂等或查询能力时，不承诺第三方副作用exactly-once。故障重跑优先只读操作；写操作未知时停止自动推进并给出可核对证据。

## C6 模型和记忆适配不是仅改数据库

- 每类模型操作只选一个网络请求及重试负责方。WP-00验证后锁定adapter矩阵；避免Node/Python双重重试和重复计量。
- 不能把旧执行器支持tools字段等同于已支持多轮assistant tool_calls/tool_result完整往返。fixture必须覆盖真实协议的请求与响应结构。
- 温度等参数继承/省略/自定义沿用现有合同；0/false不被抹去；系统提示词清空单独定义。能力未知明确不支持/未验证，不一律开放top-k。
- AgentScope负责运行机制；MySQL/MinIO记忆、检查点持久适配由平台实现。WP-00必须给出锁定版本下的实际扩展点、序列化边界和最小验证。
- 一个model_call记录一次网络尝试，usage按唯一来源统计；若委托旧attempt，新记录只引用，不重复累计。

## G0必须产出的唯一合同包

建议由集成负责人放在仓库 `docs/agent-studio/implementation/`（**计划位置，当前未创建**），合同schema/fixtures放 `packages/contracts/agent/`（计划位置）。

1. `DECISIONS.md`：Python/框架版本、服务包装方式、逐操作模型adapter、记忆/恢复策略、非目标及验证证据。
2. `DATA-DICTIONARY.md`：物理表/列、关联、索引、状态机、所有权、保留与删除规则；草稿和发布使用C1。
3. `API-CONTRACTS.md`及机器可读schema：外部Web/发布/增强上报与内部Runtime接口分域，认证、幂等、错误码、CAS、分页、SSE恢复语义。
4. `EVENT-CONTRACTS.md`及fixture：字段、事件族、sequence、来源与完整性、批次确认/重试、终态协议。
5. `EXECUTION-PROTOCOL.md`：启动、领取、心跳、取消、接管、运行身份、工具意图和检查点时序。
6. `MIGRATION-PLAN.md`：已有schema核对、增量DDL、执行前检查、数据兼容、迁移锁、失败恢复和备份要求。
7. `CONFIG-DEPLOYMENT.md`：服务端口和内网边界、完整配置项默认/必填规则、现有三种基础设施接入、密钥传递、容量与保留期待决项。

内部API至少覆盖：领取/登记执行、取得冻结定义、范围限定资源读取、事件批次、心跳、运行结束、取消状态、记忆CAS、资产意图/提交、检查点、安全工具操作登记。具体路径在此阶段一次冻结，不让实现端分别发明。

连接凭据采用现有加密组件加独立的连接secret记录/引用，历史版本不得包含明文。加密密钥注入沿用现有机制；不把“ciphertext或secret_ref”留为两个互不兼容实现。Runtime仅在有grant且确需直连时取得最小凭据，不允许枚举全部厂商密钥，日志和事件必须脱敏。

同会话单活跃根Run采用事务锁会话行＋active_run_id（或等价原子占位）；忙时明确409，本交接首版不隐式会话排队。结束/接管清理必须条件匹配当前run，避免释放他人占位。

完成标准：各工作包负责人能用同一组fixture解释第一次草稿运行、发布调用、两成员并行、断线重连、Runtime接管、资产失败恢复；所有跨服务字段有唯一含义。未完成不能把G0标为PASS。
