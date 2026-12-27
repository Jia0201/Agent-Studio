# 三底座上下文与执行可靠性

适用范围为默认 execution 网关。本文更新[团队续聊](2026-12-27-team-conversations.md)和[压缩开关](2026-12-22-context-compaction-hook.md)中的成员压缩、失败处理和运行恢复约定。主智能体继续面向用户。AgentScope Harness、ADK Runner、Pi AgentSession 分别控制模型和工具循环，平台在真实回调处做授权、预算、证据检查和取消。未增加长期记忆、共享文件系统或首页协作开关。

## 模型和成员上下文

- 导入聊天模型时复用已授权的模型列表，按确切的模型标识和路由匹配。读取正整数窗口字段。同一返回中有多个不同上限时取小值。只报告输入上限的模型以该值作为保守边界。管理员可在模型部署中维护 `contextWindow`，已有版本不自动改写。模型输出上限不代表上下文容量。
- 同一模型、凭据和聊天路由只调整超时时保留原窗口。窗口随部署版本固定，主智能体和各成员使用各自的值。AgentScope 把窗口交给主模型和原生压缩所用的摘要模型，保留 SDK 的消息数、Token 及安全切点判断。Pi 使用实际窗口和预留值，小窗口下等比缩减缺省预留与保留设置。厂商未提供且部署未配置容量时，AgentScope 的缺省 Token 阈值为 160000，Pi 的缺省窗口为 65536。ADK 延续原生按轮压缩。
- 主会话准入时获取一次 Hooks 快照，整轮有效。成员继承应用设置，在自己的原生历史上摘要。摘要使用成员模型、独立的请求限制和同一轮的截止时间。记录中可以按成员定位请求。SDK 可舍弃不合适的摘要，审计记录只证明发起过摘要请求及所属轮的终态。
- 成员、主回复、显式共享任务数据在同一检查点提交。上下文压缩与 4 MiB 恢复点传输上限是两个独立约束，超限仍拒绝提交。

## 重复调用和停滞

1. 每轮按执行者、工具名和规范化参数识别请求。忽略调用 ID 和对象键顺序，不保存原文。只读调用连续返回相同结果，第二次向模型提示换方案，第三次相同提议不派发。出现新结果后可再次读取。不同分页参数可以正常工作。
2. 当前轮同一成员再次提议相同的文件写入、脚本、自定义工具或未声明只读的 MCP 时，执行前拦截。MCP 采用目录的 `annotations.readOnlyHint`。未知结果不重放。跨轮、跨成员或业务上等价但参数不同的写入仍须由业务端校验幂等键。
3. 连续三次空结果、错误或无变化时返回重规划提示。连续五次无进展后拦截下一次操作。主智能体连续无视拦截时终止，子智能体停滞则带着原因退回主智能体。成员工具的执行结果未确认时停止全轮，避免改派后重复执行。
4. 委派与同伴消息共用单轮 1 至 16 次调用额度及截止时间。调用链上 A 等 B 时，B 不能同步反调 A。调用结束即移出等待集合，允许后续重新询问。调度仍受注册版本的成员授权限制。
5. 这些检查依赖可观察的结果。内容不断变化但没有业务价值的推理，仍需业务验收和总预算约束。超限、取消、停滞和验收失败均保留上次已提交的会话。

## 模型、工具和故障反馈

- 详见[模型网关协议](../../studio-contracts/docs/model-gateway-ws.md)。仅在确认请求未发送或明确被拒绝时最多尝试三次，包含首次请求。所有尝试与退避共用一个首段截止时间。已生成内容、超时、断流及不确定的结果均不自动重发。模型首段和流中空闲上限分别为 60 秒和 30 秒，服从更短的请求和整轮期限。测试中的 8 秒是人为设置的整轮时限。
- MCP 计时覆盖到响应体结束。默认 15 秒，最长 30 秒，正文最多 1 MiB。超时或取消时尝试停止网络请求。脚本、文件和自定义工具仍使用各自调用时限与整轮取消信号。停止等待无法保证远端操作已撤销。
- 事件包括模型首次响应、退避、工具耗时与干预原因。Pi 记录原生进程获取、就绪等待和首个回调耗时，在本次进程发出首个回调后再补充备用进程。网关记录首段成功发布耗时。4 秒是本地流式预览测试等待首段的断言。
- 工作台按安全错误类别提示，H5 使用限定的 `failureReason`。外部接口保留 `run.failed` 及原有错误码，仅返回固定安全文案。进程中断或工具结果不明的提示要求先核对操作。

## 任务完成判定

创建或保存执行型应用时可在定义中提供 `completionPolicy`。只在定义该字段的应用上执行，每轮重新核对。主智能体按授权工具集校验验收规则。平台快照将规则保存为结构化对象，注册执行网关时转成 `studio/completion.json`，成员不接收该文件。工作台编辑时省略该字段保留已有配置，在草稿定义中显式设为 null 可移除。以下示例要求当前轮交付文件、取得成员答复和订单服务的结构化成功回执。

```json
{
  "completionPolicy": {
    "files": ["report.csv"],
    "members": ["member_audit"],
    "receipts": [{"tool": "save_report", "pointer": "/data/success", "equals": true}]
  }
}
```

