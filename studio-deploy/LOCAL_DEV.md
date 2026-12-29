# Windows 和 macOS 从源码启动

保留完整仓库，在含 `pom.xml`、`dev` 和 `dev.cmd` 的目录打开终端。第一次需要联网下载依赖。

| 准备项 | 用途 |
| --- | --- |
| JDK 17 及以上，建议 21 | 设置 `JAVA_HOME` 指向 JDK，仓库自带 Maven Wrapper |
| Node.js 22.12 及以上、pnpm 10.32.0 | 工作台。未安装 pnpm 时可执行 `npm install -g pnpm@10.32.0` |
| 可连接的 MySQL 8 | 平台主库和两个事件分库。已有开发库可直接复用 |
| 额外的 MySQL 8 逻辑库、Redis | 开启 Agent 对话时需要 |

普通工作台和 Java 执行网关无需安装 Python、Docker 或手动打 AgentScope 补丁。启动器只监听本机回环地址。

## 1. 首次配置，选择一条路径

| 使用场景 | macOS | Windows PowerShell |
| --- | --- | --- |
| 已有开发库，保留原密钥 | `./dev init` | `.\dev.cmd init` |
| 全新本机空库，生成密钥和 SQL | `./dev init-new` | `.\dev.cmd init-new` |

只编辑生成的 `.local/dev/application-dev.yml`，字段见[模板](application-dev.example.yml)。初始化不会连接数据库或覆盖现有文件。请保管好这份私有配置，尤其是加密密钥。Mac 上目录权限为 700，文件为 600。Windows 请使用支持用户权限控制的 NTFS 目录。

**已有开发库**　填写 `platform.jdbcUrl`、`username`、`password` 和原库的 `resourceKey`。同一库有多个平台实例时，给每个实例分配不同的 `node`（1 到 1023）。沿用现有登录账号，跳过建库和创建管理员。请选择已完成当前版本迁移的开发库。远程 MySQL 用证书匹配的主机名和 `sslMode=VERIFY_IDENTITY`，本机可按模板使用 `127.0.0.1` 和 `sslMode=REQUIRED`。

**全新本机空库**　用有建库权限的账号在 MySQL 客户端执行 `.local/dev/platform.sql`。它会创建 `agent_studio_test`、`agent_studio_test_evt0` 和 `agent_studio_test_evt1`，这三个库应事先不存在。给专用应用账号授予这三个库的读写权限，填入 `platform.username` 和 `platform.password`。保留生成的密钥。运行下表的「创建管理员」命令，在终端输入 12 到 128 位密码。登录手机号为 `19900000001`，已有用户时命令会拒绝重复创建。

## 2. 启动后端

| 操作 | macOS | Windows PowerShell |
| --- | --- | --- |
| 创建管理员，仅限上面的全新本机库 | `./dev account` | `.\dev.cmd account` |
| 离线校验配置，可选 | `./dev check` | `.\dev.cmd check` |
| 启动平台，登录工作台 | `./dev platform` | `.\dev.cmd platform` |
| 按配置启动平台和执行网关 | `./dev start` | `.\dev.cmd start` |

启动命令二选一，重启前用 Ctrl+C 停止本次启动的服务。访问 <http://127.0.0.1:18100/healthz> 检查平台。构建结果在 `output/dev-build`，与原有 `target` 和共享预览目录分开。

**运行 Agent 对话**　设置 `runtime.enabled: true`，填入独立的 `runtime` MySQL 配置及 `redis` 地址、账号和密码。全新库先执行 `.local/dev/runtime.sql`，给执行网关专用账号授予 `studio_runtime_test` 的读写权限。已有库使用原来的 `runtime.keyBase64` 和 `redis.keyBase64`，同一运行库的 `workerId` 不能冲突。然后执行 `dev start`。执行网关健康检查为 <http://127.0.0.1:18108/healthz>。使用真实模型还要在工作台配置模型凭据。

默认启用 AgentScope 和 Google ADK。使用 Pi 时，用 Node.js 24.18.x 在 `studio-agent-java/pi-native` 中运行 `npm ci --ignore-scripts`，再设置 `runtime.pi: true`。独立 H5、MCP 服务、附件存储和脚本沙箱等按需另配，详见[模块运行说明](BACKENDS.md)。

## 3. 在另一个终端启动前端

从仓库根目录执行，两种系统命令相同。以后只需在 `studio-web` 下执行 `pnpm dev`。

```sh
cd studio-web
pnpm install --frozen-lockfile
pnpm dev
```

打开 <http://127.0.0.1:5180/>。默认不需要前端配置文件。更改平台或网关端口时，同步修改[工作台代理](../studio-web/README.md)。若更改页面端口，保持 `platform.webPort` 和 `pnpm dev --port 端口号` 一致。

## 使用 IntelliJ IDEA

按 Maven 项目打开根 `pom.xml`，选择同一 JDK。完成初始化后，在 `studio-platform-java` 运行 `io.agentstudio.platform.dev.StudioDev`，程序参数填 `platform`，工作目录为仓库根目录。运行 `start` 前先用命令行构建过执行网关。常规服务入口不会自动加载本地开发配置。
