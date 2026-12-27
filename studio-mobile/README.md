# Agent Studio Mobile

独立 React H5 消费端。工作台仅承载 iframe / popup 和预览授权；本工程不导入 `studio-web` 源码，不包含管理、Debug 或资源配置接口。

## 构建与启动

要求 Node.js >=22.12、pnpm 10.32.0。依赖和传递依赖已固定于 `pnpm-lock.yaml`。

```sh
cd /Users/ahs/project/Agents/AI-Studio/project/studio-mobile
pnpm install --frozen-lockfile
pnpm typecheck
pnpm test
pnpm build
pnpm dev
```

默认监听 `http://127.0.0.1:5181`。开发服务器只代理 `/api/mobile` 到 `http://127.0.0.1:18100`，保留浏览器 Origin，不附带管理 Cookie。可通过 `STUDIO_MOBILE_API_TARGET` 设置后端地址。`pnpm preview` 提供构建预览与同源 API 代理；生产启动使用 `pnpm build && pnpm start`，再由正式反向代理提供 TLS。生产入口会读取每个体验的发布策略设置 HTTP CSP，不可只把 dist 直接交给静态服务器。

也支持从总仓库根启动：

```sh
node studio-mobile/node_modules/vite/bin/vite.js --config studio-mobile/vite.config.ts --host 127.0.0.1 --port 5181 --strictPort
```

## 宿主握手

`VITE_STUDIO_PARENT_ORIGINS` 按逗号列出完整来源，开发默认 `http://127.0.0.1:5180`。生产构建显式设置。查询参数 `parentOrigin` 只能选择已允许的宿主。预览窗口须保留可信 parent 或 opener。

1. 工作台加载 H5，同时请求[预览访问接口](../studio-platform-java/EXPERIENCE-CONSUMERS.md)。同一页面新建会话复用有效授权。
2. H5 向宿主精确来源发送 `agent-studio.h5.ready`，携带协议版本 1、随机 nonce 和适用的体验 ID。
3. 宿主校验来源与窗口后发送 `agent-studio.h5.preview-access`，携带同一 nonce 和 `access`。H5 校验窗口、来源、协议、nonce、体验标识、截止时间和首页结构后直接使用授权，回复 `connected` 或 `error`。
4. 消费凭证只在内存保存。消费请求使用 `credentials:'omit'`，URL、日志和浏览器存储均不得包含凭证。后续控制消息仍须验证来源、窗口和 nonce。

## 体验入口

- `/preview/{experienceId}` 由工作台打开，使用登录预览授权。公开入口 `/e/{publicId}` 使用独立访客身份，刷新重新授权后成为新访客。
- 智能体验走 `/api/mobile/experience-channel`，单独的对话首页走 `/api/mobile/channel`。控制消息来自 `@agent-studio/contracts/h5-control`。

## 消费接口

|方法|路径（相对于对应渠道入口）|用途|
|---|---|---|
|GET|`/presentation`|当前渠道发布展示配置|
|GET|`/icon`|当前首页图标，只返回渠道授权的 PNG|
|GET|`/sessions/:id/icon`|历史会话绑定的首页图标|
|GET|`/sessions`|此消费者的会话历史|
|GET|`/sessions/:id`|固定 presentation 和真实 runs|
|GET|`/sessions/:id/events?runId=...&after=...`|使用消费令牌和 `Accept: text/event-stream` 订阅 SSE|
|POST|`/runs`|`{input,sessionId?}`，携带 `Idempotency-Key`|
|POST|`/sessions/:id/cancel?runId=...`|提交取消请求，等待真实终态|

POST 均携带 `X-Studio-Request:1`，Origin 必须与后端签发的渠道 audience 匹配。智能体验的登录预览和已授权访客按[主回复增量合同](../studio-contracts/docs/experience-reply-delta.md)消费各自会话的公开正文。所有入口均排除原始工具、推理及调试数据。