- 文件须来自本轮文件服务返回的有效元数据，名称相符且非空。该检查不判断文件正文质量。指定成员须在本轮完成独立 SDK 调用。成员答复本身不能证明外部写入成功。
- 工具限定为主智能体绑定的 MCP 或自定义工具。按 JSON Pointer 核对布尔、整数或文本，MCP 优先采用结构化结果。每个工具最多一条条件。条件会传给执行模型，不应写入密钥或敏感数据。
- AgentScope 和 Pi 的计划模式可增加 `requirePlanCompletion: true`。网关核对原生计划工具本轮的成功回执。ADK 没有该同构回执，按成员、文件或工具结果验收。
- 主模型每次推理可见尚缺条件，可以调整方案。仍有待验收项时不向用户展示未经确认的回复片段。最终结果缺项时拒绝成功提交，记录 `RUNTIME_ACCEPTANCE_FAILED`。运行终态中的 `business_status` 可为 completed、partial、failed、cancelled 或 unknown。没有验收条件的普通聊天仍按原有终态协议执行。

## 进程中断及上线

- 所有新任务统一使用 [runtime_run.update_time](../../studio-agent-java/src/main/resources/db/runtime/schema.sql) 和数据库时间判断到期。执行租约不需要新增字段，也不使用其他启动事件。启动器不会修改数据库。心跳和扫描参数见[执行网关协议](../../studio-contracts/docs/isolated-gateway-v1.md)。
- 检查点只从 `runtime_checkpoint` 恢复。会话声明有检查点但记录缺失、版本不符或密文无效时，拒绝本轮并回滚占用。启动时核对 Hooks 策略和记录表，缺表阻止启动。
- 执行网关受理时在同一事务内创建运行记录并占用会话。默认租期 90 秒，每 20 秒写入心跳。启动时及此后每 20 秒扫描到期运行。锁定会话和原运行号、复核到期状态，原子写入失败并释放会话。迟到写入会被拒绝。保存上次成功检查点，不重放中断轮。
- [外层执行引擎](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/IsolatedRuntimeEngine.java) 管理受理、取消、任务生命周期和提交。[原生回调适配](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/NativeTurnExecutor.java) 负责核对成员、模型、工具与摘要调用，三个底座继续使用各自的 SDK 循环。
- 工具执行结果未确认、运行租约中断或写入中途取消时，业务状态优先记为 `unknown`。运行状态可同时为失败或取消。保留运行号和已经满足的验收项供核对。
- [网关 YAML](../../studio-agent-java/src/main/resources/runtime/application.yaml) 中的 `STUDIO_LOOP_REPLAN_AFTER` 默认 3，范围 1 到 99。 `STUDIO_LOOP_STOP_AFTER` 默认 5，最大 100，须大于前者。均为非敏感参数，重启生效。
- 更新执行网关、模型网关、平台与客户端前排空在途任务，保留原包。先使用隔离数据验收，若需要回退，停写并核对检查点后恢复原制品。已有模型部署需要重新导入或编辑以补全厂商未提供的窗口值。

## 首次实现时的本地验证

本次分批执行，Java 用例按类名与测试名去重，重跑以最近覆盖该场景的结果为准。2026 年 12 月 27 日共 433 项通过，1 项跳过。

| 范围 | 通过 | 核对内容 |
| --- | ---: | --- |
| Java 底座、模型网关及平台 | 303 | 三套实际 SDK、本地合成模型 HTTP 与网关 WebSocket、H2、成员压缩恢复、原生计划回执、假完成拒绝、过期旧写入隔离、模型限流与连接失败、MCP 响应体卡顿、应用编译和渠道输出 |
| 合同 | 67 | 应用定义、执行策略、部署列表、模型绑定、窗口、固定成员和体验回复 |
| 工作台 | 38 | 模型管理、窗口校验和会话失败文案 |
| H5 | 15 | 流式回复、重连与公开失败原因 |
| Pi worker | 10 | 原生会话、压缩、恢复与授权 |

- [团队会话](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/TeamConversationTest.java)的 26 项与[成员压缩](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/MemberCompactionTest.java)的 3 项全部通过。AgentScope 原生任务提醒位于工具结果之后，成功回执可能以 JSON 字符串出现，已验证实际回执和未完成清单两种结果。
- [运行日志](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/storage/RuntimeJournalTest.java)的 23 项全部通过。测试中将租约设为已过期并重建日志实例，核实只生成一次失败终态，旧写入被拒绝，下一轮使用上次成功的检查点。未实际强杀生产进程。
- [恢复和增量回复](../../studio-agent-java/src/test/java/io/agentstudio/agent/runtime/gateway/GatewayResumeTest.java)的 29 项最后全部通过。高负载下 Pi 曾未在 4 秒断言内收到预览，分段观测中出现过仅等待 SDK 就绪即需 4.6 秒的样本。最终两组 Pi 首段发布分别为 660 和 609 毫秒。机器负载有变化，不能把差值全部归因于代码调整。AgentScope 在刻意阻塞模型并取消时仍可记录 Reactor 的 onErrorDropped 取消异常，运行终态正确。
- 运行目录为 `output/verify-loop`、`output/verify-loop-platform`、`output/verify-windows` 和 `output/verify-model-reliability`。构建使用 JDK 21、Node 24。三模块依赖图检查无循环，源码扫描无凭据发现。工作台与 H5 类型检查通过。未配置独立 Redis 测试文件，跳过 1 项跨实例通知测试。
- 未调用真实厂商、未对外发布、未修改共享数据库。首次验证未覆盖跨节点心跳过期、厂商窗口和真实首段耗时。

