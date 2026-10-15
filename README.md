# AI Studio V1

中文模型实验工作台。React + TypeScript + Vite、Tailwind + shadcn 风格基础组件、Fastify、Drizzle/mysql2/MySQL、Redis/BullMQ 独立 Worker、SSE、私有 MinIO。只调用厂商 API，不部署本地模型或 GPU，不实现产品计费、价格表、余额或账单。

已有功能：真实图形验证码／密码登录和会话、厂商多凭据／模型版本、单模型与双模型独立上下文、内嵌调试分栏、文本视觉／图像编辑／TTS／ASR／视频、历史和冻结实验、请求详情、实际用量与 CSV。本轮增量包括提示词模板、资料／头像／密码设置和紧凑工具栏；向量普通入口暂时隐藏，保留后端及历史数据。Agent Studio 只明确标记预览，不执行编排。实际完成程度和阻塞项以实际测试报告为准，不能把 Mock 当作真实厂商验收。

本轮启动、`0007` 迁移、模板 API／输入接入、头像私有路径和功能开关见 [提示词与账户增量交接](docs/PROMPTS-ACCOUNT.md)。

## 在这台 Mac 启动

需要 Node.js >=22.12、pnpm 10.32.0；当前验证版本 Node 24.18.0。E2E 使用已安装 Google Chrome。直接连接用户已有 MySQL、Redis、MinIO，不使用 Docker，不安装本地数据库或重复安装 MinIO。缺少系统开发工具时再按需使用 brew，不无条件安装。

```sh
cd /Users/ahs/project/Agents/AI-Studio/studio
pnpm install --frozen-lockfile
pnpm env:check
pnpm db:migrate
pnpm dev
```

开发页面 http://127.0.0.1:5173，API 127.0.0.1:3000，仅本机监听。dev 同时启动 Web、API 和独立 Worker；Ctrl+C 优雅停止子进程，不停止远程服务器。管理员已按用户指定私密配置初始化，使用真实图形验证码登录；密码不在本文展示。首次初始化的新环境才执行 `pnpm admin:init`，已有账号会拒绝覆盖。

已有 `.env.local` 和 `.env.test` 是 0600 私密文件，切勿复制模板覆盖。新环境参照 `config/env/development.example` 或 `config/env/server-test.example`；模板不记录真实服务器、端口、账号、库名或 Redis DB。服务器运行 `pnpm server:test:configure` 可交互写入 MySQL、Redis、MinIO 和认证配置，无需修改源码。服务器测试部署顺序见 [服务器部署说明](docs/SERVER-DEPLOYMENT.md)。缺 MinIO 时资产操作明确失败，不以本地文件假装成功。

登录后在“模型配置”依次添加厂商、API Key 别名、具体模型 ID 和能力参数。不要照抄截图中的模型名。每次调用明确选定凭据，不隐藏轮换或跨厂商回退。未批准真实调用前使用隔离测试站点：

模型配置的“接口配置”按操作保存并生成新版本。旧配置没有 `endpointConfig` 时继续使用厂商默认地址和既有协议；“模型独立基础地址”会由适配器追加操作路径，“完整请求 URL”不会追加路径。异步查单和取消地址只允许一个 `{taskId}` 占位符，API Key 只能来自凭据引用。示例（不含秘密）：

```json
{
  "video": {
    "adapter": "dashscope-video",
    "addressMode": "full-url",
    "requestUrl": "https://example.cn/api/v1/services/aigc/video-generation/video-synthesis",
    "statusUrlTemplate": "https://example.cn/api/v1/tasks/{taskId}",
    "cancelUrlTemplate": "https://example.cn/api/v1/tasks/{taskId}/cancel",
    "timeoutMs": 120000
  }
}
```

“检查配置”只检查地址、适配器、能力组合与凭据引用，不生成内容；真实操作测试仍需明确批准调用次数和费用边界。

