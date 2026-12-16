# Agent Studio Mobile

独立 React H5 消费端。工作台仅承载 iframe / popup 和票据授权；本工程不导入 `studio-web` 源码，不包含管理、Debug 或资源配置接口。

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

允许来源由 `VITE_STUDIO_PARENT_ORIGINS` 控制，逗号分隔完整 origin，默认 `http://127.0.0.1:5180`。生产构建时显式设置。URL 可通过 `?parentOrigin=<允许的 origin>` 选择宿主，但不能扩大允许范围；URL 不接受令牌或票据。

1. H5 选择 `parent !== self ? parent : opener` 作为宿主，无宿主则拒绝直接进入。
2. H5 向精确允许来源发送 `{type:'agent-studio.h5.ready',protocolVersion:1,nonce:<UUID>}`。
3. 宿主向对应 H5 窗口发送 `{type:'agent-studio.h5.bootstrap',protocolVersion:1,nonce,ticket}`。
4. H5 同时校验 `event.source`、origin、协议版本、nonce；每个 nonce 只交换一次票据。
5. POST `/api/mobile/channel/exchange`，请求 `{ticket,nonce}`，响应 `{accessToken,expiresAt,presentation}`。
6. 成功后回复 `{type:'agent-studio.h5.connected',protocolVersion:1,nonce}`；失败回复 `agent-studio.h5.error` 和不含凭据的短提示。保持可信宿主引用，用于后续会话控制；每条消息继续验证 source、origin 与 nonce。

popup 初次打开必须保留可信 opener（不能使用 `noopener`），且宿主/H5 不可设置会切断跨端口 opener 的 `COOP: same-origin`。凭据过期后从工作台重新授权打开。iframe 可使用 `sandbox="allow-scripts allow-same-origin allow-forms"`，宿主应按来源和 source 严格验证消息。

访问令牌只存于客户端实例内存，不存 Cookie、localStorage、sessionStorage 或 URL；刷新后重新握手。所有消费 fetch 都使用 `credentials:'omit'`。令牌不能用于任意 URL、管理接口或 Debug。

## 体验应用入口与身份

- `/preview/{experienceId}?parentOrigin=...` 使用管理端签发的一次性预览票据，消费者身份与管理身份分离。
- `/e/{publicId}` 是固定公开入口。公开访客直接通过 Java 签发独立消费身份，不要求工作台登录；客户身份由接入方后端凭集成密钥换取一次性票据。
- 公开访客令牌仍仅存内存；刷新或过期后重新授权会成为新访客，不声称可恢复旧匿名身份。客户会话通过相同已验证客户身份恢复。
- 新体验的消费路径为 `/api/mobile/experience-channel`；旧已发布渠道兼容路径仍为 `/api/mobile/channel`。二者不会自动混用。
- 新会话使用最新发布快照，已有会话保持绑定版本；下线或撤销授权后停止访问。
- 宿主控制协议来自 `@agent-studio/contracts/h5-control`，支持 new-session、select-session、ack、session-changed、run-changed 和 authorization-expired，不在消息中传消费 token 或 Debug 资料。

## 消费接口

|方法|路径（均位于 `/api/mobile/channel`）|用途|
|---|---|---|
|POST|`/exchange`|一次性票据换内存令牌|
|GET|`/presentation`|当前渠道发布展示配置|
|GET|`/sessions`|此消费者的会话历史|
|GET|`/sessions/:id`|固定 presentation 和真实 runs|
|GET|`/sessions/:id/events?runId=...&after=...`|安全事件与真实 Run 投影|
|POST|`/runs`|`{input,sessionId?}`，携带 `Idempotency-Key`|
|POST|`/sessions/:id/cancel?runId=...`|提交取消请求，等待真实终态|

POST 均携带 `X-Studio-Request:1`，Origin 必须与后端签发的渠道 audience 匹配。公开事件仅消费状态与 `agent.output.completed.payload.output`，不展示原始工具、模型输入输出或 Debug 日志。

接收回执允许 `run:null`；页面按 5 秒串行读取会话，直到官方真实 Run 出现。活跃 Run 仅有一条 5 秒事件读取链；终态停止轮询。历史、新会话使用明确 GET，没有后台全局轮询。未知提交不自动重发，用户“核对原提交”保持原正文和幂等键。取消并不意味着外部副作用已撤回。附件和语音未开放，页面不提供可用入口。

## 生产反向代理

`deploy/nginx.conf.example` 将请求转发给独立 H5 Node 服务。生产使用 Node >=22.18 与 `pnpm start`，设置 `STUDIO_MOBILE_API_TARGET`、`STUDIO_PARENT_ORIGINS`（仅内部预览）、可选 `STUDIO_MOBILE_PORT/HOST`。`frame-ancestors` 由真实 HTTP 响应头设置：公开入口按发布记录 embedOrigins，内部预览按工作台来源。查询参数不能扩大授权；读取发布策略失败时不输出可嵌入页面。开发和 preview 使用同一策略中间件。不能通过 meta 标签替代。不要增加跨端口 iframe 会被阻断的 `X-Frame-Options: SAMEORIGIN`。

## 验证边界

类型检查、单元测试和生产构建通过。用户最新规定：所有浏览器测试必须使用 **Codex 内置浏览器**，不得启动、关闭或操作本地 Google Chrome。

`pnpm test:browser` 已改为明确说明限制后非零退出，不执行浏览器，也不伪装通过。[已归档的 channel-browser.mjs](../output/README.md) 为历史受控组件验证脚本，保留用于审计，**不得执行**；它曾通过 `channel:'chrome'` 启动本地 Chrome，因此其既有截图和结果不能算作本轮内置浏览器验收。

历史输出 `output/channel-browser/` 标识为受控组件合同验证，使用受控宿主页和拦截 API，未调用 Java/真实 Agent/模型/MCP。最新历史记录 `2026-11-01T14-19-09.074Z` 包含 iframe/popup 握手、未知提交同键核对和 1440×900、390×844 截图。此前失败记录完整保留。

**尚未完成：Codex 内置浏览器验收、Java 手机渠道真实联调。** 只有能证明连接到内置浏览器的工具才可进行后续视觉验收；不能将普通 Playwright 工具当作同义替代。

停用只需停止本 H5 进程或撤掉宿主 iframe / popup 入口，不影响旧平台或既有 Agent 服务。
