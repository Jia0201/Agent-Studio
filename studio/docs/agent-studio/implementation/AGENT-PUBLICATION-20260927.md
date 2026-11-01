# 智能体保存、发布与外部流式接口

## 当前交付流程

成员配置支持内置图标和 PNG/JPEG/WebP 上传（5MB，重新编码 WebP、私有 MinIO、账户与空间鉴权）。图标保存到成员草稿；不改变历史执行快照。模板复制不复制私人上传资产引用。

- 单智能体保存：应用名称与成员名称在同一数据库事务更新，遵循原草稿 If-Match 修订校验。
- 多智能体：独立填写应用名称；成员名称变化不覆盖应用名。从单成员新增成员时提示填写新的应用名。旧客户端不传应用名时保留原名。
- 保存成功自动进入版本与部署；失败留在编辑页。左上返回按钮沿用未保存确认。
- 点击“发布智能体”：自动冻结草稿 → 内部 Python 加载配置并实际构造 AgentScope Agent/Model → 创建受保护发布身份 → 原子更新版本入口。步骤重试使用相同幂等键，入口更新仍有修订冲突检查。

加载预检不调用模型、不调用外部工具，不用虚构成功 Run 绕过发布。发布记录保存 `runtime-configuration-loaded`、源码/镜像构建标识、版本内容哈希和对象构造证据。实际模型、Skill/MCP 加载及记忆仍在正式运行时执行。未通过预检不切换旧入口；中途失败可能保留不可变候选版本，供重试使用。历史会话固定原发布版本。

## 外部调用

发布页面自动显示：

```text
POST /agent/chat_stream/{workspaceId}/{applicationId}
Authorization: Bearer YOUR_API_KEY
Idempotency-Key: caller-generated-unique-request-id
Content-Type: application/json

{"input":"你好"}
```

这里 Agent_ID 是应用 ID，不是内部成员 key。后续对话带 `sessionId`，新消息必须使用新幂等键。请求接收不等于执行完成。

响应为 SSE：`run.started`、`message.delta`、`run.progress`、`run.completed` / `run.failed`。只输出用户回复和必要运行标识，不透传模型请求、提示词快照或工具原始载荷。断开不取消后台执行；连接最多 5 分钟。`run.pending` 或断线后，用**原幂等键、原 input/原 sessionId（首次未传则仍不传）**和 `after` 游标重连，不产生第二次模型调用。`run.completed.text` 是最终完整回复。

默认每密钥每分钟 30 次、4 条同时连接，另有 IP 请求限流。调用授权按密钥创建者的当前账户/租户/空间成员资格与选定应用重新校验。不同密钥不能接管彼此会话。

## API Key 管理

入口：系统设置 → API Key 管理。

- 当前空间、当前账户的应用明确多选，期限 1～365 天。
- 256 位随机 secret；数据库只存 HMAC，不存完整明文。
- 创建响应只显示一次，列表仅显示掩码；不存入浏览器 localStorage。
- 支持撤销、到期、最近使用时间；撤销不强制重做或取消已接收的运行。
- 与厂商 API 凭据完全分开；拒绝通过 URL 查询参数传密钥；公网反向代理必须配置 HTTPS，禁止在公开前端嵌入密钥。

## 本地启动与迁移

沿用获准 `.env.test` 远程数据库/Redis/MinIO，不启动本地数据库或 Docker。

1. 用现有私密环境注入脚本设置远程测试目标确认，运行 `pnpm exec tsx scripts/agent-publication-migrate.ts` 预览。
2. 加 `--apply` 只执行 `0020_agent_api_keys.sql`。脚本核对全部历史迁移指纹，发现其他待迁移内容会拒绝混合执行。
3. `pnpm dev` 在未指定外部 Runtime 时一并启动本地 Python 8091、API、Worker 和 Vite。复用锁定 `.venv`，不自动安装依赖。服务身份密钥仅在本次启动进程环境传递。

本地构建标识由 Runtime 源码/依赖声明指纹生成，不冒充 Docker 镜像摘要。Runtime 源码修改后需要重启并重新发布对应应用。独立生产运行继续使用显式配置的 Runtime 服务和受控镜像构建身份。

## 回退与证据边界

代码回退时保留新增密钥表，不删密钥记录、应用或历史版本。可在版本页切换已发布历史入口（需兼容当前 Runtime 构建）；已建立会话保持原版本。

验收分层：纯合同和 UI fixture；真实远程测试库/MinIO；本地受控厂商 HTTP + 正式 AgentScope + Worker/SSE。Live 厂商与公网/Docker 部署不在本轮执行范围，不以预检成功代替这些结果。

### 本轮实测（2026-09-27）

| 验收 | 结果 / 证据 |
| --- | --- |
| 名称、图标字段、API Key 格式、输出投影等合同 | 25 项通过；`output/vitest/results.json` |
| 名称同事务更新、并发保存、隔离、边界值 | 5 项真实 MySQL 测试通过；`tests/integration/agent-applications.test.ts` |
| 图标上传和读取 | 实际远程 MinIO 写入、鉴权读取、草稿引用及非法资产拒绝通过；本轮临时资产已清理 |
| 一键发布 → API Key → 正式 Worker/Python → SSE | 2 项本批集成测试通过；`output/integration/agent-publication-20260927/results.json`。发布阶段无模型请求，调用阶段只有 1 次受控厂商请求；重连不重复调用，撤销/过期/空间/会话隔离通过 |
| Python 发布加载入口 | 真正构造锁定 AgentScope 对象的 1 项测试通过，未联网调用模型；`apps/agent-runtime/tests/test_publication.py` |
| React 交互 | 4 项 Playwright fixture 用例通过；`output/playwright/studio-ui-20260927/results.json`。含成员参数回归、保存刷新、单/多名称、图标、发布及密钥管理 |
| 扩展回归 | **不是全绿**：首次完整 Agent 生产路径检查存在 Skills/记忆等待超时、主管协作预期未满足；还发现测试端口与本地 5173 冲突、旧按钮名、共享请求计数和 DELETE fixture 正文问题。后四项测试配置已修正；本批关键链路已独立复验，其余不宣称通过。初次完整报告保留于 `output/integration/latest/results.json` |
| Live / Docker / 公网发布 | NOT RUN，未产生真实厂商费用，未推送代码或部署公网 |

界面截图：`output/playwright/studio-ui-20260927/member-icon.png`、`agent-published.png`、`api-key-management.png`（fixture 数据，不是 Live 证明；密钥截图仅包含掩码）。
