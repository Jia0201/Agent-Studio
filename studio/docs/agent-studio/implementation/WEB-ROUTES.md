# 工作台路由规范

界面使用语义化 Hash 路由，仍可部署在现有站点子目录，不需要调整服务器重写规则。`Pxx` 仅作为内部设计页标识，不再作为显示地址。

唯一注册入口：`apps/web/src/routes.ts`。页面跳转使用 `studioHref`，Agent 子视图使用 `agentHref`，模型业务使用 `modelHref`。历史链接由 `readStudioLocation` 兼容解析，并通过 replaceState 规范化，不多增加一条浏览器历史记录。

| 页面 | 规范地址 |
| --- | --- |
| 首页 | `#/home` |
| Agent 广场、详情 | `#/explore/agents`、`#/explore/agents/detail?id=…` |
| 模型广场 | `#/playground/chat` |
| 视觉、图像、音频、视频、向量 | `#/playground/text`、`image`、`audio`、`video`、`vector`（同前缀；向量受原功能开关控制） |
| 智能体验 | `#/experience?home=…&session=…` |
| Agent 操场、创建应用 | `#/agents`、`#/agents/new` |
| Agent 协作、成员配置 | `#/agents/orchestration`、`#/agents/members` |
| 对话调试、手机预览 | `#/agents/debug`、`#/agents/preview` |
| 执行链路、上下文 | `#/agents/trace`、`#/agents/context` |
| 测试对比、发布 | `#/agents/tests`、`#/agents/releases` |
| 外部 Agent | `#/agents/external` |
| 模板中心 | `#/templates` |
| AI 对话首页 | `#/mobile-home?home=…` |
| 卡片配置、编辑 | `#/cards`、`#/cards/edit?id=…` |
| Skills、包编辑入口 | `#/skills`、`#/skills/edit` |
| MCP 管理、工具入口 | `#/mcp`、`#/mcp/tools` |
| 提示词模板、模型管理 | `#/prompts`、`#/models` |
| 记忆、知识服务 | `#/memory`、`#/knowledge` |
| 观测中心、历史、用量 | `#/observability`、`#/observability/history`、`#/observability/usage` |
| 租户与空间、系统设置 | `#/spaces`、`#/settings` |

Agent 地址中的 `application`、`deployment`、`release`、`session`、`run` 等查询参数继续保留；旧 `view` 由路径替代。资源子视图继续复用已有组件，不改变数据权限或业务接口。

- 每次密码登录成功后进入 `#/home`，不恢复登录前遗留的业务页。
- 已登录时刷新或打开合法深链接保留目标页面；不能在每次身份查询时强制跳首页。
- 页面标题使用“页面名 · AgentStudio”，登录页恢复登录品牌标题。
- 顶栏不显示 Mock、开发或测试环境徽标；后端环境、执行模式、安全检查不变。
- 本次不涉及数据库迁移、环境切换或真实模型调用。
