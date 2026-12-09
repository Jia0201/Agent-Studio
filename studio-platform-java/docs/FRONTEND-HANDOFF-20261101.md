# 并行改造边界与接口交接

用户已明确其他 Agent 负责页面改造。本实施组从该指示起停止前端源文件、样式、类型和前端测试编辑，继续 Java 后端及其测试。不得回退另一 Agent 的改动。

## 与“AI Studio UI调整”会话的文件分工

该会话已说明尚未改页面、不会重启共享服务或变更数据库/合同。为便于逐文件接续：

- 迁移组继续拥有 `studio-platform-java/`、`studio-agent-java/`、`studio-mcp/`、`studio-contracts/`、`studio-deploy/` 的后端与合同工作。
- `studio-web/src/workbench/features/studio/useMobileExperience.ts`、`studio-web/src/workbench/features/studio/MobileHomePage.test.tsx` 的本轮适配已落盘，当前冻结；后续联调若发现接口问题先记录并与 UI 会话同步，不自行再编辑。
- 新增独立接口联调脚本可能放在 `studio-web/tests/`，脚本名带 `mobile-java`；不修改其他会话的测试。
- UI 会话可接管 `MobileHomePage.tsx`、`mobile-home.css` 及用户选定的布局/样式文件；迁移组不编辑这些文件。
- `StudioDirectory.tsx`、`HomeOverview.tsx` 不由迁移组修改。下述 `recentRunsError`/`recentRunsScope` 新字段请 UI 会话处理展示，不把部分读取当空记录。
- `src/workbench/main.tsx`、`routes.ts`、`OfficialDebug.tsx` 与其 CSS：更早观测中心 Debug 改造已结束，本轮迁移组不再修改，可由 UI 会话接续。
- `AgentStudioRoute.tsx`、`useAgentDebug.ts`、`workbench/api.ts` 当前均无本迁移组正在进行的修改，页面/路由修改交由 UI 会话。实际路由文件为 `routes.ts`。
- 本轮后端尚未重启共享服务。构建通过后另行同步切换时点，避免影响 UI 验证。

停止前本轮改过（供前端负责人继续，不要求回退）：

- `studio-web/src/workbench/features/studio/useMobileExperience.ts`
- `studio-web/src/workbench/features/studio/MobileHomePage.test.tsx`
- `studio-contracts/typescript/legacy/agent/mobile-home.ts`

更早已完成的 Debug 观测中心迁移、路由和真实模型证据页面仍保留；详见 `studio-deploy/MIGRATION-20261101.md`。后端组不继续修改这些页面。

## 移动体验接口（实现中，尚未真实联调）

- `POST /api/studio/mobile-homes/initialize`：按登录用户/空间幂等初始化五个真实持久化外观模板，不执行模型。
- `GET /api/studio/resource-entry` 使用工作台会话返回 actor、Skills 和 MCP 的前 12 项、总数，以及不超过 12 项时的首页列表。首页多于 12 项时省略 homes。
- `GET /api/studio/mobile-homes/:id` 按当前身份和空间直接读取首页记录，包含当前修订和发布版本。
- `GET /api/studio/design-documents?kind=mobile_home`：`{items: MobileHomeRecord[]}`。
- `POST /api/studio/design-documents`：当前接 `kind=mobile_home`，Idempotency-Key 必填。
- `PATCH /api/studio/design-documents/:id`：If-Match 固定修订 + Idempotency-Key，保存不会修改发布指针。
- `GET /api/studio/design-documents/:id/versions`：固定历史版本。
- `POST /api/studio/mobile-homes/:id/publish`：`{versionId,expectedRevision}`；发布历史版本不覆盖编辑内容。
- `GET /api/studio/mobile-homes/:id/published`：固定 MobilePresentation。
- `GET /api/studio/mobile-homes/:id/sessions`：当前用户此首页的会话映射。
- `GET /api/studio/mobile-homes/:id/sessions/:sessionId`：`{presentation,runs}`；已有会话不受首页编辑影响。
- `POST /api/studio/mobile-homes/:id/runs`：Idempotency-Key；`{input,sessionId? ,applicationId?}`。已有 session 不允许同时传 applicationId。

运行 POST 是异步接收，响应可能是 `{accepted:true,sessionId,run:null,presentation}`。不得虚构 Run 填充 UI；读取同一会话等待官方调度。已有回执不得重发新 key。发生未知投递时只核对原提交。

事件读取 `/api/agent-runs/:runId/events?sessionId=…&after=…`；取消 `/api/agent-runs/:runId/cancel?sessionId=…`。Java 持久事件读取响应可附带 `run`；当前没有旧 Node 的 `/stream`，不要启动 EventSource 反复请求 404。只在活动运行时按需读取，终态停止轮询。

