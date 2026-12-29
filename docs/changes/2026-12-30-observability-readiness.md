# 2026-12-30 观测服务权限与安装复核

## 升级时需要核对的配置

1. 简易采集凭据原来默认有 `ingest,read` 两项权限，现在仅有 `ingest`。检查历史配置里的显式权限。采集端保留写入权限，另给查询端分配[只读主体](../../studio-contracts/docs/observability-access.md#身份和权限)。用合成链路验证写入成功，同一采集令牌读取列表应返回 403。
2. [共享启动器](../../studio-deploy/run_backend.py)在合并环境和配置文件后按服务筛选变量。单独使用 [Bash 运行时入口](../../studio-agent-java/bin/start-runtime.sh)时也会移除无关观测配置。重新部署前检查[各进程需要的配置](../../studio-deploy/BACKENDS.md#观测凭据和正文采集)。若历史环境曾向无关进程发放凭据，需按实际暴露范围轮换。
3. 个人 Debug 的附加个人信息脱敏保持默认关闭。凭据遮蔽仍然生效。普通遥测正文默认关闭，工作空间问答另需平台和观测服务共同授权。修改个人 Debug 配置不会改写历史记录。
4. [首次安装 SQL](../../studio-observability/sql/INSTALL.md)用于独立的生产空库。原有 `--init-schema` 仍限专用测试库，常规启动只校验结构。存量库按版本迁移，不重放空库脚本。
5. [Java Agent 接入](../../studio-observability/README.md#接入-java-agent)使用本机 Collector 转换 Protobuf。只使用结构化 Span 发送器时无需安装这个组件。

## 发布顺序与回退

从相同源码构建观测服务、平台和工作台。先核对观测服务的分页查询，再部署平台和工作台。本机启动器会拒绝缺少列表路由的旧观测包。仍需在目标环境以只读身份核验 `/v1/agents` 和 `/v1/calls` 的实际响应。

创建助手历史链路仅在需要补充步骤时请求[指定轮次](../../studio-contracts/docs/agent-builder.md)，按租户、空间、账号、会话和运行标识读取。无权限、轮次不唯一或接口不可用时保留原链路。个人 Debug 仍支持切换轮次。回退时先撤回工作台，再切回相容的平台与观测包。保持采集权限显式为 `ingest`，保留凭据隔离和已有数据。

## 本次验证

| 范围 | 结果 |
| --- | --- |
| 观测服务 | Maven verify 33 项通过。包含默认采集令牌写入、读取拒绝、显式读身份、工作台正文签名、分页和建表脚本同步。使用 H2 隔离测试。 |
| 平台 | 创建助手 20 项通过。单轮读取只执行一条查询，验证跨租户、跨空间、跨账号和重复轮次拒绝。 |
| 工作台与契约 | TypeScript 检查通过，Debug 和观测 44 项、创建助手与观测契约 73 项通过。 |
| 启动与部署 | 114 项测试通过。模拟环境和私有配置文件分别验证。使用新旧 JAR 验证本机预检。 |
| Collector | 0.167.0 配置校验通过。在回环网络发送合成 Protobuf Trace，接收端确认 JSON 内容、Bearer 头和无压缩。未接入真实业务空间。 |

新版可执行 JAR 与本次比对的旧包所含 51 个依赖 JAR 摘要一致。Logback Classic、Logback Core、SnakeYAML、HikariCP、JSqlParser、Protobuf Java 和 JSpecify 的包内未找到文件名含 LICENSE、LICENCE 或 COPYING 的条目。分发二进制前请逐项核对上游许可和随附材料。Collector 为可选外部组件，不打入运行包。

本次未修改共享服务、生产库或历史提交。真实 MySQL 空库建表、重启回读及 Windows 实机安装仍需在目标环境验证。公开仓库和二进制分发还需满足[全局发布条件](2026-12-29-open-source-readiness.md)。
