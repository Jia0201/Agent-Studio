# Agent Studio 部署边界

当前提供迁移保护、隔离新栈本地启动和验证工具，不是已部署的生产全栈。

现行后端的 Maven、环境配置和容器构建命令见 [后端工程说明](BACKENDS.md)。

旧根部署入口保留退出码 64 的保护。已退休的远程部署脚本可从 Git 历史读取。

| 对象 | 迁移后位置／要求 |
|---|---|
| Git checkout | `project/`；服务器部署目录由运维明确配置 |
| 构建产物 | Java 各模块的 `target/` 目录，独立前端按各自 README 构建 |
| 现有私密环境 | 按服务独立注入，不移动或覆盖 |
| systemd WorkingDirectory | 按实际服务、制品和配置位置设置，不能套用旧应用目录 |
| systemd ExecStart/EnvironmentFile | 必须与上述工作目录、构建产物及私密配置一致，待目标配置核对 |
| 新 Java 项目 | 独立构建及服务进程，不借旧平台构建成功声称完成 |
| 数据库变更 | 独立审阅、备份、验证和回退，不在通用启动中执行迁移 |

当前不修改远端 systemd、不执行历史脚本、不部署公网。

本地保护检查（只读检查脚本，不执行归档）：

```sh
node --test studio-deploy/tests/legacy-entry.test.mjs
```

旧平台 `studio/` 的启动说明仅适用于包含该工程的历史版本。
远程测试配置必须通过既有隔离和 TLS 检查，未通过时不绕过安全校验。
本目录不会关闭旧进程或接管现有队列。

## 独立 Java 平台与工作台

普通对话默认使用[仅执行时隔离](BACKENDS.md#三底座会话隔离)。从已完成构建和测试库配置的 `project/` 根目录执行 `python3 studio-deploy/local_stack.py start --components runtime,platform,web`。运行网关使用 18108，Java 平台使用 18100，工作台使用 5180。启动器不会启动 Docker 或隔离节点。

已运行时先检查 `status --components runtime,platform,web`，只启动缺少的组件。仅查看账户或资源页面可选择 `platform,web`。受控测试模型、MCP 或显式 `off` 所需的官方组件按需另选。默认模式下，AgentScope 多成员团队、固定记忆或高级策略需另行配置[原生连接](BACKENDS.md#agentscope-原生能力)并启动官方组件。启用 Python 或 Skill 脚本前单独配置并验证[脚本节点](../studio-sandbox/OPERATIONS.md)。
私密连接配置均在 Git 忽略的 `.local/v2-runtime`；启动不会迁移 MySQL 或初始化账号/桶。
当前账户/资源迁移说明与构建命令见 `../studio-platform-java/README.md`。

停止时使用同一脚本并仅选择本次启动的组件，例如 `stop --components runtime,platform,web`。等待旧 PID 退出后才重新 start。
不会执行根目录历史部署入口，也不会修改远程 systemd 或生产数据库。

### 观测与评测

默认后端启动同时包含观测与评测。两者要求独立的 MySQL 8 库、账号和节点号，缺少配置会在启动前报错。单独启动使用 `python3 -B studio-deploy/local_stack.py start --components observability,eval`。首次初始化、验证和回退见[专库切换说明](../docs/changes/2026-12-15-observation-evaluation-mysql.md)。只启动工作台和平台时使用上方显式组件列表。

工作台统一走平台的 `/api/observability/v1/` 和 `/api/eval/v1/`。本机联调使用以下三个独立文件，置于 `.local/v2-runtime/`，属主为运行用户，权限 0600。平台只向本机 18116 和 18117 转发。配置变更后需重启对应进程。

| 私有文件 | 用途 |
|---|---|
| `preview-platform.env` | `STUDIO_OBS_PROXY_SECRET` 启用观测只读代理，`STUDIO_EVAL_SERVICE_TOKEN` 启用评测代理。两个值分别随机生成，使用 32 至 128 位 Base64URL 无填充字符。可选 `STUDIO_OBS_INGEST_FILE` 必须指向本目录的 `preview-obs-ingest.json` 绝对路径 |
| `preview-observability.env` | 观测库连接与节点号、同一只读签名密钥、按空间绑定的 `STUDIO_OBS_PRINCIPALS_FILE`。采集身份只授权 ingest，配置中保存其令牌摘要 |
| `preview-eval.env` | 评测库连接与节点号、`STUDIO_EVAL_AUTH_TOKEN_SHA256` 作为评测服务令牌的十六进制摘要。签名回溯另需同一 `STUDIO_OBS_PROXY_SECRET` |

私有配置不进入前端、镜像或 Git。签名读取、采集写入和评测服务使用不同凭据。新增空间的采集需要单独绑定。完整验证和回退见[工作台联调记录](../docs/changes/2026-12-16-eval-observation-preview.md)。

### 智能体验与独立 H5

从全停状态运行 `python3 studio-deploy/local_stack.py start --components runtime,platform,mobile,web`。已有服务先用 `status --components runtime,platform,mobile,web` 检查，只启动缺少的组件。

本地启动器给工作台注入 `VITE_STUDIO_H5_URL=http://127.0.0.1:5181/`，H5 允许的父页面为 `http://127.0.0.1:5180`。从工作台的「智能体验」或已发布首页进入，票据通过授权握手传递。直接打开 H5 根地址不会获得工作台身份。

Vite 启动时读取该配置。旧的工作台进程需单独重启。生产构建时按实际域名配置 H5 地址、父页面来源和平台票据受众，不能沿用本地回环地址。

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