所有接口要求现有登录 Cookie 和空间身份，写请求保持 Origin/CSRF 检查；不接受客户端自报 owner/tenant。平台只保存首页、固定呈现与会话映射，官方 Service 仍是唯一 Run/事件写入方。

目录接口另由 Java 子任务完成：overview 的 `recentRunsError` 表示官方记录没有完整读取，不能显示为“0 条运行”；`recentRunsScope.complete` 指示是否完整。正式 gallery 使用发布版名称/图标，而不是尚未发布的编辑配置。以实现完成后的接口测试结果为准。

全菜单只读盘点：`studio-web/output/menu-inventory/READONLY-INVENTORY-20261101.md`。智能体验初始化 POST 在只读盘点时被拦截，该结果不能冒充服务 GET 失败。

## 当前后端验证状态

最新源码已完成 Main/AccountApi 接线并成功打包。全量测试首轮 80 项发现票据并发错误状态问题；修复后重新运行 17 项受影响测试及 3 项移动体验测试，最新 15 个 suite 报告合计 82 项均通过。证据为 `studio-platform-java/target/mobile-platform-test.log`（保留首轮失败）、`mobile-package.log` 与对应 surefire XML。合同 JavaScript 测试 25 项通过。共享服务尚未重启，浏览器仍可能看到旧包的 501，不能将源码完成当成运行环境已生效。

新增首页及会话绑定复用现有资源/版本/幂等表，没有新增 DDL；只保存呈现与官方会话映射，不保存第二份 Run 状态。真实接口及浏览器联调待双方同步服务切换时点后进行。

## 独立 H5 分工与预览协议（已构建，尚未真实联调）

独立 `studio-mobile` 由本迁移组承接，UI 会话只改 P17 的 iframe 宿主，不再以 MobilePhone/useMobileExperience 聊天作为完成结果。本地 URL 为 `http://127.0.0.1:5181/`，开发服务器已启动；**Java 共享服务尚未切包，因此不能填写成已联调入口**。H5 类型检查、13 项单测、生产构建通过，受控浏览器组件测试已有截图，不能替代真实联调。工作台通过 `VITE_STUDIO_H5_URL` 设置该独立地址；生产嵌入许可与实际部署域名需另行配置。

协议版本 1：

1. H5 可从 URL 接收非敏感 `parentOrigin`；它必须在自身 `VITE_STUDIO_PARENT_ORIGINS` 精确白名单内。默认开发白名单仅 `http://127.0.0.1:5180`。不得使用通配来源。
2. H5 向指定父来源发送 `{type:'agent-studio.h5.ready',protocolVersion:1,nonce:<随机UUID>}`。父页核对 `event.origin === new URL(H5_URL).origin` 且 `event.source === iframe.contentWindow`。
3. 父页用自身已登录 Cookie 和已有 CSRF 方式调用 `POST /api/mobile/bootstrap-tickets`，body 为 `{homeId,applicationId?,audienceOrigin:<H5精确origin>,nonce}`。只有当前用户允许访问且已发布的首页/Agent 可签发。响应 `{ticket,expiresAt}`。
4. 父页向 H5 精确 targetOrigin 发送 `{type:'agent-studio.h5.bootstrap',protocolVersion:1,nonce,ticket}`。票据不放 URL、localStorage、日志或截图。
5. H5 校验父来源、source、nonce，向自身同源代理 `POST /api/mobile/channel/exchange`，body `{ticket,nonce}`。票据 60 秒有效且一次消费；返回 `{accessToken,expiresAt,presentation}`，令牌仅留内存。交换成功后回传 `{type:'agent-studio.h5.connected',protocolVersion:1,nonce}`；失败回传 `agent-studio.h5.error`，同 nonce 和脱敏短提示。宿主只有收到 connected 才显示连接成功。
6. 消费请求使用 `Authorization: Bearer <accessToken>`，只允许绑定的首页/应用/会话；不开放平台管理接口或 Debug。父登录注销、切换空间或撤销成员权限后拒绝继续访问。

票据发出后首页再发布，首次提交返回 `409 MOBILE_PRESENTATION_CHANGED`，需重新授权；校验与首次会话绑定在同一事务，不出现展示旧版却静默绑定新版。已有会话、原幂等键重试保留原呈现。弹窗完成握手后断开 opener，凭据失效时从工作台重新打开；iframe 可重新握手。

