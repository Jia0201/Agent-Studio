# 2026-12-30 知识服务本地启动与专项复核

## 启动行为

此前本地启动器清空了子进程环境，但没有为平台和知识服务建立连接。平台可从自己的数据库读取目录，需要知识服务的解析、加工等操作则可能返回 `KNOWLEDGE_UNAVAILABLE`。

- 新执行 `dev init` 或 `dev init-new` 会在[配置模板](../../studio-deploy/application-dev.example.yml)中启用知识服务。已有配置没有 `knowledge.enabled` 时保持关闭，无需重建数据库或替换密钥。
- `dev platform` 和 `dev start` 都构建知识服务。启用时，启动器分配独立的临时服务令牌，通过回环地址连接两个进程，等待知识服务就绪后再启动平台。未启用 Agent 时无需运行库或 Redis。
- 文件存储需要两个不同的私有桶。对象存储连接只写入平台的临时私有文件。ES 仅接收知识服务发出的请求，其认证信息只传给知识服务。参数与验证步骤见[首次安装手册](../../studio-deploy/LOCAL_DEV.md#知识库配置)。

## 契约与交付

- [内部接口](../../studio-contracts/docs/knowledge-internal-v1.md)补充 `record`、`recalls`、预览票据和回调。[工作台接口](../../studio-contracts/docs/knowledge-v1.md)补充 `paused` 与召回记录分页和详情条件。未修改请求格式或数据库结构。
- [ES 部署说明](../../studio-deploy/BACKENDS.md#知识库-elasticsearch)区分文档索引与跨空间共用的召回月索引。月索引单独授予追加与读取等权限，清理由运维负责。
- 已单独查看历史知识配置截图，画面标明 Mock，地址使用示例域名。PNG 只包含图像头、图像数据和结束块，未看到实际凭据。此项不覆盖其他历史文件。
- 新构建的知识服务 JAR 共有 54 个嵌套 JAR，53 个第三方 JAR 与已清点样本的摘要一致。分发前仍应按[第三方声明](../../THIRD_PARTY_NOTICES.md#知识服务可执行-jar)核对 16 个没有独立许可文件的组件，并补齐相应材料。

## 验证与回退

修复前，新配置单独启动平台和启用执行网关的两个测试均未取得知识服务令牌。修复后在 macOS 的隔离目录运行 `./dev init-new`、`./dev check` 和端口冲突测试。使用启动器实际生成的参数运行知识服务，平台客户端通过认证，调用 `settings` 和 `parse` 解析中文 Markdown，并验证进程退出时清理临时文件。分别验证无 ES 配置与注入合成 ES 参数的启动行为。另对旧配置执行只读校验，确认未启用知识服务且文件内容不变。

| 复核项目 | 结果 |
|---|---|
| Maven 定向验证 | 启用检索基准测试和 Ruff 后，契约 1 项、知识服务 76 项、平台 82 项通过，无跳过。含 10 项启动器用例。 |
| `python3 -B -m unittest discover -s studio-deploy` | 111 项通过，包含两种启动脚本的构建模块检查。 |
| `node --test studio-contracts/test/knowledge.test.mjs studio-contracts/test/model-knowledge.test.mjs` | 3 项通过。 |
| 包依赖与凭据规则 | 平台和知识服务未发现包循环。规则扫描未命中需要处理的凭据。 |

Windows 脚本仅静态检查。本轮未连接真实 ES、MinIO 或外部模型，未在空 MySQL 环境重跑完整平台登录、文档入库和召回流程。

需要恢复单平台启动时，在本机配置中设置 `knowledge.enabled: false`，按 Ctrl+C 停止当前启动器再重启。回退到不认识新字段的旧版启动器时，恢复旧配置备份。保留现有数据库密钥、存储桶和 ES 数据。
