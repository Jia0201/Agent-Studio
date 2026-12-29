# Agent Studio 项目记录

这里记录项目为什么做某项决定、改了什么、如何验证和回退。日常开发规则见 [spce](../spce/README.md)。原始报告与退役脚本仅保存在本机。

| 内容 | 入口 |
|---|---|
| 开源准备 | [2026-12-30 共享依赖升级与打包复核](changes/2026-12-30-dependency-refresh.md) · [2026-12-30 观测服务权限与安装复核](changes/2026-12-30-observability-readiness.md) · [2026-12-30 知识服务本地启动与专项复核](changes/2026-12-30-knowledge-startup.md) · [2026-12-29 开源前检查与发布条件](changes/2026-12-29-open-source-readiness.md) |
| 内置创建助手 | [2026-12-28 首页创建助手的任务设计和资源查询](changes/2026-12-28-builder-instructions.md) · [首页、卡片、Skill 和评测续聊、工具与统一观测](changes/2026-12-27-builder-conversation.md) · [2026-12-27 首页多轮草稿、团队提案与评测工具事件](changes/2026-12-27-builtin-agent-compatibility.md) · [2026-12-26 首页、Skill 与卡片的统一预注册](changes/2026-12-26-builtin-builder-preload.md) |
| 模型网关 | [2026-12-26 本机预览端点授权](changes/2026-12-26-preview-model-endpoints.md) · [2026-12-26 内部模型调用、流量管理与迁移](changes/2026-12-26-model-gateway.md) |
| 工具 | [2026-12-27 自定义工具、试运行和成员绑定](changes/2026-12-27-custom-tools.md) |
| 脚本沙箱 | [2026-12-30 沙箱开源专项复核与修复](changes/2026-12-30-sandbox-readiness.md) · [2026-12-26 对话编程与七天工作区](changes/2026-12-26-sandbox-programs.md) |
| 系统设置 | [2026-12-27 API Key 编辑与网关限额](changes/2026-12-27-api-keys-gateways.md) · [MCP 共享限流](changes/2026-12-27-mcp-rate-limit.md) · [2026-12-26 底座能力、运行策略与 API Key 授权](changes/2026-12-26-system-settings.md) |
| 智能体验 | [2026-12-27 H5 逐字显示](changes/2026-12-27-experience-reply.md) · [2026-12-26 预览连接、回复增量与历史分页](changes/2026-12-26-experience-chat.md) · [2026-12-24 登录预览的知识库权限和会话隔离](changes/2026-12-24-experience-preview.md) |
| 智能体执行 | [2026-12-26 执行网关 WebSocket 提交和事件推送](changes/2026-12-26-gateway-turn-websocket.md) · [2026-12-23 统一执行网关、流式回复和附件](changes/2026-12-23-agent-gateway.md) |
| 底座会话 | [模型窗口、循环干预与中断恢复](changes/2026-12-27-harness-reliability.md) · [2026-12-23 AgentScope、Pi、ADK 的上下文存储与恢复](changes/2026-12-23-native-session-storage.md) |
| 评测后端 | [2026-12-23 评测配置、Spring 事务、统一构建与部署](changes/2026-12-23-evaluation-configuration.md) |
| 提示词管理 | [卡片展示、模板来源与本机目录隔离](changes/prompt-templates.md) |
| 数据库性能 | [2026-12-23 Agent 保存与 MCP 目录耗时](changes/2026-12-23-platform-database-latency.md) |
| 工作台交互 | [2026-12-27 卡片操作、资源管理、对话与异常提示](changes/2026-12-27-workbench-motion.md) |
| 工作台分页 | [2026-12-23 统一底部分页、每页 12／24／48 项与旧链接处理](changes/2026-12-23-directory-pagination.md) |
| MCP 管理 | [2026-12-23 目录筛选、卡片、真实接入和网关规则](changes/2026-12-23-mcp-directory.md) |
| 原生多智能体 | [2026-12-27 成员续聊、状态和互通](changes/2026-12-27-team-conversations.md) · [2026-12-26 主智能体规划与三套底座协作](changes/2026-12-26-native-teams.md) |
| 历史应用模型分工 | [2026-12-23 三类模型、成员与会话版本](changes/2026-12-23-agent-model-roles.md) |
| 模型广场 | [视觉附件与媒体预览](changes/2026-12-23-playground-vision.md) · [2026-12-23 临时调参和厂商默认值](changes/2026-12-23-playground-parameters.md) · [2026-12-22 工具栏、对话输入与 JEV 单选决策](changes/2026-12-22-playground-layout.md) |
| Agent 操场 | [2026-12-27 成员设置与输入上限](changes/2026-12-27-agent-member-settings.md) · [2026-12-23 创建业务目标与广场会话栏](changes/2026-12-23-agent-gallery-header.md) · [2026-12-22 应用与外部连接草稿分页](changes/2026-12-22-agent-application-pagination.md) · [分页接口](../studio-contracts/docs/agent-directory.md) |
| 工作台与首页 | [2026-12-22 首页小熊、资源入口、模型分页与错误提示](changes/2026-12-22-home-resources.md) · [模型管理查询约定](../studio-contracts/docs/deployment-directory.md) |
| AI 对话首页与智能体验 | [2026-12-27 首页配置、图标与会话记录](changes/2026-12-27-home-editor.md) · [2026-12-22 主列表分页与状态筛选](changes/2026-12-22-experience-pagination.md) · [查询约定](../studio-contracts/docs/experience-directory.md) |
| 模型管理 | [2026-12-22 填写 Key 后查询厂商最新模型](changes/2026-12-22-provider-models.md) |
| 客服 Agent 实测 | [2026-12-22 创建与多轮对话、修复 Debug 模型调用配对](changes/2026-12-22-customer-agent-debug.md) |
| 创建助手故障处理 | [2026-12-22 区分运行服务不可用与整会话隔离失败](changes/2026-12-22-builder-admission.md) |
| 智能体图标 | [2026-12-20 应用与成员的角色头像](changes/2026-12-20-agent-icons.md) |
| Agent 对话与权限策略 | [2026-12-17 调试与广场对话、历史分页和回复顺序](changes/2026-12-17-agent-chat-workbench.md) · [历史会话接口](../studio-contracts/docs/agent-debug-sessions.md) |
| 调试对话正文 | [2026-12-23 脱敏采集、分表存储与空间成员检索](changes/2026-12-23-observation-turn-content.md) |
| 观测中心 | [2026-12-23 链路视图、Debug 与模型用量](changes/2026-12-23-observation-workspace.md) |
| Debug 与观测关联 | [2026-12-17 Trace ID、Session ID 与调试运行上报](changes/2026-12-17-debug-observation-correlation.md) |
| 三底座会话与记忆 | [2026-12-22 对话压缩钩子、管理员设置和触发记录](changes/2026-12-22-context-compaction-hook.md) · [2026-12-19 Pi 与 ADK 预热、增量回复和发布](changes/2026-12-19-runtime-parity.md) · [执行网关存储、原生压缩与 Redis](changes/2026-12-16-runtime-storage.md) |
| 智能体评测 | [2026-12-27 评测工作台、评测集与批量执行](changes/2026-12-27-evaluation-workspace.md) · [0006 任务执行与报告](decisions/0006-evaluation-batches.md) · [统一使用 Agent 执行网关](changes/evaluation-agent-gateway.md) · [后续待办](changes/evaluation-backlog.md) · [2026-12-23 真实机评与失效版本检查](changes/2026-12-23-evaluation-live.md) · [评测入口、工作区与联调](changes/2026-12-23-evaluation-ui.md) · [2026-12-19 文档生成、整批确认与机评复核](changes/2026-12-19-evaluation-agents.md) · [接口约定](../studio-contracts/docs/evaluation-access.md) |
| 评测与观测联调 | [2026-12-16 工作台鉴权、MySQL 专库与重启回读](changes/2026-12-16-eval-observation-preview.md) |
| 工作树差异补齐 | [2026-12-16 外部 Agent 草稿、Anthropic 与数据库访问](changes/2026-12-16-worktree-integration.md) |
| 本地产物与配置 | [2026-12-16 停止跟踪 output，隔离本机私密配置](changes/2026-12-16-local-artifacts.md) |
| Agent 编排与发布 | [2026-12-16 配置校验、资源选择、版本与发布](changes/2026-12-16-agent-editor-release.md) · [开放接口调用说明](../studio-contracts/docs/external-agent-v1.md) |
| 工程和服务边界 | [0001 后端依赖、配置与归档](decisions/0001-backend-boundaries.md) |
| 评测服务 | [2026-12-16 统一使用 studio-eval-java](changes/2026-12-16-eval-service.md) |
| A2UI 动态卡片 | [2026-12-30 开源前的依赖、许可与回执检查](changes/2026-12-30-a2ui-open-source.md) · [2026-12-20 卡片库、草稿与空间发布](changes/2026-12-20-a2ui-card-library.md) · [2026-12-19 卡片设计助手与跨端视觉](changes/2026-12-19-a2ui-card-designer.md) · [2026-12-15 接入官方 @a2ui/react 与动态拼装开关](changes/2026-12-15-a2ui-dynamic-cards.md) |
| 知识库 | [2026-12-29 合并生成与精排复测](changes/2026-12-29-knowledge-query-ranking.md) · [加工、检索试算与单库图谱](changes/2026-12-29-knowledge-retrieval.md) · [2026-12-28 自动查询与工作台动效](changes/2026-12-28-knowledge-query.md) · [0007 知识库摘要](decisions/0007-knowledge-query-context.md) · [增强检索、图文加工和共享范围](changes/knowledge-enhanced.md) · [2026-12-15 租户共享、文本检索、脚本分析和引用](changes/2026-12-15-knowledge.md) |
| 部署后验收 | [项目与三底座沙箱检查清单](changes/2026-12-14-post-deployment.md) · [可填写的验收记录表](changes/2026-12-14-post-deployment.csv) |
| AgentScope Java | [2026-12-13 升级到 2.0.5、构建与会话兼容](changes/2026-12-13-agentscope-2.0.5.md) |
| 会话文件 | [2026-12-15 附件、模型输入与生成文件](changes/2026-12-15-session-files.md) |
| 对话脚本 | [2026-12-15 按需执行、单次审批和沙箱文件回传](changes/2026-12-15-agent-python.md) |
| 会话沙箱 | [2026-12-16 AgentScope 团队与单人成员路由](changes/2026-12-16-agentscope-execution-routing.md) · [2026-12-15 默认仅执行时隔离](changes/2026-12-15-execution-isolation.md) · [2026-12-15 在线隔离、脚本审批、验收与回退](changes/2026-12-15-session-sandbox.md) · [2026-12-14 三底座离线验证](changes/2026-12-14-session-sandbox.md) |
| 观测数据 | [观测与评测 MySQL 启动及切换](changes/2026-12-15-observation-evaluation-mysql.md) · [0003 独立观测库与 100 张明细分表](decisions/0003-observability-shards.md) · [2026-12-14 分表验证、采集与评测回溯](changes/2026-12-14-observability.md) |
| 安全与数据迁移 | [凭据保护与平台边界](changes/2026-12-14-credential-storage.md) · [历史凭据及回执](changes/2026-12-14-credential-masks.md) · [Skill 归档](changes/2026-12-14-skill-archive.md) · [评测存储](changes/2026-12-14-eval-storage.md) |
| 平台 MySQL | [正式结构切换](changes/2026-12-15-platform-cutover.md) · [0002 分库迁移与权限边界](decisions/0002-platform-mysql.md) · [早期表和接口](changes/2026-12-13-platform-mysql.md) · [MySQL 8.0 演练与回退](changes/2026-12-13-mysql8-exercise.md) |
| Java 平台启动与运行 | [Spring Boot、线程池、日志和验收](changes/2026-12-13-platform-boot.md) |
| 工作台登录 | [2026-12-13 验证码过期后随鼠标操作刷新](changes/2026-12-13-login-captcha.md) |
| Skill 智能创建 | [2026-12-26 系统内置的创建与验证规范](changes/2026-12-16-skill-builder-live.md#内置-skill-创建助手) · [2026-12-16 独立助手、流式执行、草稿调试与发布版评测](changes/2026-12-16-skill-builder-live.md) · [2026-12-15 对话生成、预览、沙箱验证和版本升级](changes/2026-12-15-skill-builder.md) |
| 首页创建助手 | [2026-12-26 消息排队、对话切换底座与子智能体布局](changes/2026-12-26-builder-queue.md) · [2026-12-22 默认模型、主智能体描述和模型分工评估](changes/2026-12-22-builder-default-and-roles.md) · [2026-12-20 首页小熊、背景和管理入口](changes/2026-12-20-home-art.md) · [2026-12-16 精简首页提示和入口](changes/2026-12-16-home-simplify.md) · [流式回复、执行底座和成员挂载](changes/2026-12-15-builder-stream-runtime-bindings.md) · [主从协作与配置预览](changes/2026-12-15-builder-supervisor-preview.md) · [2026-12-15 Responses 协议与真实草稿验证](changes/2026-12-15-builder-responses.md) · [手动编辑同步与个人默认模型](changes/2026-12-14-builder-sync.md) · [默认模型数据库增量](changes/2026-12-14-user-model-defaults-db.md) · [2026-12-14 数据库、内置助手与操场联调](changes/2026-12-14-builder-runtime.md) · [2026-12-13 对话创建、会话权限与内置智能体只读页](changes/2026-12-13-builder.md) |
| 智能体创建 | [团队委派确认与独立预览](changes/2026-12-14-agent-tool-confirmation.md) · [执行策略入库与验证](changes/2026-12-14-agent-strategy-storage.md) · [早期交互预览](changes/2026-12-14-agent-creation.md) |
| 附件与图片识别 | [2026-12-15 私有附件管理、按需 OCR 与视觉问答](changes/2026-12-15-asset-analysis.md) |
| 智能体验 | [2026-12-13 独立 H5 预览与已发布首页绑定](changes/2026-12-13-h5.md) |
| 本地预览 | [2026-12-13 重启与临时端口](changes/2026-12-13-preview.md) |
| 开发规范 | [2026-12-22 前后端开发与联调](changes/2026-12-22-spce-development.md) · [2026-12-14 防御性编程与凭据保护](changes/2026-12-14-spce-security.md) · [2026-12-12 分主题整理开发规范](changes/2026-12-12-spce.md) |
| 后端工程 | [2026-12-12 后端重构与仓库整理](changes/2026-12-12-backend.md) |
| 初始迁移与数据库决策 | [2026 年 11 月仓库与测试库记录](history/2026-11/REPOSITORY-AND-DB-DECISIONS.md) |
| 早期差异清单及阶段验证 | [2026 年 11 月历史资料](history/2026-11/) |
| 构建、启动及环境 | [当前后端工程说明](../studio-deploy/BACKENDS.md) |

## 新增记录

- `decisions/编号-主题.md` 记录状态、背景、候选方案、选定方案、影响、替代关系和回退条件。
- `changes/YYYY-MM-DD-主题.md` 记录代码和配置改动、关联决策、受影响的接口与数据、验证命令及结果、未验证项和回退操作。
- 旧记录移入 `history/YYYY-MM/`。历史路径、版本、证据和当时结论按原文保留。迁移清单随原始材料在本机归档，避免直接复用旧命令。

更新索引时一并检查引用。敏感数据及未脱敏日志不得写入文档。
