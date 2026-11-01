# 软件工程目录

所有现有及后续软件项目统一放在本目录，以 `project/` 为唯一 Git 仓库根目录。
沿用原 `studio` 的 Git 历史和远程配置，当前改造分支为 `studio-v2`。
各项目仍独立构建和部署，但不再创建嵌套 Git 仓库；依赖和运行数据不纳入版本管理。

```text
project/
├── .git/                   原 studio 的完整 Git 历史及远程配置
├── studio/                 现有平台，保留源码和本机环境
├── studio-contracts/       G1 合同初稿、JSON Schema、样例与测试
├── studio-mcp/             Java MCP 工程，当前为依赖准备阶段
├── deploy-ai-studio.sh     历史部署脚本，未在本轮执行
└── .local/toolchains/      本机验证工具，不提交 Git
```

后续按阶段在这里建立 `studio-platform-java`、`studio-agent-java`、`studio-web`、
`studio-mobile`、`studio-sandbox`、`studio-knowledge`、`studio-deploy`。
这些尚未建立的项目不是已实现功能，不用空目录作交付。

## 工作入口

- 现有平台：进入 `studio/`，遵循其已有 README；当前目录迁移不等于重启或部署。
- 合同：进入 `studio-contracts/`，`npm ci --ignore-scripts` 后 `npm test`。
- Java MCP：进入 `studio-mcp/`，已有锁定依赖的 `pom.xml`；尚无服务入口，不能把 Maven 空构建成功当运行验收。
- 历史部署脚本：`deploy-ai-studio.sh` 仍面向原 main 根布局，尚未适配本分支，不作为 v2 启动或部署入口。
- 多项目编辑：打开外层 `../agent-studio.code-workspace`。
- 本轮方案：`../design/agent-studio-split-20261101/`。
- UI 基准：`../UI物料/Agent-Studio-Dev-Handoff-20260927/`。

## PostgreSQL 接入决策

2026-11-01 用户明确要求官方完整 AgentScope Service 直接使用 `postgres` 管理员账户，
本阶段不以另建专用账户作为启动前提。管理员权限会扩大配置错误和数据库操作的影响范围。
连接密码只通过受保护的运行时配置注入，不写入源码、Git、日志或交付材料。
此决定不授权清库、重建 schema 或对既有数据执行未审查迁移；数据库变更仍先提供备份、
验证及回退步骤，生产执行仍须明确授权。

当前目录尚无 `studio-agent-java` 官方完整 Service 的可启动实现；旧 Python 运行服务
不是该 Java Service，不能通过修改其数据库连接冒充完成接入。账户选择确认不代表启动成功。

## 迁移边界

2026-11-01 从外层同名目录原地移动，未复制替换 `.git`，未删除任何业务配置或数据库数据。
旧路径 `/Users/ahs/project/Agents/AI-Studio/studio` 已改为
`/Users/ahs/project/Agents/AI-Studio/project/studio`，没有留下旧目录兼容符号链接。
已关闭的终端、IDE 收藏和外部自动化如仍记住旧绝对路径，需要改用新入口。
历史报告正文中的旧路径是当时记录，不应直接作为新启动命令。

## Git 根目录调整（2026-11-01）

按最新 D01 决策，原 `studio/.git` 已移至本目录。原 HEAD
`680e5f9fc600bb43eeb4ff928239e220b4a0dcd6`、分支、标签及远程配置保持不变；
没有重写历史。原有 1067 个跟踪文件按 `studio/` 前缀记录为移动，
同时保留交接脚本的路径修正。本次按用户要求将目录迁移、合同初稿及 MCP 依赖准备
提交到 `studio-v2`；这不代表 Java MCP 服务或完整 AgentScope Service 已实现。

`studio-contracts` 和 `studio-mcp` 原本没有提交历史，其 Git 元数据可恢复备份位于
`.local/git-migration-backups/root-20261101-14T4sP/`，同处保存迁移前的索引。
该目录被忽略，不得提交或发布；新项目文件现在由本仓库统一管理。

以下仅适用于尚未提交的原始迁移现场；提交后不可用旧索引覆盖当前工作区。
在尚未新增提交、暂存内容或其他改动的前提下，回退本次 Git 根目录调整可将
根目录 `.git` 移回 `studio/.git`，恢复备份中的 `original-index`，再将
`contracts.git`、`mcp.git` 分别移回原项目的 `.git`。如已有后续工作，先保存并核对差异，
不要直接覆盖索引。业务文件无需搬动，不涉及数据库回滚。

注意：历史提交仍采用原仓库根布局。查看旧版优先使用 `git show` 或单独 worktree，
不要在当前目录直接切换旧版并期待仍保持 `studio/` 子目录布局。
