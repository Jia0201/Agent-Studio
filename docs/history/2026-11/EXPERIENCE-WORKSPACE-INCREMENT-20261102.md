# 体验应用、Skills 与 MCP 工作区增量

本文记录本次源码接线和验收边界，最终测试批次以 `studio-deploy/evidence` 的实际报告为准。原平台未启动，不修改原业务库，不增加重复的 Run 状态机。

后续 Skill 固定版本参考文件适配见 [SKILL-REFERENCE-INCREMENT-20261102.md](SKILL-REFERENCE-INCREMENT-20261102.md)。本文保留第一批冻结制品的测试记录，不把后续未部署代码计入第一批线上能力。

## 体验应用

- 管理配置、发布指针、一次性授权票据、独立消费者身份和会话绑定保存在现有 Java 平台资源/版本表。没有新增 DDL。
- 访客、客户和工作台预览是不同消费者；消费令牌不能访问管理或 Debug。客户由接入方后端凭独立集成密钥交换票据，不能由浏览器声明任意客户身份。
- 官方 AgentScope Service 保持 Run、实际事件和执行状态的唯一写入方。`GrantedExperienceExecution` 以资源所有者读取固定配置，以独立消费者命名空间调用官方服务；没有共享发布者聊天身份。
- 新会话使用当前发布配置，既有会话保留自己的固定快照。旧预览历史读取不依赖当前草稿能否发布。
- 取消按会话和 Run 保留唯一投递意图及回执；结果未知返回 `409 CANCEL_RESULT_UNKNOWN`，不自动重新投递，不把接受取消等同于执行已取消。
- 准备锁采用固定 128 个永久条带；官方客户端的已确认命名空间与已成功 staging 缓存各最多 256 项。缓存驱逐后重新核对官方权威，不改动已注册 Agent 的版本绑定，也不缓存或驱逐持久未知投递记录。
- 管理端预览历史：`GET /api/studio/experiences/{id}/preview/sessions`、`/{sessionId}`、`/{sessionId}/evidence`。只允许当前管理用户自己的预览身份。
- 独立 H5 使用 `/preview/{id}` 或 `/e/{publicId}`。公开访客不要求工作台登录；客户身份需要接入方授权。令牌仍仅存内存，匿名访客刷新或过期后不承诺恢复旧匿名身份。
- H5 开发/预览和独立生产 Node 入口均按发布记录设置 HTTP `frame-ancestors`；浏览器查询参数不能扩大嵌入范围。静态 `dist` 直接托管不能代替该策略。

## Skills

`/api/skill-workspaces` 使用现有资源表保存草稿修订、文件索引和摘要，MinIO 保存内容包；发布后写入同一 Skill ID 的不可变 `agent-resource` 版本。`save` 与 `publish` 是独立操作。

新增 JSON/ZIP 导入、显式文件冲突处理、Base64 二进制文件、历史导出、静态校验与 Python 格式候选。文件上限为 128 个、单文件 1 MiB、总内容 2 MiB。ZIP 不解压到宿主目录，拒绝路径越界和链接。

第一次编辑旧版 Skill 时，`expectedRevision="0"` 必须同时提交打开详情时的 `basePublishedRevision`；文件上传前后都核对基线，避免旧内容覆盖期间发布的新版本。已有草稿使用草稿修订号并发控制。列表只读取分页元数据，不下载文件包。

`STUDIO_SKILL_RUFF_PATH` 指向可信 Ruff 0.14.3。上传 Python 仅作为静态分析输入，不执行脚本、不安装依赖。Markdown 使用平台固定规范检查，不宣称已接入 markdownlint 或 Markdown 格式化。

无沙箱时脚本草稿可以保存，不能发布为可执行版本。当前执行服务不能读取的必需附件引用会明确阻止发布；上传归档不等同于运行时文件访问已开放。

## MCP

`/api/studio/mcp-workspaces` 管理两个来源：已有 Streamable HTTP MCP，以及同步 JSON HTTP API 工具映射。浏览器保存配置后才能按固定草稿进行发现/测试，不能绕过平台把任意目标直接交给执行服务。

`/api/studio/mcp-credentials` 管理独立上游凭据；普通响应只有引用和掩码。管理凭据、网关内部身份与 Agent 工具消费身份分开。正式版本保留固定目录摘要及凭据版本引用。

未知工具调用以原 operationId 或原 Idempotency-Key 只读核对。明确未执行的参数/策略拒绝和未知结果分开；成功 HTTP 状态不自动等于工具业务成功。HTTP 工具需要网关操作者批准完整工具定义摘要，不能通过页面自报只读获得权限。

## 构建、启动与停用

Java 构建命令沿用平台 README 的固定 JDK/Maven；先 `studio-contracts` install，再平台 package。静态 Python 测试额外传入 `-Dstudio.test.ruff=<可信 Ruff 0.14.3 绝对路径>`。

