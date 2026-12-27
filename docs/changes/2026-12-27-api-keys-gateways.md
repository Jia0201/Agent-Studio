# 2026-12-27 API Key 编辑与网关限额

## 工作台

系统设置的 API Key 页面直接展示搜索、筛选、列表和分页。点击铅笔进入编辑，点击名称查看详情，仍有效的密钥可在详情中撤销。删除和撤销均需确认。

| 状态 | 可保存的改动 |
|---|---|
| 有效 | 名称、授权智能体、有效期、每秒请求上限 |
| 已过期 | 同上，必须选择新期限以续期 |
| 已撤销 | 名称、有效期、每秒请求上限。原授权和撤销时间保留，不能恢复调用 |

新密钥默认每秒 30 次。期限支持 7、30、90、365 天和长期。编辑时保留原期限不会延期。完整密钥只在创建成功时显示一次。写入携带修订号及幂等键，响应丢失时查原请求的回执。详见[外部智能体接口](../../studio-contracts/docs/external-agent-v1.md)。Agent 网关继续使用原有的密钥限流。

首页输入框只显示当前修改方式。Agent 广场的内置图标由广场自身的样式表控制，直接进入或从操场返回均为透明背景、34 × 34 像素。上传图片也随广场加载尺寸约束。

## 网关

平台管理员在 [MCP 网关](2026-12-27-mcp-rate-limit.md) 设置所有 MCP 共用的每秒调用限额。填 0 关闭限流。单独更新平台服务无法启用旧 MCP 服务的写入接口。切回浏览器时，工作台会重新查询旧版只读策略。

[模型网关](../../studio-contracts/docs/model-gateway.md) 的每秒和每分钟请求上限分别默认为 100 和 1000，最大值与默认值相同。并发默认 50，最大 100。超时可设置为 1 至 600 秒。当前平台单实例内共享准入计数。

已有平台表缺少 `rps` 时先执行[加列脚本](../../studio-platform-java/src/main/resources/db/platform/upgrade-model-gateway-rps.sql)，再执行[限额迁移](../../studio-platform-java/src/main/resources/db/platform/upgrade-model-gateway-limits.sql)。迁移保留合法的自定义值、修订号和累计统计。新环境直接使用[建表脚本](../../studio-platform-java/src/main/resources/db/platform/model-gateway.sql)。

## 验证与回退

从项目根目录运行以下定向测试，用隔离目录存放 Java 构建结果。

```sh
(cd studio-contracts && node --test test/agent-api-key-create.test.mjs test/mcp-gateway-policy.test.mjs test/model-gateway.test.mjs)
./mvnw -o -B -ntp -Dstudio.build.directory="$PWD/output/settings-gateways/verification" -pl studio-platform-java,studio-mcp -am -Dsurefire.failIfNoSpecifiedTests=false '-Dtest=AgentApiKeysTest,AgentKeyRoutesTest,AgentKeyRateLimitTest,ModelGatewaySettingsApiTest,GatewayServerTest,JdbcLedgerTest,ManagementPolicyTest,ManagementCallsTest,HttpToolSourceTest,GatewayTest,McpGatewayPolicyApiTest,McpWorkspaceTest#rateLimitIsANonDispatchedReceipt,McpManagementApiTest' test
(cd studio-web && pnpm exec vitest run src/features/settings/__tests__/{AgentApiKeys,AgentGatewaySettings,ModelGatewaySettings,McpGatewaySettings,SettingsNavigation}.test.tsx src/features/studio/__tests__/{BuilderApi,BuilderRecovery,BuilderSession,StudioDirectoryPagination}.test.tsx src/features/agents/__tests__/{AgentIconPicker,ApplicationDirectory}.test.tsx --maxWorkers=1)
(cd studio-web && pnpm build && pnpm test:boundaries)
```

33 项合同和 64 项 Java 测试通过。隔离测试覆盖已撤销记录编辑后鉴权仍失败、修改授权遭拒、MCP 跨绑定限流和模型网关边界。共享测试库完成模型限额迁移。仅更新平台和 MCP 服务，保留其他运行中的组件。Chrome 验证采用试填后取消，未改写现有密钥或保存试用的 MCP 限额。

回退时先核对新建长期密钥与旧版鉴权的兼容性。保留撤销记录、审计、回执和新增列。如需恢复旧限额，依据迁移前记录核对修订后恢复对应策略，避免覆盖后续管理员设置。MCP 回退见[独立说明](2026-12-27-mcp-rate-limit.md)。