## 规范修复后的实测

本地受管预览已加载重构的执行网关与平台。工作台和 H5 做了相关保存与事件契约测试。真实模型联调使用平台的模型网关、DeepSeek `deepseek-v4-flash`、三套 Java 运行适配及 Pi 原生进程。执行服务使用相同工程的隔离实例，配置和会话使用内存库。未操作用户的实际草稿。

| 底座 | 首轮核价 | 续聊增加一件 | 缺指定交付文件 |
| --- | ---: | ---: | --- |
| AgentScope Harness 2.0.5 | 65 | 77 | partial |
| Google ADK 1.16.0 | 65 | 77 | partial |
| Pi 1.10.0 | 65 | 77 | partial |

- 正例要求成员读取独占的运费 Skill。首轮完成后，用网关的空闲回收机制释放内存会话，确认会话已移除。再通过工作台发送接口在原会话追加一件商品，核对恢复后的结果。两轮均核对订单号、金额、随机核验标识、成员请求及验收回执，最终状态均为 `completed`，用户答复未出现测试备注。
- 反例同时要求成员答复和文件。成员已回复，未提供审批文件。三套底座均记录 `RUNTIME_ACCEPTANCE_FAILED` 和 `business_status=partial`，未发布成功答复。
- 本轮测试库清理只涉及历史任务及其关联记录。共清理 212 条历史运行，另清理 57 条旧会话映射、133 条关联投递记录及 1 条过期体验绑定。删除前验证加密备份，保留配置、账号和清理后新建的任务。运行存储测试 26 项通过，覆盖运行中断、迟到写入、无效检查点和缺表处理。首段超时及重试使用受控测试。未在共享环境模拟进程崩溃。

## 循环、取消与长尾修复复核

- [外层执行](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/IsolatedRuntimeEngine.java)在受理时固定整轮时限，团队可缩短时限。预热使用独立线程池，等待可中断，超时后不安装迟到的预热结果。取消即停止续租，原执行权丢失时保留中断原因。生成检查点后、提交成功之前重新核对状态。AgentScope 通过原生运行句柄取消，让订阅方接收取消结果。
- [停滞检查](../../studio-agent-java/src/main/java/io/agentstudio/agent/runtime/gateway/LoopGuard.java)识别两个或多个工具交替重复且结果不变的序列。有效新结果会解除此前的读拦截，写入去重仍在。失败回执更换请求号不算进展，显式业务验收条件优先。原生计划工具受相同停滞上限约束。成员委派拦截和重规划记录干预事件。
- 凭据、知识、媒体和外部工具读取均受剩余时限约束。模型准备超时记录耗时及零次模型尝试。SSE 空工具占位不续时，结束后出现新候选内容拒收。MCP 并发请求分别绑定取消信号。审批过期且尚未派发脚本时，工作台和 H5 提示本次脚本未执行。配置及错误语义见[执行网关](../../studio-contracts/docs/isolated-gateway-v1.md)、[模型网关](../../studio-contracts/docs/model-gateway-ws.md)与[脚本协议](../../studio-contracts/docs/agent-python-v1.md)。

### 验证与回退

1. 使用 `./mvnw -o -pl studio-agent-java,studio-platform-java -am -Dtest=… package` 分批执行相关场景，覆盖终态竞争、取消、预热、成员停滞、重复工具、原生计划、模型首段、MCP 和审批。首次受控超时触发 AgentScope 的 `onErrorDropped` 日志，改用原生取消后同一超时用例通过且未再出现该日志。对两个模块的生产类执行 `jdeps -verbose:package`，未发现模块内部包循环。
2. `node --test test/experience-reply-delta.test.mjs` 通过 2 项。Vitest 的工作台 `ConversationFailure` 通过 15 项，H5 `turnFeed` 仅执行两项相关用例，均通过。未做浏览器端人工审批。
3. 在途任务为零时通过 `studio-deploy/local_stack.py` 重启本地 runtime 和 platform，健康检查均返回 200，进程使用本次构建的制品。工作台和 H5 保持运行。回退时先排空在途任务，恢复重启前的执行网关、依赖和平台启动包，同步恢复客户端契约。此次复核未变更表结构或清理数据。
4. 使用本次构建的三个底座与隔离内存库，经重启后的真实模型网关请求 `deepseek-v4-flash`。每个底座各跑一次缺文件反例，均收到成员答复并拒绝不完整交付，终态为 `RUNTIME_ACCEPTANCE_FAILED`、`partial`，没有发布最终答复。上节的续聊正例属于此前验证，本次未重复执行。