本地可复制的验证命令（不启动共享服务）：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
npm --prefix studio-contracts test
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 .local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s .local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
 -f studio-contracts/pom.xml install
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 .local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s .local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
 -Dstudio.build.directory=/Users/ahs/project/Agents/AI-Studio/project/.local/verification/workspaces-20261102/platform \
 -Dstudio.test.ruff=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/skill-checks/bin/ruff \
 -f studio-platform-java/pom.xml package
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 .local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s .local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
 -f studio-mcp/pom.xml package
pnpm --dir studio-mobile test
pnpm --dir studio-mobile build
```

H5：`pnpm typecheck && pnpm build && pnpm test`；生产入口 `pnpm start`，开发入口 `pnpm dev`。`server.mjs` 只代理 `/api/mobile/`，移除管理 Cookie，不代理管理接口。

平台的 `studio.build.directory` 默认仍为工程 `target`。上面的验收命令使用独立输出目录，因为一次完整测试期间普通输出的类文件和 SQL 资源消失；未确认外部写入方，不归因为数据库故障。独立目录的 JAR 是该命令的产物，不能误将普通 target 中的旧 JAR 当作本次验收产物。

新 Java 平台通过 `studio-deploy/local_stack.py` 的 platform 组件加载构建产物。修改源码或构建通过不会自动替换运行中的 JAR。正式切换前保留旧产物指纹；停用只停止新组件，保留资源版本、会话绑定和投递证据，不删除数据库或自动启动旧平台。

本批次遵守用户新增的单实例限制：未替换或重启共享平台、MCP 或官方服务。后续加载本批次平台和 MCP 产物需要先说明短时接口中断影响并获得重启确认；不能把构建成功描述为在线功能已经升级。官方执行服务另有尚未加载的多成员补丁，不随本批次默认切换，也不重放此前结果未知的请求。

## 工程与数据归属

| 工程 | 本批次入口/核心文件 | 写入权威 |
|---|---|---|
| studio-platform-java | ExperienceApplications / Consumers / ChannelApi、GrantedExperienceExecution；SkillWorkspaceApi / Files / Checks；McpWorkspace / Api / CredentialApi、PlatformMcpWorkspaceGateway / Bindings；Main、AccountApi | 现有 MySQL 配置、资源修订、发布指针、消费身份和投递回执 |
| studio-mcp | ToolSources、HttpToolAdapter、Gateway、ManagementTests、McpService | 自己的绑定与工具操作账本；不读取平台私有表 |
| studio-contracts | experience、skill-workspace、mcp/workspace、h5-control 的 TS、Schema、共享样例 | 无业务数据写入 |
| studio-mobile | App、channel、host-control、entry-headers、server.mjs | 仅消费票据及内存令牌；不写管理资源 |
| studio-web | 由页面协作线程独占修改，独立出具 UI 回归报告 | 通过平台合同读写 |
| 官方 AgentScope Service | 本批次调用适配维持官方接口 | 会话执行、Run、真实事件、检查点；平台不复制其状态机 |

未增加数据库表或数据库依赖。文件包写独立 MinIO 私有对象；脚本执行依旧依赖尚未接入的独立沙箱。知识服务保持暂停。

## 验证边界

| 项目 | 实际结果 | 证据范围 |
|---|---|---|
| Java 平台全量 | 227 项，226 通过；1 个旧测试未适配首次草稿基线合同 | H2、真实本地 HTTP、受控官方协议服务、真实 Ruff；不是远程正式服务联调 |
| 修正后定向复验及打包 | Skills 17 项＋工作区 HTTP 3 项全部通过，`package` 成功 | 全量后只修改失败测试 fixture，生产源码未改；当前 227 项报告聚合无失败、无跳过 |
| 独立 MCP | 20 项通过，`package` 成功 | 真实官方 SDK transport 和受控本地 HTTP 上游，含上游鉴权与 HTTP 映射 |
| 共享合同 | Node 109 项、Java 11 个测试方法通过 | 同一批 Schema 正反例及 TS 消费保护；Java 方法内含多个样例 |
| 独立 H5 | 24 项通过，类型检查与构建通过 | 动态 CSP、宿主来源、票据、失效撤销、生产 HTTP 入口与 Cookie 隔离 |
| 页面协作线程 | 185 项 Vitest＋6 项 Node、类型检查、构建通过 | 受控 DOM/fixture；证据由页面线程生成，本线程只读汇总 |

Skills 的失败用例原先提交修订 0 且不含 `basePublishedRevision`，正确触发必填校验 400；现改为保存修订 2 后用旧修订 1 测试 409，未放宽后端规则。早期 Ruff 参数错误、编译输出丢失和这次旧用例失败记录均保留，未只保留成功日志。

证据位于 `studio-deploy/evidence/experience-workspaces-20261101/final-regression/`，汇总为 `verification-summary.json`；包含完整运行、定向复验、产物指纹及运行实例指纹边界。普通构建目录的已验证平台 JAR 已准备好供后续批准的替换，当前进程仍使用原有独立启动产物。

当前没有新页面的内置浏览器截图。页面线程的 Codex 内置浏览器导航和取帧超时；未启动本地 Chrome，也未用旧图或单元测试代替 1920×1080 视觉验收。

既有远程未知派发仍保留原状态，未自动重发。未进行 Live 厂商、Docker 或公网部署验证。
