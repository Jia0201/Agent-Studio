# Agent Studio 项目记录

这里记录项目为什么做某项决定、改了什么、如何验证和回退。日常开发规则见 [spce](../spce/README.md)，原始报告与退役脚本见 [output](../output/README.md)。

| 内容 | 入口 |
|---|---|
| 工程和服务边界 | [0001 后端依赖、配置与归档](decisions/0001-backend-boundaries.md) |
| 部署后验收 | [项目与三底座沙箱检查清单](changes/2026-12-14-post-deployment.md) · [可填写的验收记录表](changes/2026-12-14-post-deployment.csv) |
| AgentScope Java | [2026-12-13 升级到 2.0.5、构建与会话兼容](changes/2026-12-13-agentscope-2.0.5.md) |
| 会话沙箱 | [2026-12-14 三底座离线验证、Linux 节点验收与未接入项](changes/2026-12-14-session-sandbox.md) |
| 观测数据 | [0003 独立观测库与 100 张明细分表](decisions/0003-observability-shards.md) · [2026-12-14 分表验证、采集与评测回溯](changes/2026-12-14-observability.md) |
| 安全与数据迁移 | [凭据保护与平台边界](changes/2026-12-14-credential-storage.md) · [历史凭据及回执](changes/2026-12-14-credential-masks.md) · [Skill 归档](changes/2026-12-14-skill-archive.md) · [评测存储](changes/2026-12-14-eval-storage.md) |
| 平台 MySQL | [正式结构切换](changes/2026-12-15-platform-cutover.md) · [0002 分库迁移与权限边界](decisions/0002-platform-mysql.md) · [早期表和接口](changes/2026-12-13-platform-mysql.md) · [MySQL 8.0 演练与回退](changes/2026-12-13-mysql8-exercise.md) |
| Java 平台启动与运行 | [Spring Boot、线程池、日志和验收](changes/2026-12-13-platform-boot.md) |
| 工作台登录 | [2026-12-13 验证码过期后随鼠标操作刷新](changes/2026-12-13-login-captcha.md) |
| 首页创建助手 | [2026-12-15 Responses 协议与真实草稿验证](changes/2026-12-15-builder-responses.md) · [手动编辑同步与个人默认模型](changes/2026-12-14-builder-sync.md) · [默认模型数据库增量](changes/2026-12-14-user-model-defaults-db.md) · [2026-12-14 数据库、内置助手与操场联调](changes/2026-12-14-builder-runtime.md) · [2026-12-13 对话创建、会话权限与内置智能体只读页](changes/2026-12-13-builder.md) |
| 智能体创建 | [团队委派确认与独立预览](changes/2026-12-14-agent-tool-confirmation.md) · [执行策略入库与验证](changes/2026-12-14-agent-strategy-storage.md) · [早期交互预览](changes/2026-12-14-agent-creation.md) |
| 智能体验 | [2026-12-13 独立 H5 预览与已发布首页绑定](changes/2026-12-13-h5.md) |
| 本地预览 | [2026-12-13 重启与临时端口](changes/2026-12-13-preview.md) |
| 开发规范 | [2026-12-14 防御性编程与凭据保护](changes/2026-12-14-spce-security.md) · [2026-12-12 分主题整理开发规范](changes/2026-12-12-spce.md) |
| 后端工程 | [2026-12-12 后端重构与仓库整理](changes/2026-12-12-backend.md) |
| 初始迁移与数据库决策 | [2026 年 11 月仓库与测试库记录](history/2026-11/REPOSITORY-AND-DB-DECISIONS.md) |
| 早期差异清单及阶段验证 | [2026 年 11 月历史资料](history/2026-11/) |
| 构建、启动及环境 | [当前后端工程说明](../studio-deploy/BACKENDS.md) |

## 新增记录

- `decisions/编号-主题.md` 记录状态、背景、候选方案、选定方案、影响、替代关系和回退条件。
- `changes/YYYY-MM-DD-主题.md` 记录代码和配置改动、关联决策、受影响的接口与数据、验证命令及结果、未验证项和回退操作。
- 旧记录移入 `history/YYYY-MM/`。历史路径、版本、证据和当时结论按原文保留。根据[迁移清单](../output/archive/2026-12-12/manifest.tsv)查找已移动的文件，避免直接复用旧命令。

更新索引时一并检查引用。敏感数据及未脱敏日志不得写入文档。
