# Agent Studio 部署边界

当前提供迁移保护、隔离新栈本地启动和验证工具，不是已部署的生产全栈。

根目录 `deploy-ai-studio.sh` 已改为始终退出 64 的保护入口。原脚本完整归档在
`legacy/deploy-ai-studio.sh.disabled`，移除了可执行位，不应直接以 bash 执行。
它仍假设旧 main 的单应用根目录，并包含自动远程迁移和重启，不适用于 studio-v2。

| 对象 | 迁移后位置／要求 |
|---|---|
| Git checkout | `project/`；服务器部署目录由运维明确配置 |
| 旧应用工作目录 | checkout 下 `studio/`，依赖安装和构建都在此运行 |
| 构建产物 | `studio/dist/api/main.js`、`studio/dist/worker/main.js`、`studio/dist/web/` |
| 现有私密环境 | 保留在原应用目录，运行时注入，不移动或覆盖 |
| systemd WorkingDirectory | 必须指向服务器 checkout 下 `studio/`，不可仍指向 checkout 根 |
| systemd ExecStart/EnvironmentFile | 必须与上述工作目录、构建产物及私密配置一致，待目标配置核对 |
| 新 Java 项目 | 独立构建及服务进程，不借旧平台构建成功声称完成 |
| 数据库变更 | 独立审阅、备份、验证和回退，不在通用启动中执行迁移 |

当前不修改远端 systemd、不执行历史脚本、不部署公网。

本地保护检查（只读检查脚本，不执行归档）：

```sh
node --test studio-deploy/tests/legacy-entry.test.mjs
```

旧平台仍从 `studio/` 启动；依赖首次安装后，日常启动只运行 `pnpm dev:test`。
远程测试配置必须通过既有隔离和 TLS 检查，未通过时不绕过安全校验。
本目录不会关闭旧进程或接管现有队列。

## 独立 Java 平台与工作台

从 project 根目录执行 `python3 studio-deploy/local_stack.py start --components platform,web`。
只启动新 Java 18100 与工作台 5180；已运行时先 status，不重复启动。
其余官方服务/MCP 组件按独立组件清单启动，账户资源页面无需启动旧 Node API/Worker/Python。
私密连接配置均在 Git 忽略的 `.local/v2-runtime`；启动不会迁移 MySQL 或初始化账号/桶。
当前账户/资源迁移说明与构建命令见 `../studio-platform-java/README.md`。

停止使用同一脚本 `stop --components platform,web`，等待旧 PID 退出后才重新 start。
不会执行根目录历史部署入口，也不会修改远程 systemd 或生产数据库。

## 构建与运行隔离

Java 启动产物会校验 SHA-256 并复制到 `.local/v2-runtime/launch-artifacts/`。
进程使用固定副本，重新运行 Maven 不会替换正在运行的 JAR；下一次受控重启才加载新包。
该行为由 `python3 -m unittest discover -s studio-deploy -p 'test_local_stack.py'` 验证，不启动服务或访问数据库。

官方 DP 日常启动默认 `ddl-auto=validate`。只有首次、明确授权的隔离库初始化才使用
`start --components data --initialize-official-schema`；不要把该参数用于普通重启。
MySQL V004/V005 仍需先停止新平台、备份并执行各自独立迁移工具；通用 start 不会替你执行。
迁移备份保存在私有目录，包含敏感业务数据，不上传 Git 或当成普通报告分享。

本轮旧平台保持停止。复用的旧页面由 `studio-web` 启动，API 指向新 Java 平台；
不要为了补齐未迁移接口而启动旧 Node API、Worker 或 Python 执行器。