消费路由：GET `/api/mobile/channel/presentation`、`sessions`、`sessions/:id`；GET `sessions/:id/events?runId=…&after=…`；POST `runs` body `{input,sessionId?}` + Idempotency-Key；POST `sessions/:id/cancel?runId=…`。发送回执允许 `run:null`，保持原幂等键；未知写入不能自动发起新请求。

页面尚无真实运行服务时显示连接状态即可；不要回退到旧模拟聊天或向 URL 传平台 API Key。后端/H5构建及真实交换完成后再更新此节状态。

## 模板与卡片接口接线

Java 已实现 `GET/POST /api/studio/design-documents` 的 `application_template` 与 `result_card`；详情、PATCH（If-Match）、历史版本复用同一路由。`mobile_home` 的请求体会正确传递给移动首页处理器，不因共享路由被提前消费。

- `POST /api/studio/design-documents/:id/publish`：仅结果卡片，body `{versionId,expectedRevision}`，另存发布指针、保留编辑内容与历史。
- `POST /api/studio/design-documents/:id/use-template`：body `{versionId,name}`，返回 `{applicationId}`。复制固定模板，保留模型未配置状态，清除私有资源绑定；不会执行或自动发布 Agent。
- 写接口要求现有登录 Cookie、Origin、`X-Studio-Request: 1` 和 `Idempotency-Key`。接口只访问当前用户/空间资源。
- 13 项新 Java 测试已通过；当前共享运行包尚未切换，不能据此宣称线上入口已生效。

并行验证时，后端组不改 `studio-web` 源码、不重启共享工作台与平台进程。新独立 H5 的本地组件测试使用模拟渠道响应，须与 Java/官方 Service 的真实联调证据分开。

## 最新浏览器限制

用户要求全部使用内置浏览器，禁止启动、重启、关闭或操作本地 Google Chrome。此前 H5 脚本使用 `channel:'chrome',headless:true`，不是内置浏览器；该脚本已结束，后续停用。既有截图与通过记录仅作为历史受控组件证据，不能冒充内置浏览器验收。当前工具可打开 Codex 内置浏览器面板，但尚未确认自动化工具连接该面板的能力，因此不回退外部 Chrome；新的浏览器验收暂未完成。非浏览器编码、构建与测试继续按原目录分工执行。


## 本批最终增量（覆盖上文阶段性尚未切包描述）

Java18100已统一切换，平台123项、Java合同5项、Node合同44项通过。完整边界和证据见 `BACKEND-INCREMENT-20261101.md`。新增测试批次返回`sessionId`与实际`runId`，Debug必须同时传入；run尚未创建时保持accepted。私有Agent图标、PNG/JPEG模型附件、Skill包归档、发布网页runs、外部API Key SSE已注册。外部SSE是官方消息完成快照，不能显示成逐token协议已验收。知识产品/接口暂停，脚本执行无独立沙箱继续不可用。

不变更studio-web；UI会话已确认测试回调透传sessionId。IAB实际导航5180超时，不能用历史Chrome证据充当本批验收。官方远程链路新探针首次502及固定版本后续尝试保留独立证据，单测通过不等同真实链路通过。

## 后续增量与当前加载状态

当前平台包 `7fda9e5f…` 已加载18100。平台全量142项后，团队开关/Schema相关6项定向再次通过；Java合同7项、Node合同68项、MCP12项、H5 15项及构建通过。详情、精确指纹和限制见 `BACKEND-FOLLOWUP-20261101.md`，不把多次定向结果相加当作独立全量计数。

- 真实Run卡片POST `/api/studio/experience/runs/{runId}/cards?sessionId=…` body `{}` 已加载，按运行开始时历史发布版本解析。客户端不能上传模型输出。H5消费API同样已加载。
- MCP目录/测试/审计的固定资源版本API详见后续报告。平台已接线，但共享18105未切新网关包，当前新管理能力返回不可用；页面不能把它标为联调成功。
- `STUDIO_FIXED_TEAM_ENABLED` 默认关闭；完整官方DP新包切换前，不放行多成员编译。配置保存仍可进行，不能用旧DP默默执行单成员。
- 新官方补丁事件：`span.agent.start/end`，子输出`agent.child_message/agent.child_thinking`，根仍为`agent.message/agent.thinking`。已有真实source/session/member字段可使用；没有`parent_tool_call_id`时显示未采集。
- 原未知消息已关联到官方Chat/runtime session；CP同次turn耗时51.93秒后503，尚无Run终态，不自动重放。

现有H5仍为授权工作台宿主接入，不宣称已完成公开Chatbot/独立消费者账户。新的体验应用和对外身份方案需另行对齐合同；本批不替UI虚构该接口。
