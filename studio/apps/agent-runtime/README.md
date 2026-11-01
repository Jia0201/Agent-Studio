# AI Studio — Official AgentScope Service Adapter

最新建设要求见 [AgentScope底座纠偏修改令](../../docs/agent-studio/implementation/AGENTSCOPE-CORE-CORRECTION.md)。正式入口已接真正的 AgentScope 执行；本地 HTTP 契约、平台集成、真实厂商和 Docker 部署仍分别验收，不能以其中一种替代其他证据。

锁定 Python 3.12.14、AgentScope 2.0.8。`official_service.py` 使用
`agentscope.app.create_app`、官方 `ChatService.run`、Storage / Redis MessageBus /
Workspace / custom Agent 扩展点。不安装旧独立 `agentscope-runtime`。
Fastify 继续提供鉴权、MySQL 与 MinIO 持久化；官方消息总线连接现有 Redis，
使用环境隔离前缀。不复制厂商目录或凭据数据库。

## 安装与验证

```bash
cd apps/agent-runtime
uv sync --frozen --all-groups
uv run pytest
```

六项 AgentScope 验证全部使用本地 Mock，不调用真实模型：完整工具往返、Skill
加载、压缩辅助调用及 usage、记忆 scope 注入、取消/中断、两成员独立边界。

## 本地启动

```bash
export AGENT_RUNTIME_AUTH_KEY="$(openssl rand -hex 32)"
export AGENT_CONTROL_PLANE_URL="http://127.0.0.1:3000"
# 通过受控环境文件提供 REDIS_HOST / PORT / DB / KEY_PREFIX 及认证和 TLS 配置。
# 禁止将这些值或服务令牌写入成员 JSON 文件。
# 从受控构建记录注入真实镜像摘要；本地源码验证使用明确标记的测试构建身份。
export AGENT_RUNTIME_IMAGE_DIGEST="sha256:<64位构建摘要>"
uv run ai-studio-agent-runtime
```

- `GET /health/live`：进程存活。
- `GET /health/ready`：版本与配置有效，官方服务生命周期启动且 Redis 可连接；不代表真实厂商联调成功。
- `POST /internal/runtime/executions`：仅接受
  `agent-run-start/0.1.0`，Bearer 服务身份及 `X-Agent-Control-Token` 每次运行授权必填；持久准入后返回 202。

生产链为：平台持久 register → 冻结 snapshot → 官方 `ChatService.run` →
官方存储读取配置与状态 → 官方创建 `PlatformAgent`（继承真实 Agent）→ 官方执行循环 →
真实事件持久 ACK → 官方存储扩展保存框架 checkpoint → finish。
平台不再另行消费 `Agent.reply_stream` 作为生产执行器，无直连模型降级。
心跳撤销、用户取消和服务关闭分别处理；重复准入不启动第二次推理，未知运行不自动重做。

只接受已实现的 `openai_chat`、`openai_responses`、`anthropic_chat` 模型适配；具体模型是否能调用工具仍受参数合同约束。完整请求 URL 不追加路径，框架/SDK/HTTP 三层隐式网络重试均关闭。生产 URL 必须 HTTPS，DNS 解析拒绝私网后固定 IP/SNI，不跟随重定向。受控本地 HTTP 验证需要显式设置 `AGENT_MODEL_TEST_ORIGINS`，生产保持为空。

四种应用级模板均进入官方服务：单成员；顺序传递真实结果；并行后汇总；主管通过获准委派工具选择成员。一个服务可同时执行不同团队，配置不共享。失败默认 fail-fast，不实现另一套模型/工具循环；默认宿主 Shell、文件、动态建队、调度工具不开放。

Skill 从授权不可变版本加载到隔离临时目录并使用 `LocalSkillLoader`；仅指令包，脚本禁止。MCP 工具来自平台实际 `tools/list`，在 Toolkit 中调用授权 HTTP 桥，只有只读允许列表可用。记忆由 `ScopedMemoryMiddleware.on_reply` 从平台 MySQL 版本读取并进入框架上下文；默认只读，用户明确 `append_reply` 才 CAS 保存。

每个成功完成的 reply 由官方 Storage 扩展保存原生 `AgentState`。每个 Run 固定版本，已有发布会话下一轮读取最新指针：兼容的提示词/参数变更恢复状态；成员拓扑、模型或工具结构变化重新建立内部状态，历史聊天仍保留。未知工具操作和未完成原运行阻止跨版本继续。当前 checkpoint 上限 256KB，超限明确失败；不恢复未知副作用。

配置 JSON、热发布、无重放切换、验收分级详见
[本轮实施记录](../../docs/agent-studio/implementation/OFFICIAL-AGENT-SERVICE-20260928.md)。

`ports.py` 只冻结 WP-05 Skill 与 WP-06 记忆的 scope/版本适配边界。具体实现必须
调用平台受保护内部 API，不得将任意服务器路径、数据库连接或对象存储管理密钥交给
Runtime。

第二批适配边界包括：

- `ControlPlaneClient` 只访问冻结的资源读取、记忆查询与记忆 CAS 接口；关闭 HTTP
  重定向且不做隐式重试。
- Skill 只接受 `instruction_only` 且未声明脚本的不可变版本；本服务不执行任意脚本。
- MCP 工具按 `namespace.tool` 和连接版本进入不可变允许列表，只允许
  `streamable_http` 描述，不启动本机 stdio。
- 只有平台明确标记为 selected 的记忆候选进入上下文。
- `final_request` 在模型发送边界捕获；归档未 ACK 不发送模型请求，不伪造完整快照。事件、终态和记忆写回清理已知凭据值；流式文本保留后缀避免跨块秘密泄漏。
- 系统提示词支持显式 omit；参数以状态判定是否发送，合法的 `0`、`false` 不丢失。