```sh
pnpm exec tsx scripts/cli.ts migrate --test
pnpm db:seed:test
pnpm test:stack
```

测试站点 http://127.0.0.1:5174，API 3100，独立 Mock HTTP 4319，测试验证码 T3ST；测试账号由 `.env.test` 私密提供，不能用开发账号替代。页面明确显示 Mock 标识。test-only 验证码和 Mock 在 production 被拒绝。固定验证码测试不替代开发环境真实图形验证码的人工抽检。

## 构建运行

```sh
pnpm build
pnpm start
```

另一个终端运行 `pnpm start:worker`。API 从 dist/web 提供静态页面；使用同源生产访问时 WEB_ORIGIN 必须和实际浏览器 Origin 一致，生产 APP_ENV 要求 HTTPS 和安全远程连接。不能把开发非 TLS 授权当成公网部署授权。本项目尚未发布公网，也未推送 Git。

## 配置与数据

- 开发与测试使用私密文件中分别指定的 MySQL 数据库、Redis DB 和独立前缀，禁止复用数据目标或全库清理。
- MySQL 使用进程级 mysql2 连接池，按需建立、归还复用，不为每次请求新建连接。`MYSQL_CONNECTION_LIMIT` 通用上限默认 4；`MYSQL_API_CONNECTION_LIMIT`、`MYSQL_WORKER_CONNECTION_LIMIT` 可分别覆盖，留空则继承通用值，合法范围均为 1–20。配置模板采用 API 12／Worker 4，一套服务最多 16 条；多实例需按 `API 实例数 × API 上限 + Worker 实例数 × Worker 上限 + 测试/运维余量` 核对远程库总连接预算。改动需重启相应进程，不修改 MySQL 全局配置。增加连接只减少并发排队，不会消除远程网络往返或接口内部串行查询的耗时。Worker 仅在尚未开始厂商请求前有限重试领取事务，绝不据此重放未知的收费提交。
- MinIO 正式桶 studio；对象 Key、账号与业务会话隔离、上海创建日期、Range、临时缓存／迁移见 [存储说明](docs/STORAGE.md)。浏览器不接触 S3 凭据、objectKey 或临时签名链接。
- 数据库迁移在 packages/database/migrations，记录保存于授权数据库。每连接会话 UTC；应用资产 storageDate 另按 Asia/Shanghai 生成。
- 验收使用 Git 提交、代码清单 SHA-256 和依赖锁定位版本。
- 真实厂商适配分类：OpenAI 文本／图像／语音／视频／向量、Anthropic/Gemini 文本视觉、Cohere Rerank；协议实现不等于任意模型都支持，也不代表已真实联网验证。

## 测试与证据

```sh
pnpm lint
pnpm typecheck
pnpm test:unit
pnpm test:contract
pnpm test:integration
pnpm test:e2e
pnpm build
pnpm exec tsx scripts/security-scan.ts
pnpm exec tsx scripts/cli.ts regression
```

`regression` 是可选的连续稳定性验证工具，不是每次增量修改的默认必跑命令；它会将 unit、contract、integration、E2E 各串行执行三轮并记录源码指纹。任一轮失败、收到停止信号或源码变化都会停止并保留非 PASS 索引。通常先定向验证新增功能，再执行本轮要求的完整回归。Contract、Integration、E2E 和性能脚本需串行占用 Mock 4319，不能同时启动。集成测试使用真实 MySQL、Redis、Worker、MinIO；只模拟外部模型。`pnpm verify` 默认 lint/typecheck/unit/contract/build，不自动调用 Live，不自动清理远程服务。

报告写入 output/：Vitest、时间戳 Integration、Playwright HTML/JSON/截图和脱敏失败 Trace、存储、性能、安全、恢复。E2E retries=0，失败保留并说明修复，不放宽业务断言来刷绿。`pnpm report` 根据实际报告与逐项复核生成验收摘要；原 TEST-PLAN 80 项与 STO-01…14 均保留。

