# 后端后续增量（2026-11-01）

知识服务产品/接口暂停；脚本 Skill 缺少已批准独立沙箱，仅归档，不在宿主执行。旧平台未启动，未推送 Git，未新增 DDL，未修改已有库和历史运行。`studio-web` 由页面会话负责，本批只修改后端、合同、部署证据和独立 H5。

## 本批实际实现

|工程|增量|状态|
|---|---|---|
|studio-platform-java|ExperienceCardsApi：以真实成功 Run 输出解析卡片，按 Run 开始时间查历史发布版本，固定展示快照；会话/空间/用户检查，缺失、失败和未知明确返回|HTTP/H2 测试通过，18100 已加载|
|studio-mobile|消费身份读取卡片，成功 Run 后按需读取，普通文本不请求卡片；错误手动重试，保留原始输出|15 项测试、类型检查、构建通过；未做浏览器视觉验收|
|studio-platform-java|SessionProvisioningBoundary：先注册固定配置，再领取创建 Chat 的幂等键；注册失败可再次尝试，Chat 结果未知仍不重投|受控 HTTP 回归通过，18100 已加载；历史未知记录不改写|
|studio-platform-java|官方 CP/DP 请求分别记录路径、状态、耗时，不记录请求体、凭据和查询串|18100 已加载，仅观测，不改变官方运行状态|
|studio-platform-java / studio-mcp|MCP 管理发现、固定资源版本测试调用、幂等审计、目录漂移与独立只读审批；管理测试身份不同于 Agent 消费身份|平台 6 项相关测试、MCP 12 项测试通过。平台路由已加载，18105 尚未切新包，完整管理链未在共享环境验收|
|studio-mcp|并发首写账本保护，避免读半份 JSON 误报幂等冲突；损坏账本不重放|修复前失败证据、修复后并发测试均保留；没有格式迁移|
|studio-contracts|结果卡片共享样例、MCP 管理合同、固定团队内部文件合同|Node 68 项、Java 7 项通过|
|studio-platform-java / studio-agent-java|固定 root→leaf 团队装配与官方子 Agent 事件适配|平台编译及官方 Harness/DP 28 项测试通过。共享 DP 未切包，多成员执行默认关闭，不宣称已启用|

MCP 管理路由均基于固定资源版本，不允许浏览器提交任意 endpoint、管理员 token 或审批声明：

- POST `/api/agent-resources/{id}/revisions/{revision}/mcp/discover`，body `{}`。
- POST `.../mcp/test-calls`，body `{tool,arguments,catalogHash}`，必须带 `Idempotency-Key`。
- GET `.../mcp/test-calls?cursor=0&limit=20` 和 `.../mcp/test-calls/{operationId}`，只读本次管理测试的账本。
- 工作台卡片：POST `/api/studio/experience/runs/{runId}/cards?sessionId=...`，body `{}`。
- H5 卡片：GET `/api/mobile/channel/sessions/{sessionId}/cards?runId=...`，仅对应渠道消费身份可用。

平台仅写配置、资源版本、展示快照、会话映射及派发回执；官方 Service 写 Run、事件、执行状态与检查点。MCP 网关独占工具调用账本。卡片快照复用已有业务请求表，不创建第二套运行状态。

## 验证与代码指纹

平台全量 27 个测试类、142 项通过并 package 成功；随后新增团队能力开关和共享 Schema 校验，相关 6 项定向测试及 package 再通过。不能把这两次相加称作 148 项独立测试。全量报告与后续报告分目录归档。

归档位于 `studio-deploy/evidence/backend-followup-20261101/`；`final-team-gate/manifest.json` 记录源文件哈希、JAR 哈希、命令、退出码和归档时间。MCP 修复前的并发失败日志保留，不覆盖成通过。

本地 Java 平台当前 JAR SHA-256：`7fda9e5fb8b6bb91beb1ff94270eaf82a58ed9129329cb63b2bd619e25b60ad0`。18100 重启后健康 HTTP 200；这不等于远程官方业务链、MinIO 新接口或浏览器验收通过。

