# 服务器测试环境部署

本文用于无 Docker 的服务器测试部署。开发与服务器测试必须分别使用独立 MySQL 数据库、Redis 数据目标、Redis 前缀、认证密钥和 MinIO 环境前缀。所有真实地址、端口、账号、库名和 Redis DB 编号只写入 Git 忽略的私密环境文件。

## 配置文件

| 用途 | 本地开发 | 服务器测试 |
|---|---|---|
| 私密文件 | `.env.local` | `.env.server-test` |
| `APP_ENV` | `development` | `test` |
| MySQL | 私密开发库 | 私密测试库 |
| Redis | 私密开发 DB | 私密测试 DB |
| Redis 前缀 | `ai-studio:dev` | `ai-studio:test:server` |
| MinIO Key 前缀 | `dev/accounts/...` | `test/accounts/...` |
| 默认 API 端口 | `3000` | `3100` |

测试环境要求 `TEST_DATABASE_CONFIRMED` 与其 `MYSQL_DATABASE` 完全一致。程序还会校验 `APP_ENV` 和 Redis 前缀，`scripts/provision.ts` 可同时读取两套私密配置并拒绝相同的 MySQL 或 Redis 数据目标。

## 首次准备

服务器需要 Node.js 22.12 或更高版本、pnpm 10.32.0；不需要安装 MySQL、Redis、MinIO，也不使用 Docker。

```sh
cd /path/to/AI-Studio
corepack enable
pnpm install --frozen-lockfile
pnpm server:test:configure
```

配置脚本会依次询问浏览器 Origin、MySQL、Redis、MinIO、TLS 和可选初始管理员信息。密码与 Access Key 使用隐藏输入，三个应用认证密钥自动生成，最终原子写入权限为 `0600` 的 `.env.server-test`。脚本发现目标文件已存在会拒绝覆盖，防止重新生成加密密钥导致已有凭据无法解密。

`WEB_ORIGIN` 必须是浏览器实际访问的 Origin。私密配置按实际 TLS 情况设置连接选项；不要因为测试环境模板的默认值而绕过生产 TLS。MinIO 测试写入开关仅在明确授权的测试前缀范围内开启。

## 环境校验与首次初始化

```sh
pnpm server:test:check
pnpm server:test:migrate
pnpm server:test:catalog
pnpm server:test:catalog:upgrade:preview
# 核对预览中的模型、版本和 droppedParameters 后再执行：
pnpm server:test:catalog:upgrade:apply
pnpm build
```

配置脚本中填写了初始管理员时，首次执行：

```sh
pnpm server:test:admin
```

已有管理员时不要重复初始化。仅明确需要额外测试账号及本地 Mock 配置时执行：

```sh
pnpm server:test:seed
```

以上命令不会清空共享数据库、Redis 或对象存储。迁移前仍应按运维策略备份测试库。

## 启动

API 和 Worker 是两个独立常驻进程，均读取 `.env.server-test`：

```sh
# 进程一：API，同时提供 dist/web
pnpm server:test:start

# 进程二：BullMQ Worker
pnpm server:test:worker
```

部署平台或 systemd 应分别托管这两个前台命令。反向代理只需代理 API 端口，服务器构建不需要启动 Vite。健康检查：

```sh
curl --fail http://127.0.0.1:3100/api/health
```

## 本地开发

本地开发始终读取 `.env.local`：

```sh
cp config/env/development.example .env.local
chmod 600 .env.local
pnpm env:check
pnpm db:migrate
pnpm db:catalog:seed
pnpm dev
```

也可在两套文件都不存在时执行 `pnpm test:setup` 创建不含连接信息的私密配置骨架，再分别填写。该命令发现已有文件会拒绝覆盖。服务器部署优先使用 `pnpm server:test:configure`，无需修改源码或仓库模板。

## 更新服务器测试版本

```sh
git pull --ff-only
pnpm install --frozen-lockfile
pnpm server:test:check
pnpm server:test:migrate
pnpm server:test:catalog
pnpm server:test:catalog:upgrade:preview
# 仅在预览结果符合预期时执行：
pnpm server:test:catalog:upgrade:apply
pnpm build
# 随后由进程管理器重启 API 与 Worker
```

禁止把 `.env.local`、`.env.server-test` 或任何真实连接信息提交到 Git。测试清理只能操作本次明确创建的数据与 `test/accounts/...` 对象，不能清空共享服务或整个桶。

公共模型参数升级不会自动调用厂商。单条回退使用 `AI_STUDIO_ENV_FILE=.env.server-test pnpm exec tsx scripts/cli.ts catalog-upgrade-rollback <升级记录ID> --test`；如果模型配置在升级后又被修改，命令会拒绝覆盖，需先人工核对。
