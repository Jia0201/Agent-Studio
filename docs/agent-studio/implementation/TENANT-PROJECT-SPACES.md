# 默认租户与项目空间

## 当前规则

- 一个默认租户下包含默认空间和多个项目空间。启用的租户成员自动加入默认空间，登录优先进入默认空间。
- 普通租户成员可以创建项目空间，创建者成为该空间管理员，不提升为租户管理员。
- 租户管理员可管理本租户全部项目空间并按已开通账号手机号添加租户成员。空间管理员可从同租户启用成员中选择账号，邀请加入本项目、调整空间角色或移除成员。
- 普通成员仅能列出自己已加入的空间。跨租户查询、邀请及修改均在后端拒绝，不能靠修改 ID 越权。
- 默认空间不可单独移除启用的租户成员；须在租户成员页停用。项目空间必须保留管理员。
- 空间资格不代表获得其他账户的个人模型连接、凭据及历史记录。原有所有权和资源显式授权检查保留。
- 切换空间轮换会话、清除前端缓存并关闭旧 SSE；不取消后台任务。

## 环境：本地进程，远程测试服务

日常使用已忽略的 `.env.test` 注入远程 MySQL、Redis、MinIO；不启动本地数据库或 Docker。`pnpm dev` / `pnpm dev:test` 只启动本地 API、Worker 和 Vite，不自动迁移、不创建 Mock 厂商、不清库。

配置条件：

- `APP_ENV=test`。
- `TEST_DATABASE_CONFIRMED`、`AI_STUDIO_TEST_REMOTE_CONFIRM` 必须和该私密文件中的 `MYSQL_DATABASE` 一致。
- Redis 使用独立测试 DB 与 `ai-studio:test:` 前缀；MinIO 使用现有测试资产命名空间。
- 远程 MySQL / Redis 使用验证证书的 TLS，MinIO 使用 HTTPS；现有自动验收保护不继承普通开发的明文连接豁免。
- 保留原加密密钥和会话密钥，不重新生成已有环境配置，不提交这些文件。

若传输条件不足，启动及集成验证明确阻止，不能假装已切换测试库。优先配置 TLS 或隧道。经操作员明确批准，才可在当前启动终端设置 `AI_STUDIO_TEST_PLAINTEXT_CONFIRM` 为确认的测试库名；还必须满足专用测试目标、命名空间及 `ALLOW_REMOTE_PLAINTEXT=true`。此变量只从进程环境读取，不从配置文件自动继承；不影响生产或其他数据库，也不关闭证书验证。

## 增量迁移

`0019_tenant_project_defaults.sql` 为 `tenants` 增加可空 `system_key` 和 `default_workspace_id`；`system_key=default` 唯一。其他租户保留空系统标识，不限制一个平台多个租户。

先确认备份和当前连接为测试库，然后执行：

```sh
AI_STUDIO_ENV_FILE=.env.test pnpm exec tsx scripts/cli.ts check --test
AI_STUDIO_ENV_FILE=.env.test pnpm exec tsx scripts/cli.ts migrate --test
AI_STUDIO_ENV_FILE=.env.test pnpm tenant:defaults:preview --test
AI_STUDIO_ENV_FILE=.env.test pnpm tenant:defaults:apply --test
pnpm dev
```

私密配置中的 `ADMIN_PHONE` 明确指定默认租户管理员；不使用“第一个登录者”。账号已存在时不再运行 `admin:init`、不重置密码。空测试库才先通过 `admin:init --test` 开通首位管理员；新的初始化路径直接创建默认租户和默认空间。

迁移命令：

1. 默认只预览；仅允许非生产配置。
2. 在事务中原地归属未分配租户的旧空间，优先保留指定管理员的旧默认空间 ID。
3. 为没有其他明确归属的测试账号及迁入空间的成员补齐默认租户资格、默认空间资格；仅指定管理员获得租户管理权。
4. 不重新启用已停用租户或成员，不改密码、密钥、模型配置、运行或资产，不删除测试账号。
5. 归属变更写审计、撤销受影响的旧登录会话。重复执行不复制空间、成员或凭据，已完成记录不再次撤销会话。

已有明确租户归属的空间保留不动。平台独立管理权限也不会由该迁移自动授予。

## 验证边界

单元测试覆盖查询约束、角色、事务边界、默认归属及重复执行。HTTP 合同和 UI fixture 验证不能代替远程 MySQL 实测；数据库集成单独使用：

```sh
AI_STUDIO_ENV_FILE=.env.test pnpm exec vitest run tests/integration/tenants.test.ts
```

集成测试仅清理本测试创建的随机账号、租户和空间，不运行全库归属迁移。

Skills 的租户归属检查和执行环境检查是两个条件。完成租户迁移不会自动安装或批准脚本沙箱；本地启动平台不允许将上传的 Python 脚本降级到宿主直接执行。

## 2026-09-27 本地启动验证

用户明确批准本次使用现有远程测试服务明文连接后，完成了以下实际验证（不是 UI fixture）：

- 先保存私密权限数据快照，再应用 `0018`、`0019`；未清空数据库或复制模型密钥。
- 160 个旧空间和 228 个测试账号归入默认租户；新增默认空间。另为用户原测试账号开通默认租户管理权限。
- 远程租户集成测试 3/3 通过，测试创建的临时账号、空间、租户已按精确 ID 清理。
- 本地 Vite 5173、API 3000、Worker 启动成功；网页和 `/api/health`、`/api/ready` 均返回 200，MySQL / Redis / MinIO 检查通过。
- 测试登录 HTTP 200，默认登录上下文为“默认租户 / 默认空间”；空间列表和成员候选接口均 HTTP 200。
- 未启动 Docker、本地数据库、收费模型调用或上传脚本执行。当前测试配置未启用 AgentScope Runtime，不能将平台启动视为 AgentScope 执行验收。
