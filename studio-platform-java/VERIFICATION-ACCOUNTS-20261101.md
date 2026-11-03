# 账户、空间与资源迁移验证 · 2026-11-01

## 范围与状态

对应《04-迁移与开发任务》的 G3 / C 平台任务包与 E 页面适配中的账户、空间、资源增量。
不是整个 G3 已完成，不是原库正式切换；旧 Node/Python 平台未启动。
工作区仍是 studio-v2 / 96f2796，包含既有未提交拆分工作，本轮没有 commit/push。

| 工程 | 实际增量 |
|---|---|
| studio-platform-java | Accounts/Passwords/Tenants/Jdbc；AccountApi；Resources/ProviderCatalog/ModelParameters/PromptListing；AccountAssets/CredentialProbe/AgentApiKeys；V2 所有者校验与账户 Cookie 接入 |
| studio-contracts | 6 类资源 JSON Schema、15 组共享正反例；Java 验证器和 TypeScript 原页面合同对照 |
| studio-web | 现有账户、空间、模型资源、提示词、Skill/MCP 配置和 API Key 页面接入 Java；Cookie 与受控 Bearer 分离；去掉非应用页面的应用列表查询；修复密钥创建后关闭竞态 |
| studio-deploy | 受保护的 V003 备份/升级工具、独立资产桶初始化、启动配置和证据清单 |

本轮新增依赖固定为 Bouncy Castle 1.81.1、MinIO SDK 8.5.17、WebP 解码器 3.12.0。
其余版本见各 pom.xml / pnpm-lock.yaml。未新增 Redis 轮询或第二套数据库。

## 数据与接口权威

独立 MySQL 测试库的 V003 新建 12 张账户、租户/空间、会话、验证码、限速、资源/版本、
幂等和审计表；Java 平台唯一写入。已有 V001/V002 记录保留。
升级前已备份和核对，只在用户授权的 agent_studio_v2_test 执行，无 DROP/TRUNCATE。
新增私有 MinIO 桶 agent-studio-v2-test；头像对象路径按用户隔离，MySQL 保存引用。
官方 CP/DP/RT 的 PostgreSQL 表及执行写者保持不变。

普通账户：React → Cookie/CSRF → Java AccountApi → MySQL / 私有 MinIO。
原生新执行：Java 配置/会话映射 → 官方 Service；本轮未改为平台直接调用模型。
厂商凭据用 AES-GCM 存储，每版本不可变；API Key 仅保存哈希，完整值只在创建时返回。
空间共享提示词采用所有者/空间管理员写权限和期望版本校验。
个人模型、凭据、资源、Agent 配置和会话按租户、空间、用户隔离。

## 已运行测试

- Java 平台 `mvn package`：14 项通过，HTTP + H2，包括真实旧 Node Argon2 哈希兼容、CSRF、
  验证码浏览器绑定、会话轮换/到期、撤权、最后管理员、版本冲突、凭据加密、0 值、
  同空间配置所有者、API Key 范围/撤销、头像结构和提示词分页。
- Java 合同 `mvn install`：2 项测试方法通过，执行同一批 15 个资源正反例及 MCP 合同样例。
- 合同 Node `npm test`：25 项通过。
- 前端 `pnpm test`：123 项 Vitest + 5 项 Node 通过；`pnpm build` 类型检查和生产构建通过。
- Playwright 受控页面 fixture：4 项通过，含 1440×900 单/双模型、右侧参数面板、390×844 设置页、
  17 项菜单及资源页不请求无关应用/运行数据。该项不冒充真实数据库联调。

## 真实 Java + 远程测试基础设施

逐项报告、脚本/JAR SHA-256、时间、截图指纹见
`../studio-deploy/evidence/accounts-resources-20261101.json`。