- 页头和首屏共用一个图标。配置 `iconAssetId` 后用渠道凭证读取，资产标识仅用于本次授权的内存缓存。没有图标时不请求，读取失败时保留默认标志。
- 新首页默认显示附件入口，`inputsVersion: 1` 时遵循首页的 `showAttachments` 开关。旧首页继续显示原有入口。关闭后隐藏上传和本轮生成文件选项，已提交的附件仍按原会话授权下载。
- 普通文字不申请文件权限。点回形针时才读取文件能力，上传附件或选择「本轮生成文件」后仅对该轮开启，发送成功或切换会话后清除。
- 发送后立即显示本轮文字和独立附件。明确拒绝时恢复输入与文件，结果未知时保留原正文和幂等键，只有用户点击“核对原提交”才再次提交同一请求。下载仅使用服务端确认的文件标识，校验附件响应、大小和摘要。
- 收到有效的运行回执后立即订阅 SSE。仅使用本轮受理回执中的 `lastSequence` 作为首次订阅的起点，缺失时用 `0`。历史会话恢复从 `0` 回放，避免把历史快照中的最新序号误作已经显示的正文。收到 `run:null` 时只读一次会话，未找到运行时保留消息供用户点击“继续查询”。
- 各入口以 `state` 帧取得所属运行的状态、授权确认和最终文本。智能体验接收 `delta` 帧，按运行和十进制字符串序号去重，同一回复的增量按序拼接，最终正文整体替换。取消请求后等待正式终态。
- 智能体验只对当前轮已收到的正文逐字显示。长片段按帧加速追赶，最终正文修订已显示内容时直接更新。已完成的历史回复、结构化卡片和系统开启「减少动态效果」时均直接展示。显示进度不影响订阅游标和终态。
- 每次只保持一条运行订阅。断开后按最后已处理的序号最多重新订阅三次，不轮询、不重发消息。鉴权失败、终态或切换会话即停止订阅。生产 H5 代理向上游保留 `Accept`，向反向代理返回 `X-Accel-Buffering: no`，避免缓存合并正文片段。
- 登录预览中，工作台与手机上的新建操作都使用当前授权时的首页，清空原对话。配置变更由工作台重新授权。访客及单独的手机渠道新建时仍读取当前发布配置，选择历史会话时始终读取其固定版本。手机历史列表在打开时加载，打开期间创建会话时刷新，续聊时保持不变。卡片和 Markdown 在有消息时按需加载。

## 生产反向代理

`deploy/nginx.conf.example` 将请求转发给独立 H5 Node 服务。生产使用 Node >=22.18 与 `pnpm start`，设置 `STUDIO_MOBILE_API_TARGET`、`STUDIO_PARENT_ORIGINS`（仅内部预览）、可选 `STUDIO_MOBILE_PORT/HOST`。`frame-ancestors` 由真实 HTTP 响应头设置：公开入口按发布记录 embedOrigins，内部预览按工作台来源。查询参数不能扩大授权；读取发布策略失败时不输出可嵌入页面。开发和 preview 使用同一策略中间件。不能通过 meta 标签替代。不要增加跨端口 iframe 会被阻断的 `X-Frame-Options: SAMEORIGIN`。

## 验证边界

类型检查、单元测试和生产构建通过。用户最新规定：所有浏览器测试必须使用 **Codex 内置浏览器**，不得启动、关闭或操作本地 Google Chrome。

`pnpm test:browser` 已改为明确说明限制后非零退出，不执行浏览器，也不伪装通过。本机已归档的 `channel-browser.mjs` 为历史受控组件验证脚本，保留用于审计，**不得执行**；它曾通过 `channel:'chrome'` 启动本地 Chrome，因此其既有截图和结果不能算作本轮内置浏览器验收。

历史输出 `output/channel-browser/` 标识为受控组件合同验证，使用受控宿主页和拦截 API，未调用 Java/真实 Agent/模型/MCP。最新历史记录 `2026-11-01T14-19-09.074Z` 包含 iframe/popup 握手、未知提交同键核对和 1440×900、390×844 截图。此前失败记录完整保留。

**尚未完成：Codex 内置浏览器验收、Java 手机渠道真实联调。** 只有能证明连接到内置浏览器的工具才可进行后续视觉验收；不能将普通 Playwright 工具当作同义替代。

停用只需停止本 H5 进程或撤掉宿主 iframe / popup 入口，不影响旧平台或既有 Agent 服务。
