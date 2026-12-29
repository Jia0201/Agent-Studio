# Windows 和 macOS 从源码启动

先启动 Java 平台、知识服务和工作台，登录成功后再按需启用 Agent 对话。保留完整仓库，在含 `pom.xml`、`dev` 和 `dev.cmd` 的根目录打开终端。首次构建和安装依赖需要联网。

| 准备项 | 检查方法 |
| --- | --- |
| JDK 17 及以上，建议 21 | `JAVA_HOME` 指向 JDK 根目录。macOS 执行 `./mvnw -v`，PowerShell 执行 `.\mvnw.cmd -v`，确认 Maven Wrapper 使用的 Java 版本 |
| Node.js 24.18.x（也支持 22.22 及以上的 22.x 或 26 及以上版本）、pnpm 10.32.0 | 查看 `node -v`、`pnpm -v`。缺少 pnpm 时执行 `npm install -g pnpm@10.32.0` |
| MySQL 8 和 SQL 客户端 | 本机默认使用 `127.0.0.1:3306`，需支持 TLS。也可接入已迁移的开发库 |

工作台和 Java 执行网关无需 Python、Docker 或手动打 AgentScope 补丁。仅启用 Agent 对话时需要额外的 MySQL 逻辑库和 Redis。

## 1. 初始化本机配置

按数据库情况选一行，**只执行一次**。两条命令都不连接数据库，已有 `.local/dev` 时会停止并保留原文件。

| 场景 | macOS | Windows PowerShell |
| --- | --- | --- |
| 新建本机库，生成配置、独立密钥和两份 SQL | `./dev init-new` | `.\dev.cmd init-new` |
| 接入已有开发库，只生成配置模板 | `./dev init` | `.\dev.cmd init` |

只编辑生成的 `.local/dev/application-dev.yml`，字段见[模板](application-dev.example.yml)。用 UTF-8 保存，密码和密钥保留单引号，内容里的单引号写两次。妥善备份配置，尤其是加密密钥。不要提交或分享这些文件。

### 新建本机库

1. 用有建库、建表、创建视图和读写权限的初始化账号连接本机 MySQL。确认已启用严格模式，且下表三个库都不存在。在 SQL 客户端打开并完整执行 `.local/dev/platform.sql`。遇到错误立即停止，排查已创建的对象，勿在半成品库重跑脚本。启动平台不会自动建表。
2. 为平台创建仅限本机连接的专用非 root 账号，按下表授予权限。把该账号填入 `platform.username` 和 `platform.password`，保留生成的 `platform.resourceKey` 和默认 JDBC 地址。MySQL 端口不同时只改端口号。

| 数据库 | 平台账号权限 | 当前基线 |
| --- | --- | --- |
| `agent_studio_test` | SELECT、INSERT、UPDATE、DELETE | 72 张表、29 个视图 |
| `agent_studio_test_evt0`、`agent_studio_test_evt1` | SELECT、INSERT | 每库 8 张表 |

用平台账号重新连接，在 SQL 客户端执行以下查询。核对表和视图数量，最后一条应返回 `platform-relational`。若缺库或缺表，检查脚本执行结果及该账号的授权。

```sql
SELECT table_schema, table_type, COUNT(*) AS object_count
FROM information_schema.tables
WHERE table_schema IN ('agent_studio_test', 'agent_studio_test_evt0', 'agent_studio_test_evt1')
GROUP BY table_schema, table_type;
SELECT schema_code FROM agent_studio_test.studio_schema_check;
```

### 接入已有开发库

确认主库和同实例的 `_evt0`、`_evt1` 分库已完成[当前版本迁移](TEST-DATABASES.md)。填写 `platform.jdbcUrl`、非 root 账号、密码和原库的 `platform.resourceKey`。远程 MySQL 使用证书匹配的主机名和 `sslMode=VERIFY_IDENTITY`。同库运行多个平台实例时，每个实例分配不同的 `platform.node`（1 到 1023）。跳过建库和创建管理员，沿用已有登录账号。

## 2. 启动平台

在根目录依次执行，已有库跳过中间一行。

| 操作 | macOS | Windows PowerShell |
| --- | --- | --- |
| 检查配置，不验证数据库连接或端口占用 | `./dev check` | `.\dev.cmd check` |
| 仅新建本机库首次创建管理员 | `./dev account` | `.\dev.cmd account` |
| 启动平台和已启用的知识服务，保持终端运行 | `./dev platform` | `.\dev.cmd platform` |

`account` 需保留生成的 `platform.sql`，只接受本机 `127.0.0.1` 上使用 `sslMode=REQUIRED` 的 `agent_studio_test`。在交互式终端按提示输入 12 到 128 位登录密码。登录手机号为 `19900000001`。库内已有用户时会拒绝创建。

访问 <http://127.0.0.1:18100/healthz>，确认返回的 `status` 为 `up`、`service` 为 `studio-platform-java`。构建产物在 `output/dev-build`，与常规 `target` 和共享预览分开。

### 知识库配置