1. 真实密码与验证码登录、页面创建空间、修改资料、刷新保留。
2. 头像从原页面上传到 MinIO；浏览器 complete=true 且 naturalWidth>0；登录读取 PNG HTTP 200，匿名 401。
3. 公共厂商目录、自定义厂商/加密凭据、普通模型配置均通过原页面保存和显示；未发起厂商模型调用。
4. 提示词页面创建及编辑；旧版本仍可读；过期 expectedVersion 返回 409。
5. MySQL JSON 筛选和分页：两页 2+1 条，ID 交集为空、总数恰为 3 个唯一 ID、末页游标为 null。
6. API Key 页面创建、列表、关闭和撤销通过。创建后列表刷新期间关闭按钮的竞态已修复。
7. 指令型 Skill、MCP 工具白名单由原页面保存成功；这里只验证配置，不声称新增绑定已连通或执行。
8. 同一账户切换空间后，原空间提示词/Agent 404、个人凭据隔离。
9. 两个真实密码/验证码账户处于同一空间：模型/凭据/Agent/头像隔离；共享提示词可读不可越权删；
   成员无法创建管理员；管理员撤销成员权限后原 Cookie 下一请求 401。
10. 资源页面空闲 10 秒零后台 API 请求。一次受控样本中 auth/me 486ms，提示词列表 468–543ms；
    这是远程测试链路单次测量，不是吞吐/压力测试，也不代表整个官方服务没有内部任务。

失败尝试独立保留：定位器错误、关闭竞态和重复文本定位分别记录，没有用成功结果覆盖。
一张失败截图含临时测试密钥片段，已移除并留下说明，相关测试密钥已撤销；后续截图遮挡密钥字段。

## 截图

真实模型页面：`../studio-web/output/resources/2026-11-01T12-09-17.694Z/models-1440.png`

真实头像：`../studio-web/output/resources/2026-11-01T12-09-17.694Z/avatar-1440.png`

真实 API Key：`../studio-web/output/permissions/2026-11-01T12-17-24.624Z/api-keys-1440.png`

真实 MCP 配置：`../studio-web/output/permissions/2026-11-01T12-17-24.624Z/mcp-1440.png`

原双模型布局（fixture）：`../studio-web/output/browser/screenshots/dual-model-debug-1440.png`

这些截图均按 1440×900、100% 缩放实际渲染并查看。未声称所有未迁移页面视觉验收通过。

## 尚未完成与下一阶段

- 原库账号、资源、历史 ID 的正式导入未执行；不能把新测试账号当成历史数据迁移完成。
- 旧 `/api/agent-applications` 全接口、模型操场执行后端及新资源到官方执行绑定的编译承接仍待完成。
- 新 API Key 尚未接通发布后的对外流式入口；本轮仅管理及授权校验完成。
- 脚本 Skill 包/独立沙箱、知识服务、H5、完整 Debug 证据和发布链路仍不完整。
- 未进行 Live 厂商联调、Docker 验证或公网部署。

继续顺序：完成个人模型/固定资源版本到官方配置编译、旧 Agent 页面 API 适配，
再完成发布/消费接口及脚本包到独立沙箱的承接。保持官方执行权威，不复制 ReAct。
这些是未完成的实现，不是等待用户重复授权；真实业务服务或审批策略缺失时另行明确所需材料。

## 启动、验证与停用

构建和启动命令见本目录 README.md。当前新 Java 18100、工作台 5180 已启动。
使用 `python3 studio-deploy/local_stack.py status --components platform,web` 检查。

真实浏览器脚本在 studio-web/tests；主账户测试需要实际验证码和本地私密测试账号，
后续脚本复用私密 Cookie。不要在生产环境运行这些会创建测试资源的脚本。

停用：从 project 根运行 `python3 studio-deploy/local_stack.py stop --components platform,web`。
保留新增表、配置版本、审计和对象，不自动删表、清库或启动旧平台。
需要恢复数据时先还原到独立空恢复库并校验，不能直接覆盖当前或旧业务库。
