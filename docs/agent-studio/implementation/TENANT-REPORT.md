# 多租户基础实施记录（2026-09-27）

## 已实现

- 新增 `tenants`、`tenant_memberships`、`platform_role_grants`、`tenant_provisioning_keys`、`tenant_audit_events` 五张表。
- `workspaces.tenant_id` 允许空值；旧空间保持原成员与个人所有权，不按首个登录用户猜测归属。
- Drizzle 生成 `0016_tenant_foundation.sql`、快照与迁移日志；只新增结构，无删除、清空或自动权限提升。
- 登录与每次浏览器 API 请求复核租户／空间成员资格；停用成员撤销其本租户会话。
- 独立的平台管理员授权、创建租户和首个管理员、租户空间与成员管理；开通采用持久化幂等键与事务。
- 上下文切换在事务内重新验证目标资格，旧 token 撤销，新 token 仅保存 HMAC；不延长原会话到期时间。
- `assertWorkspaceExecutionAccess` 用于 Worker／Runtime／内部资源端点重新检查运行所属账号资格，不能以浏览器 Cookie 的校验代替后台授权。
- 原模型 Worker 已接入领取、提交前、输入资产读取、结果归档前、定期心跳、限流重试、查单、远端取消、Outbox 投递与 Redis 恢复前的资格检查。旧空间 `tenantId=null` 仍必须具有原空间成员资格。
- 撤权不冒充用户取消；尚未开始的任务失败并记录 `EXECUTION_SCOPE_REVOKED`，已开始的任务保持结果未知、保留部分内容和上游 ID，不自动重新生成。终态不会被轮询恢复成 `submitted`。
- HTTP 错误保留业务错误码，存储错误不返回连接信息，也不降级为模拟租户列表。

## 接口

| 接口 | 行为 |
|---|---|
| `GET /api/me/contexts` | 当前账号可访问空间、租户、个人角色及独立平台权限 |
| `POST /api/me/context` | 切换空间并轮换 Cookie；响应要求前端清缓存、断开旧 SSE，不取消后台运行 |
| `GET /api/platform/tenants` | 独立平台管理员读取租户列表 |
| `POST /api/platform/tenants` | 幂等创建租户、首个租户管理员和默认空间；管理员必须为已有账号 |
| `GET /api/tenants/:id/members` | 租户管理员查询本租户成员 |
| `PUT /api/tenants/:id/members/:userId` | 管理本租户成员；不能撤销最后一名启用的管理员 |
| `GET/POST /api/tenants/:id/workspaces` | 查询／幂等创建空间 |
| `GET/PUT /api/tenants/:id/workspaces/:workspaceId/members[/:userId]` | 租户管理员管理指定空间的已有租户成员 |

精确请求／响应类型见 `packages/contracts/tenants.ts`。平台权限不来自旧 `workspace admin` 角色。

## 显式运维命令

命令必须指定配置文件，不能隐式选择开发库或服务器测试库。下列值均为占位符，不应将真实配置提交 Git。先执行正常迁移并核对备份，生产环境需单独确认。

```bash
pnpm exec tsx scripts/tenant-admin.ts bootstrap \
  --env-file <私密配置文件> --confirm-database <确认的数据库名> \
  --user-id <已有账号UUID> --confirm-user-id <同一账号UUID> \
  --reason '经过管理员确认的首次平台权限开通'

pnpm exec tsx scripts/tenant-admin.ts assignment-preview \
  --env-file <私密配置文件> --operator-user-id <平台管理员UUID> \
  --workspace-id <旧空间UUID> --tenant-id <明确指定的租户UUID> \
  --output <私有计划文件路径>

pnpm exec tsx scripts/tenant-admin.ts assignment-apply \
  --env-file <私密配置文件> --confirm-database <确认的数据库名> \
  --operator-user-id <平台管理员UUID> --plan <人工复核后的计划文件> \
  --confirm-plan-hash <计划指纹>
```

预览只读；输出文件使用 `0600` 且拒绝覆盖。归属执行重新校验成员与目标版本，变化时拒绝；重复执行原计划不重复写入。旧空间管理员不会自动变为租户管理员；原凭据、模型及历史记录不复制、不改写。归属变更会使该空间旧浏览器会话失效。当前未实现自动撤回归属，回退需另行审核，不能删除新租户成员以冒充安全回退。

## 验证边界

- **PASS：25 项本地测试**：6 项参数／权限合同、12 项生产仓库查询与事务边界、7 项 HTTP 合同。报告 `output/vitest/tenant-foundation.json`。仓库测试使用脚本化数据库适配器，不代表 MySQL 的锁竞争或提交已验证。
- **PASS：原模型 Worker 撤权专项 10 项测试**，报告 `output/vitest/tenant-model-execution.json`；使用受控执行器与数据库，未访问模型或 Redis。
- 已编写真实 MySQL 与认证会话专项测试 `tests/integration/tenants.test.ts`，仅允许本机／私网的明确专用测试目标，不自动迁移。
- **BLOCKED：本租户分工的真实库迁移与集成执行**。本分工只读核对 `.env.test`：环境、确认库名与测试命名空间通过；MySQL 目标不是本机／私网且未要求 TLS。本分工没有连接该目标、执行迁移或创建远程测试账号。但后续主集成运行默认测试时误用了外部 `.env.test`，并进入自动迁移／种子路径后中止；不能据本分工未执行而宣称整个项目未碰外部数据库。该事故、实际迁移状态及补救检查由总集成报告记录，保留事故事实，不以本记录覆盖。
- **本机替代环境预检与启动尝试**：Docker CLI 与 Desktop 应用已安装；经本机测试授权于 2026-09-27 14:22 执行 `open -a Docker`，后台进程已启动，但本机两个 Unix Socket 均不可连接，`docker desktop status` 仍失败。只读核对启动日志显示停在配置 `vmnetd`／Docker Socket 的系统授权步骤。未绕过系统弹窗或调用 `sudo`；需要用户在 Docker Desktop 完成授权后继续。没有拉取镜像、创建容器或数据卷，也没有创建 `.env.agent-test`。该私密配置路径已被 Git 忽略。
- 没有 `redis-server`／`minio` 可执行文件；系统存在 MySQL 5.7.17，未启动、未使用或修改其已有数据。初始预检未发现 MySQL／Redis／MinIO 服务监听。现有 `scripts/local-env.ts` 只复制配置模板，不能启动隔离服务。未安装软件、未终止其他服务，未假造本机联调成功。`0017_agent_sandbox` 已由对应执行任务确认冻结，本分工未执行该迁移；主测试误连外部目标后的实际迁移状态以总集成核查与事故记录为准。
- 在满足隔离条件并人工完成迁移后，可运行：

```bash
AI_STUDIO_ENV_FILE=.env.agent-test STUDIO_TEST_OUTPUT=output/integration/tenant-foundation \
  pnpm exec vitest run --config tests/integration/vitest.config.ts tests/integration/tenants.test.ts
```

## 不得声称完成的部分

- 本记录不代表完整多租户产品或全部后台执行隔离已验收；Worker、Runtime grant、资产、发布、旧模型运行链仍需总集成补齐调用点并实测撤权。
- 暂只支持向租户添加已有账号；新账号邀请／首次设置密码流程未在此批实现。
- 平台管理员开通与旧空间归属脚本已实现，但没有对任何真实账号授予权限或自动迁移归属。
- P23 UI、浏览器跨空间缓存清理与 SSE 生命周期验收由前端／总集成负责。
- 需要先执行 `0016` 再启用这批 API；未迁移时应明确报数据库不可用，不能回退成忽略租户资格。
