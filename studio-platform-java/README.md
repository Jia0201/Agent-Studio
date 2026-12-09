# Agent Studio Java 平台后端

独立 Java HTTP 服务，管理平台配置、账户、租户/空间、个人模型资源和提示词。
不实现模型循环，不写官方 Service 的运行状态机、事件或租约。
当前监听 127.0.0.1:18100；这是隔离开发链路，不是公网部署。

## 构建

平台代码 release 17；本地完整官方 Service 链路使用 JDK 23。Maven 3.9.11。
先安装语言无关合同 JAR，再独立构建本工程：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project/studio-contracts
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 ../.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s ../.local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository install
cd /Users/ahs/project/Agents/AI-Studio/project/studio-platform-java
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 ../.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s ../.local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository package
```

产物 `target/studio-platform-java-0.1.0.jar`；不要并发运行同一工程的 package。
正常联网构建也可使用已安装的 Maven 3.9.11 执行 `mvn install` / `mvn package`。

## 启动已有隔离环境

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
python3 studio-deploy/local_stack.py status --components platform,web
# 仅在对应组件已停止时启动；不会重置或迁移数据库
python3 studio-deploy/local_stack.py start --components platform,web
```

此入口读取 Git 忽略的 `.local/v2-runtime` 私密配置，不读取 `studio/.env*`。
`connections.json` 提供 MySQL/官方 PostgreSQL 连接；`accounts.json` 提供凭据加密主密钥、
Cookie 配置和 CSRF 同源白名单；`assets.json` 提供独立 MinIO 测试桶配置。
已建立的测试账号位于私密 `workbench-account.json`，不输出到日志或文档。
新平台只使用已获授权的 `agent_studio_v2_test` 数据库和同名独立资产桶。
头像读取要求登录，原始上传被解码并重编码为 PNG；不设置公共桶策略。

单独部署平台时注入 `STUDIO_MYSQL_URL/USER/PASSWORD`、`STUDIO_ACCOUNT_CONFIG_FILE`、
可选 `STUDIO_ASSET_CONFIG_FILE` 后运行 `java -jar target/studio-platform-java-0.1.0.jar`。

可选环境变量 `STUDIO_MYSQL_NETWORK_INTERFACE` 让平台 MySQL 连接通过指定网卡直接建立 IPv4 套接字，跳过 JVM 的 SOCKS 代理。其他服务连接继续使用各自的网络配置。默认沿用系统路由。启动时会解析该网卡的当前地址，网卡不可用时启动报错。取消此变量并重启 Java 平台即可恢复默认路径。
账户模式不要求测试 Bearer 身份。`STUDIO_PRINCIPALS_FILE` 只供明确启用的隔离测试使用。
执行集成另外依赖 `STUDIO_OFFICIAL_INTEGRATION_FILE` 和 `STUDIO_MODEL_PIN_DIRECTORY`。
主密钥必须稳定保管，改变它会导致已保存厂商凭据无法解密。
服务启动不建表、不初始化账号、不导入旧业务数据。

## 已承接的现有页面接口

| 范围 | HTTP 接口 | 约束 |
|---|---|---|
| 账户 | `/api/auth/captcha`、`login/password`、`me`、`logout` | 验证码一次性且浏览器绑定；Argon2id；Cookie/CSRF |
| 资料与安全 | `/api/me`、`profile`、`password`、`avatar` | 密码改变撤销旧会话；头像仅本人读取 |
| 空间 | `/api/me/contexts`、`context` | 切换空间轮换 Cookie，检查新空间成员资格 |
| 管理 | `/api/platform/tenants`、`/api/tenants/:id/workspaces`、`members`、空间成员与候选人 | 平台/租户/空间管理员分离；最后管理员保护 |
| 账号管理 | `/api/admin/members`、`/api/admin/sessions/revoke` | 只在授权租户/空间内生效 |
| 模型资源 | `/api/providers`、`credentials`、`deployments`、`provider-connections/custom` | 按用户及空间私有；凭据加密；固定历史版本 |
| 公共目录 | `/api/provider-catalog`、`:id/preview`、`:id/import` | 目录版本固定；幂等原子导入；不会自动调用厂商 |
| 参数 | `/api/deployments/:id/parameter-settings`、`parameter-defaults`、`/api/agent-model-options` | 保留 0 值；结构/范围/版本校验；普通模型配置不被工具核实状态阻断 |
| 提示词 | `/api/prompt-templates`、`:id`、`:id/versions` | 空间共享，作者或空间管理员写；CAS；数据库分页 |
| Agent 资源配置 | `/api/agent-resources` GET/POST | 指令 Skill、显式 MCP 工具白名单、所属应用记忆配置；保存不等于执行 |
| 外部密钥管理 | `/api/agent-api-keys` GET/POST、`:id` DELETE、`options` GET | 仅本人应用；哈希存储；只展示一次；到期/撤销/范围校验 |
| 新执行配置 | `/v2/agents`、历史修订、会话映射和官方服务转接 | 配置按租户/空间/用户隔离，旧引擎会话不迁入 |
| 旧 Agent 页面 | `/api/agent-applications`、`draft`、`compile`、`/api/agent-runs` | 沿用页面；配置归平台，真实 Run 与事件从官方服务读取 |
| 模型操场 | `/api/runs`、`conversations`、`experiments`、`usage` | 单/双模型、持久 SSE、固定资源、取消及显式重试；与 Agent 运行分域 |
| 版本与发布 | `/api/agent-applications/:id/versions`、`releases`、`publish`，`/api/agent-deployments/:id/rollback` | 官方固定配置注册成功后 CAS 切换正式版本，回滚保留历史 |