新执行 `init-new` 或 `init` 生成的配置已启用知识服务。`platform` 和 `start` 都会先等待[知识服务就绪](http://127.0.0.1:18119/readyz)，再启动平台。前者无需 Agent 网关或 Redis。启动器生成本次运行的专用令牌，只交给平台和知识服务。知识服务仅监听本机回环地址。按 Ctrl+C 会一起停止本次启动的进程。

**已经有旧配置的用户**可以继续沿用原文件。旧文件没有 `knowledge.enabled` 时不会多启动进程。要启用服务，在 `.local/dev/application-dev.yml` 顶层添加下面一段，或复制[模板](application-dev.example.yml)中的完整 `knowledge` 和 `assets` 段。保留原数据库和密钥，不用重新初始化。需要关闭时设置 `enabled: false`。

```yaml
knowledge:
  enabled: true
  port: 18119
```

| 目标 | 需要配置 | 如何确认 |
|---|---|---|
| 启动服务 | 默认端口 `18119`。有冲突时改 `knowledge.port`，平台连接和知识服务回调会跟随对应端口。 | `/readyz` 返回 `service=studio-knowledge-java`、`status=ready`。此检查仅表示进程可以响应。 |
| 上传文档 | 预先创建两个不同的私有桶。填写 `assets.endpoint`、`assets.accessKey`、`assets.secretKey`、`assets.bucket` 和 `knowledge.bucket`。平台账号需对这两个桶具有相应读写权限。本机 MinIO 地址可用 `http://127.0.0.1:9000`，远程要求 HTTPS。 | 在工作台新建知识库，上传含唯一检索词的文本并查看原文。未配置存储时，上传会返回 `KNOWLEDGE_STORAGE_UNAVAILABLE`。 |
| 加工与检索 | 基础本地检索无需 ES。启用向量或生成能力时，在平台配置并选择相应模型。 | 文档加工完成后，在检索测试中查询唯一检索词并打开命中片段。 |
| ES 检索和召回记录 | 在 `knowledge` 中填 `esUrl`、独立的 `esIndexPrefix`。凭据填写编码后的 `esApiKey` 或同时填 `esUser`、`esPassword`。使用私有 CA 时另填 `esCaFile`。先按[ES 部署说明](BACKENDS.md#知识库-elasticsearch)分别授权文档索引和月索引。 | 完成一次检索并等待索引刷新，查看同一空间的召回详情。没有 ES 时不提供召回记录。 |

保存后重新运行 `check` 和启动命令。`check` 仅离线核对配置，不连接数据库、对象存储、模型或 ES。对象存储凭据仅供平台使用，ES 凭据仅供知识服务使用。不要把真实凭据填入仓库模板。

## 3. 登录工作台

另开一个终端，从仓库根目录执行，两种系统命令相同。

```sh
cd studio-web
pnpm install --frozen-lockfile
pnpm dev
```

打开 <http://127.0.0.1:5180/>，使用上一步的管理员或已有账号登录。刷新后确认仍能进入工作台。默认无需前端配置。停止时在两个终端分别按 Ctrl+C。以后启动只需运行第 2 步的 `platform` 命令和 `studio-web` 下的 `pnpm dev`，依赖变化时再安装。

## 4. 可选，启用 Agent 对话

1. 先用 Ctrl+C 停止平台。新环境确认 `studio_runtime_test` 不存在后，执行 `.local/dev/runtime.sql`。按[建表脚本](../studio-agent-java/src/main/resources/db/runtime/schema.sql)顶部说明为网关专用账号授予查询、插入和指定表的更新权限。
2. 设置 `runtime.enabled: true`，填写独立的 `runtime` MySQL 连接及 `redis` 地址和密码。Redis 默认用户可留空，远程连接需 `redis.tls: true`。已有库沿用原来的 `runtime.keyBase64` 和 `redis.keyBase64`。三组密钥必须不同，同一运行库的 `workerId` 不能冲突。
3. 再次执行 `check`，然后在根目录运行 macOS 的 `./dev start` 或 PowerShell 的 `.\dev.cmd start`。确认平台和[执行网关](http://127.0.0.1:18108/healthz)都返回 `up`。在工作台配置模型凭据并发送一条对话，确认收到回复。

启用网关后默认使用 AgentScope 和 Google ADK。要使用 Pi，先用 Node.js 24.18.x 在 `studio-agent-java/pi-native` 中运行 `npm ci --ignore-scripts`，再设置 `runtime.pi: true`。独立 H5、MCP、附件存储和脚本沙箱等按需另配，详见[模块运行说明](BACKENDS.md)。

## 常见问题

- **脚本无法执行**。macOS 解压后若执行位丢失，在根目录运行 `chmod +x dev mvnw`。PowerShell 请使用带 `.\` 的 `dev.cmd`，若禁止执行 pnpm 的 PowerShell 脚本，可用 `pnpm.cmd`。启动器要求 `STUDIO_ENV` 未设置或为 `development`。
- **保存配置后权限校验失败**。确认使用当前用户拥有的真实目录和文件。macOS 要求 `.local/dev` 权限为 700，`application-dev.yml` 为 600。Windows 使用支持 ACL 的 NTFS 目录，目录和配置仅允许当前用户访问。
- **端口占用或登录失败**。使用 `127.0.0.1` 打开页面。工作台若改用 `pnpm dev --port 5200`，同步设置 `platform.webPort: 5200` 并重启平台。更改平台或网关端口时，同步修改[工作台代理](../studio-web/README.md)并重启前端。
- **用 IntelliJ IDEA 调试**。按 Maven 项目打开根 `pom.xml`，选择同一 JDK。先从命令行运行一次对应的 `platform` 或 `start`，构建知识服务和所需的执行网关，停止后再调试。在 `studio-platform-java` 运行 `io.agentstudio.platform.dev.StudioDev`，参数填同一命令，工作目录为仓库根目录。常规服务入口不会加载本地开发配置。