`pnpm test:live` 默认生成 BLOCKED、退出码 2，不发送真实调用。只有本机私密开关和具体批准清单同时存在才运行，限制生成次数／模态／时间窗和费用授权；视频查单额度需额外批准。测试授权不属于产品计费功能。

## 备份与恢复

```sh
pnpm exec tsx scripts/cli.ts backup --test
pnpm exec tsx scripts/cli.ts restore-verify data/backups/指定备份目录 --test
```

备份包含加密凭据、会话与业务内容，目录及文件不可公开。恢复只在私密配置确认的测试库中新建独立 restore_* 表和本轮新 MinIO 测试前缀核对，不替换业务表、不重放任务，不自动删除历史恢复表。对象清理精确限定本轮清单。旧本地资产先执行只读 inventory，取得用户批准后才迁移。

曾遇到 0003 部分迁移（MySQL DDL 隐式提交）。已按信息架构补齐缺失字段／索引，不 DROP；该专用恢复命令为 `pnpm exec tsx scripts/cli.ts repair-storage-migration`（测试附 --test），只应用经检查的缺失部分。一般情况正常 db:migrate；不要把修复命令当成任意迁移回滚工具。

## 本地诊断日志

`pnpm dev:test` 会同时打印并保存 API、Worker、Vite 代理和 AgentScope 服务日志，位置为启动时打印的 `output/logs/<启动时间>-<进程号>/`，分别为 `api.log`、`worker.log`、`web.log`、`agentscope.log`。每次启动新建目录，不覆盖旧日志；目录不进 Git，文件权限 0600。

API 每条请求记录路径、请求 ID、状态和总耗时，并返回 `X-Request-ID`。鉴权分为 `auth.session.lookup`、`auth.workspace.access`、`auth.session.touch`、`auth.workspace.name`。默认保留错误、慢查询和每 30 秒数据库操作汇总；临时设置 `STUDIO_DB_TRACE=true` 可展开每次连接借还及 SQL 操作的脱敏详情。阶段/数据库等待超过 5 秒、HTTP 未返回响应头超过 10 秒会打印等待日志，不隐藏底层错误。

API/Worker 的连接获取上限为 6 秒，单条查询上限为 10 秒，失联连接销毁但不自动重放 SQL（写入结果可能未知）。连接池 30 秒空闲回收，并对当前连接设置 `wait_timeout=120`，不修改 MySQL 全局设置。默认脚本查询上限为 60 秒。Worker 通过 Redis 通知唤醒，保留 30 秒持久化 Outbox 补偿；已安排的厂商查单使用队列延时，不靠高频扫描。空闲概览不轮询，运行结束后关闭事件查询。

模型管理和成员模型选择不依赖额外的 Agent 执行状态读取。工具、Skills、MCP、成员委派在 Agent 配置中授权；缺失目录工具元数据不阻止基础模型绑定或尝试执行，明确不支持的协议/参数仍返回具体错误。可配置不代表已通过 Live 厂商验证。

直接用 `curl --max-time 15 -i http://127.0.0.1:5173/api/auth/me`，再按返回的 `X-Request-ID` 查看 `api.log`；`web.log` 可确认是否经过 Vite。无 Cookie 的 401 不代表已登录链路通过。日志不会记录 Cookie、Authorization、密码、API Key、SQL 参数、模型提示词或响应正文；保留底层 `ETIMEDOUT` / `ECONNRESET` / MySQL 错误码、errno、SQLSTATE 与代码位置。SDK 原始载荷日志不直接释放，运行服务使用结构化访问日志及既有持久事件。

## 仍需用户批准的事项

真实厂商 Key／模型及 Live 次数、费用和时间窗；生产 HTTPS／域名、专用服务凭据、保留期限和上线恢复目标；旧本地资产迁移。详见实际验收报告。未经批准不推送 Git、创建 PR、公开部署、修改桶策略或清理共享服务。
