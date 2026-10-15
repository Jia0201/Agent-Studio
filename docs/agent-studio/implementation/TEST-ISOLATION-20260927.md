# 自动验收环境隔离与本批事件记录

## 2026-09-27 已发生的测试环境事件

本批总集成在未重新确认全部环境豁免前，执行了 `pnpm test:integration` 和 `pnpm test:e2e`。项目已有 `.env.test` 指向外部服务器测试服务；其 `ALLOW_REMOTE_PLAINTEXT` 豁免使原环境解析成功。

`test:e2e → test:stack` **确实执行了自动迁移与测试种子路径**，随后启动了测试 API、Worker 和 Vite。发现目标不是本机隔离环境后已中断测试并停止这些进程。不能将这次执行描述成“只检查了文件”或“没有接触数据库”。

停止后仅进行一次只读核验：迁移日志含索引 `0000` 至 `0017`，检查的七张新表存在。因为没有本次执行前的库快照，不能准确断言哪些表或种子行是本次新增。没有删除数据、重置迁移记录或擅自进行反向迁移。后续需要数据库负责人根据服务器备份、审计与事务日志核对影响。

首次集成执行被中断，已观察到 Agent 执行测试 3 项通过、4 项失败，以及多个初始化钩子失败；尚未在安全隔离库复现定位，不能报整体通过。首次全栈 E2E 记录 1 项失败、1 项中断、32 项未运行：旧侧栏选择器已经更新，成员刷新只在 API fixture 浏览器测试中重新验证，仍不能替代全栈重验。

事件中没有输出或提交服务器地址、数据库账号、密码、Redis／MinIO／厂商秘密。没有再运行外部生成请求或部署命令。

## 已加入的连接前保护

`packages/domain/test-environment.ts` 在 `loadEnvironment(true)`、Playwright 配置加载和租户专项测试连接之前校验：

- `APP_ENV=test`、`TEST_DATABASE_CONFIRMED` 必须等于目标库，Redis 使用测试命名空间。
- 默认测试配置只允许 loopback MySQL、Redis 和对象存储。
- 非本机目标必须显式传入 `AI_STUDIO_ENV_FILE`，并在私密配置中设置 `AI_STUDIO_TEST_REMOTE_CONFIRM` 等于该测试库名。
- 远程 MySQL／Redis 必须验证 TLS，远程 MinIO 必须 HTTPS。自动测试不继承 `ALLOW_REMOTE_PLAINTEXT`。
- 租户、沙箱专项可施加更严格的目标限制；显式环境变量不会绕过专项检查。

保护加入后再次执行 `pnpm test:integration`、`pnpm test:e2e`，都在任何服务连接前被拒绝，退出码 1，状态 **BLOCKED**。这不是测试通过，也不是跳过断言。

## 安全继续方式

1. 用户在 Docker Desktop 完成系统要求的 `vmnetd`／Socket 授权；不要使用代理自行提权来绕过提示。
2. 准备独立的 MySQL 8、Redis、MinIO 测试实例，仅绑定 loopback。不得使用系统已有 MySQL 5.7 或把旧服务器测试库改名冒充本机库。
3. 通过环境配置创建新的 `.env.agent-test`，保留旧 `.env.local`／`.env.test`／`.env.server-test`。新文件权限 `0600`、独立数据库和 Redis 前缀、独立 MinIO 测试对象空间、独立随机加密密钥。该文件已被 Git 忽略。
4. 明确检查备份覆盖全部数据库表和私有对象；旧 `scripts/ops.ts` 的有限表备份不能证明新增 Agent／租户／沙箱数据可以恢复。
5. 审核 Drizzle 迁移和旧空间归属预览；在这个隔离库执行迁移，再运行集成和 E2E。测试栈包含迁移、种子和测试写入，不能用于共享业务库。

```sh
# 以下命令仅在上述本机隔离服务已经准备完成后执行。
AI_STUDIO_ENV_FILE=.env.agent-test pnpm exec tsx scripts/cli.ts check --test
AI_STUDIO_ENV_FILE=.env.agent-test pnpm exec tsx scripts/cli.ts migrate --test
AI_STUDIO_ENV_FILE=.env.agent-test pnpm test:integration
AI_STUDIO_ENV_FILE=.env.agent-test pnpm test:e2e
```

不依赖数据服务的验证可直接运行：

```sh
pnpm lint
pnpm typecheck
TEST_REPORT_FILE=output/vitest/implementation-unit.json pnpm test:unit
TEST_REPORT_FILE=output/vitest/implementation-contract.json pnpm test:contract
pnpm exec playwright test --config tests/ui/studio.playwright.config.ts
pnpm build
```

最后一个 Playwright 配置只启动 Vite，以受控 API 合同验证真实 React；它没有数据库、MinIO、BullMQ 或厂商调用证据，不可与 `test:e2e` 混称。

## 回退边界

- 停止新任务接入后再回退应用版本；保留已有任务、Outbox、事件、私有资产和迁移记录。
- 发布指针回滚只影响新会话；已经固定版本的会话不能被重写。
- 新增数据库表不能通过 `DROP` 或 `down -v` 自动撤销。涉及数据恢复，必须先得到管理员批准并在隔离库恢复演练。
- 租户归属采用显式计划和 CAS，本批没有自动反向归属脚本；不得把删除成员当作回退。