官方新团队数据面尚未替换。`STUDIO_FIXED_TEAM_ENABLED` 默认关闭，只有完整官方补丁测试并切换数据面后才可设置 `true`。开关在编译缓存读取之前检查，避免旧数据面忽略团队文件后静默只执行主成员。单 Agent 不受此开关影响。

官方 `0005-fixed-supervisor-teams.patch` 已锁定并验证在0001—0004之后可重放恢复10个文件；官方 Harness/DP 的28项测试、package均通过。受控验证实际完成主成员选择子成员、子成员独立 Skill 加载、临时HTTP MCP `lookup_order`调用和根最终输出；未选成员模型调用为0，重复委派有不同真实子会话。deadline测试检查底层模型取消回调实际触发，不把断开公开流当作取消成功。证据和完整构建日志位于`studio-agent-java/verification/fixed-team-build-20261101.json`及同目录package日志。它们不是共享远程数据库/队列、Live模型或浏览器验收。

## 原未知提交的只读结论

固定核查对象是平台会话 `681c4486-9558-32db-a11d-0da56ce59c9e`：

- 配置 revision `7`；官方 Chat `4f37722f-502b-4032-baa4-ae9dc73c95ee`；CP session `0b40a18f-dba5-4347-b99a-3a745347c293`；DP session `sess_c3f09fcb3867`。平台映射与官方 GET Chat 的关联一致。
- 平台派发记录是 `dispatching`，仅有提交前元数据（`submittedAt=2026-11-01T14:47:14.341908Z`、`beforeSequence=0`），没有官方 ACK。
- CP 同一次 `POST /api/v1/chats/4f37722f-502b-4032-baa4-ae9dc73c95ee/turns` 的访问日志记录 51.93 秒后 HTTP 503。官方代码该路由读取 binding、加会话锁，再调用 `PostSessionWakeEvent`；仅凭访问日志不能确定失败发生在锁、数据访问还是 DP wake 内部。
- CP 的 HTTP WriteTimeout 为 30 秒；此次访问超过它，但缺少同次响应错误正文和 DP wake 分阶段日志，不能断言唯一原因。此前 70 秒的 Agent 注册属于另一请求，不拿来代替本次消息提交原因。
- GET Chat 仍 active；CP session phase active，但没有 busy/instanceHealthy。它们不是 Run 成功或失败终态。最近一次 evidence 读取 200、约 6.53 秒，CP/DP 事件均为 0，仍没有 Run ID、工具结果或终态。

证据：`unknown-correlation.json`、`unknown-delivery.json`、`unknown-readback.json`。没有重发原消息、自动回滚派发、取消原运行或以新运行替代该次结论。共享 DP/MCP 未重启，避免破坏无法确认终态的请求。

## 启动、停用与后续

在仓库根运行 `python3 studio-deploy/local_stack.py status --components platform,mobile,mcp,data`。已停止的组件才用 `start --components ...` 启动；普通重启不传初始化参数。完整 Maven 锁定命令见同目录 `BACKEND-INCREMENT-20261101.md`；平台可用相同命令执行 `package`，合同执行 `install`，MCP 执行 `package`。H5 在 `studio-mobile` 执行 `npm test -- --run` 和 `npm run build`。

停用新平台用 `python3 studio-deploy/local_stack.py stop --components platform`，保留所有数据和不可变旧 JAR；不自动启动旧平台。MCP/DP 切换需先确认在途状态，本次未操作。后续继续完成官方团队补丁与安全切换、有效登录后的资源联调和 IAB 渲染验收。

尚未完成：官方记忆资源、代码 Skill 沙箱、WebP/音视频及媒体生成、旧业务数据迁移、已有会话下一轮自动采用最新发布版本等。知识接口按用户要求暂停，不擅自选型。未做 Live 厂商、Docker、公网部署或本轮浏览器截图验收。