资源普通读取没有定时任务。请求日志只有 requestId、路径、方法、状态和耗时。
数据库查询有超时；连接池最多 8，最少 0，不靠无限增大连接数隐藏慢查询。

## 数据归属与未完成边界

V001/V002 配置及官方对象映射、V003 账户与资源、V004 模型操场、V005 发布指针由 Java 平台独占写入；
官方 CP/DP/RT PostgreSQL 仍由官方服务写入，未创建第二套 Run 状态机。
MinIO 保存私有头像、Agent 图标、Skill 包和模型图片；MySQL 保存作用域、版本与内容指纹。

本轮不是旧库数据导入，已有旧账号、ID、资源和历史记录仍在旧库。
模型操场已接入文本/图片对话、同步图片生成/编辑、embedding、rerank、TTS/ASR，以及异步图片/视频任务。具体协议、限制及受控验收见下方最新记录。私有媒体默认上限256MiB、账户配额10GiB；模型输入附件另限32MiB，不以存储上限代替模型输入限制。软删除保留历史引用。
旧 Agent 页面已承接创建、保存、官方单 Agent 调试、测试集与固定版本测试批次；多成员执行及部分高级策略尚未完成。
发布指针、回滚、网页发布入口及 API Key SSE 已接线；SSE 当前发送官方消息完成快照，并非逐 token 输出。已有会话固定原发布版本，下一轮自动切换尚未实现。
Skill 包归档和独立 H5 已有实现与受控测试；脚本执行缺少批准的独立沙箱，保持不可用。知识产品/接口按用户要求暂停。H5 未完成内置浏览器视觉验收。
API Key 管理与消费身份已分离；外部 SSE 的鉴权、重连与未知结果保护通过受控 HTTP 测试，未做真实厂商或公网验收。

新增数据库步骤、备份与停用方法见 `docs/model-playground-migration.md`、`docs/agent-publication-migration.md`。
实际受控执行及浏览器验收结果需查看本轮验证报告；页面能打开或依赖构建成功不等于整条业务链通过。
个人模型通过固定版本的内部凭据接口接入官方 ModelProvider；指令 Skills 发布为官方工作空间版本，MCP 通过独立网关的绑定级消费身份接入。具体执行验收须以同一 Run 的真实证据为准，不能以配置保存成功代替执行成功。
未承接接口返回 `501 API_NOT_MIGRATED`；不伪造空数据、运行或授权。

## 本批接口与验证

2026-11-01 后端增量见 `docs/BACKEND-INCREMENT-20261101.md`；平台123项、共享Node合同44项和Java合同5项测试通过。与真实远程基础设施联调、浏览器验收分别记录，不以单测代替。新增接口复用已有资源版本、幂等、模型会话和发布表，本批无DDL。

## 验证与回退

`mvn package` 包含 HTTP/H2 回归；共享合同在 Java 和 TypeScript 使用同一批正反例。
真实 MySQL/MinIO 页面证据见 `../studio-web/output/accounts`、`output/resources`、`output/permissions`。
它们含真实页面测试、独立尝试、时间与指纹；不是 Live 模型验证。

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
python3 studio-deploy/local_stack.py stop --components platform,web
```

停用新入口即可隔离新链路。保留新增表/版本/审计和测试桶，不删表或覆盖旧库。
旧平台本轮保持停止；恢复旧平台需要单独操作，停用新链路不会自动启动旧平台。
V003 的备份、应用和恢复限制见 `ACCOUNTS-MIGRATION.md`。

## 后续批次与运行实例

前文为较早迁移基线；不要把它当作后续候选制品的完整功能清单。新代码、受控验证、运行实例加载分别记录：

- 体验应用、Skills 草稿/导入/校验/发布、MCP 工作区与 HTTP 工具适配：`docs/EXPERIENCE-WORKSPACE-INCREMENT-20261102.md`。
- 固定 Skill 附件与官方读取适配：`docs/SKILL-REFERENCE-INCREMENT-20261102.md`；默认不开启运行附件能力。
- OpenAI 同步图片生成/编辑、加密待归档结果与仅归档重试：`docs/model-media-migration-20261102.md`；`STUDIO_GENERATED_ASSET_DIRECTORY` 为持久私有目录。这是同步图片批次；后续异步任务、语音和大文件验收见最新记录。
- Embedding、Rerank、TTS、ASR 与音频私有资产：`docs/model-structured-speech-migration-20261102.md`；均已接现有 Run 接口，实际验证边界见该文档。异步任务关联、查单、取消、恢复和归档见 `docs/model-async-runs-20261102.md`。
- 单 Agent 固定只读记忆及消费者隔离：`docs/FIXED-MEMORY-INCREMENT-20261102.md`；`STUDIO_FIXED_MEMORY_ENABLED` 默认关闭，需官方补丁 0007，写记忆与团队记忆未开放。
- Debug 实际 Attempt 关联与长连接权限撤销：`docs/DEBUG-INCREMENT-20261102.md`；官方补丁 0008 提供新增采集字段，旧证据仍显示未采集。

2026-11-04 按用户要求启动新平台，平台加载已验收的 `9a46a1df…` 制品，MCP 加载 `d0c95e49…` 制品。官方服务与工作台健康检查通过；新增官方补丁及业务链路的运行验收仍须按各批次记录核对。当前状态和可复制命令见 `docs/MODEL-MEDIA-COMPLETE-20261104.md`。

历史91项模型验收：`docs/MODEL-OPERATIONS-VERIFICATION-20261102.md`。后续统一验收见 `docs/MODEL-MEDIA-COMPLETE-20261104.md`；历史证据不改写。

跨模块定向回归、合同包和官方补丁边界核对：`docs/CROSS-MODULE-AUDIT-20261104.md`（51项通过；不代表当前全项目全量验收）。
