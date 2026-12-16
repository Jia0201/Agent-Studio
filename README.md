# 软件工程目录

所有现有及后续软件项目统一放在本目录，以 `project/` 为唯一 Git 仓库根目录。
沿用原 `studio` 的 Git 历史和远程配置。主工程分支为 `studio-v2`，协议开发工作树使用 `wip/agent-protocols`。
各项目仍独立构建和部署，但不再创建嵌套 Git 仓库；依赖和运行数据不纳入版本管理。

```text
project/
├── spce/                   工程规范与本机目录管理
├── output/                 本机验证脚本、报告和归档，不提交 Git
├── studio/                 现有平台，保留源码和本机环境
├── studio-contracts/       G1 合同初稿、JSON Schema、样例与测试
├── studio-mcp/             Java MCP 网关、管理接口与受控调用实现
├── studio-platform-java/   Java 平台配置版本与官方对象映射（业务模块尚未全部迁移）
├── studio-agent-java/      官方完整 Service 集成、模型 SPI 与显式补丁
├── studio-web/             独立 React 完整工作台前端及独立 Java 验证入口
├── studio-deploy/          本地隔离启动、验证及旧部署保护
├── deploy-ai-studio.sh     已禁用的历史部署入口，执行即退出
└── .local/                 本机私密配置、工具链和运行状态，不提交 Git
```

`studio-mobile`、`studio-sandbox`、`studio-knowledge` 的独立承接尚未完成。
目录存在、构建通过和业务验收是不同状态；各工程仍需按阶段验收。

## 工作入口

见[本机目录规范](spce/README.md)。本工作树的旧报告路径仅在原验证机上可用，新克隆无需下载历史产物。

- 现有平台：进入 `studio/`，遵循其已有 README；当前目录迁移不等于重启或部署。
- 合同：进入 `studio-contracts/`，`npm ci --ignore-scripts` 后 `npm test`。
- Java MCP：进入 `studio-mcp/`，已有 Java 服务源码；受控测试工具不代表真实业务 MCP 已联调。
- 独立工作台：见 `studio-web/README.md`。默认入口保留原页面；Java 验证入口为 `/java.html`，不能当完整平台替代品。
- 历史部署脚本：`deploy-ai-studio.sh` 已增加退出保护；原脚本归档于 `studio-deploy/legacy/`，不执行远程迁移。
- 多项目编辑：打开外层 `../agent-studio.code-workspace`。
- 本轮方案：`../design/agent-studio-split-20261101/`。
- UI 基准：`../UI物料/Agent-Studio-Dev-Handoff-20260927/`。

## PostgreSQL 接入决策

2026-11-01 用户明确要求官方完整 AgentScope Service 直接使用 `postgres` 管理员账户，
本阶段不以另建专用账户作为启动前提。管理员权限会扩大配置错误和数据库操作的影响范围。
连接密码只通过受保护的运行时配置注入，不写入源码、Git、日志或交付材料。
此决定不授权清库、重建 schema 或对既有数据执行未审查迁移；数据库变更仍先提供备份、
验证及回退步骤，生产执行仍须明确授权。

官方完整 Service 已在独立测试 PostgreSQL 上本地启动，Java 平台使用另行获准的独立
MySQL 测试库；原 Python 运行服务仍保留。受控模型与只读工具链路通过不代表 Live
厂商、生产部署、全部平台模块或 H5 完成。当前不启动旧平台，不切换其数据和会话。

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
