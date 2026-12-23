# 对话压缩钩子

系统设置中的「Hooks 钩子」首版只提供一个内置的对话压缩开关和最近 50 条触发记录。仅平台管理员可读写。开关按当前租户、工作空间共享，初始开启，保持原来的压缩行为。每轮受理时读取开关，更改不打断在途任务。关闭后保留历史、已提交的摘要和应用原有参数，长对话可能碰到上下文限制。重新启用后由底座在下一次满足规则时尝试压缩。

## 适用范围和底座

适用于仅执行时隔离（`execution`）的持久化执行网关，包含通过此路径执行的 AgentScope Harness、Google ADK 和原生 Pi。托管 AgentScope、关闭隔离和整会话隔离沿用各自的运行策略。第一版无脚本执行入口，不读取或写入长期记忆。

| 底座 | 问号中的默认规则 | 开关接入位置 |
| --- | --- | --- |
| [AgentScope Harness](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/docs/v2/en/docs/harness/compaction.md) | 50 条消息（包括工具调用）或达到估算 Token 阈值。当前模型未提供窗口时默认 160,000 Token。通常保留最近 20 条。填 0 只关闭按消息数触发。 | 在创建 Harness 时配置原生压缩器或禁用压缩。保留原有记忆钩子禁用策略。 |
| [Google ADK](https://github.com/google/adk-java/blob/v1.16.0/core/src/main/java/com/google/adk/agents/LlmAgent.java) | 默认每 8 轮生成摘要，默认重叠 0 轮。此配置没有额外的 Token 阈值。 | 使用 Runner 的 EventsCompactionConfig。切换时重建热实例，从已提交的检查点恢复。 |
| [Pi](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/docs/compaction.md) | 估算占用超过网关窗口 65,536 减预留 16,384，即 49,152 Token，默认保留最近约 20,000 Token。 | 在创建原生会话时传入压缩开关，关闭时不下发自定义覆盖项。恢复时沿用已提交的原生日志。 |

三套 SDK 的扩展点不同。AgentScope 提供[中间件](https://github.com/agentscope-ai/agentscope-java/blob/v2.0.5/agentscope-core/src/main/java/io/agentscope/core/middleware/MiddlewareBase.java)，ADK 提供 Agent、模型与工具回调，Pi 提供[扩展事件](https://github.com/earendil-works/pi/blob/v1.10.0/packages/coding-agent/docs/extensions.md)。此次共用网关已有的 `summarize` 调用。由底座决定分段和时机，网关核对权限、触发策略、摘要请求及最终提交。

## 接口与记录

- 工作台 `GET /api/settings/hooks/context-compaction` 读取开关、版本和记录。`PUT` 只接受 `enabled` 和当前 `revision`，使用现有登录和 CSRF 校验。成功后版本加一，平台另记配置审计。见[契约](../../studio-contracts/schemas/context-compaction-hook.v1.schema.json)和[样例](../../studio-contracts/fixtures/context-compaction-hook-v1.json)。
- 平台根据登录身份构造 `X-Studio-Owner`（租户/工作空间/用户），使用控制面鉴权调用 `/internal/isolated/api/v1/hooks/context-compaction`。客户端不能指定目标空间。策略版本从 0 开始，并发更新返回 409 `HOOK_REVISION_CONFLICT`。参数错误返回 400，非管理员返回 403。服务或存储不可用返回 503。写入超时或配置审计出错须重新读取版本核实结果，避免自动重放。
- 每次真实摘要请求与模型开始事件在同一事务写入，单轮有多次请求可有多条记录。开关操作和普通模型调用不会产生触发记录。状态取关联运行的提交结果，开始时为进行中，成功写入检查点后才显示成功。失败或取消时沿用上次检查点。结束时间为运行结束时间。仅返回标识、底座、状态和 UTC 时间，不含用户输入、工具参数、回复或摘要。查询限制为最新 50 条，未自动删除历史记录。

## 安装、验证与回退

1. 排空并停止执行网关，核对目标为独立运行库，按[会话存储说明](2026-12-16-runtime-storage.md)备份。MySQL 8 空库使用完整 [schema.sql](../../studio-agent-java/src/main/resources/db/runtime/schema.sql)。现有五表库只执行一次[钩子增量 SQL](../../studio-agent-java/src/main/resources/db/runtime/upgrade-context-compaction-hook.sql)，无历史回填。更早的三表库先完成消息索引与检查点升级。DDL 分别提交，遇到已存在的表先检查安装进度。
2. 新增表 `runtime_compaction_policy` 和 `runtime_compaction_record` 均需 SELECT、INSERT，仅策略表另需 UPDATE。部署匹配的执行网关、工作进程、平台和工作台。明确缺表的旧库保留原生行为且不记录，管理接口报存储不可用。权限错误或其他读取失败会阻止该轮，不能据此认定开关已开启。
3. 先在测试空间核验成员拒绝、管理员切换、过期版本冲突、跨空间隔离。用短间隔测试应用执行多轮，核对记录和已提交的会话上下文。关闭后再开，验证同一会话可恢复、未额外写入记忆。上线前核对真实运行库权限、网关和平台版本。
4. 需要停用压缩可直接关闭开关。回退版本时先排空在途运行，保留两表、历史和密钥，成套恢复旧制品。旧网关不读取新开关，将恢复原有自动压缩行为。
