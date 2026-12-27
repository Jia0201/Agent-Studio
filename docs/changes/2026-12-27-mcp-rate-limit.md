# 2026-12-27 MCP 网关共享每秒请求上限

延续 [MCP 网关规则](2026-12-23-mcp-directory.md) 的脱敏与管理员身份边界。平台管理员可在系统设置的 MCP 网关页面设置全平台每秒请求上限。初始值 0，不限制频率。旧版网关仍可只读查看。

- [策略合同](../../studio-contracts/docs/mcp-gateway-policy.md) 增加带修订号的限额更新接口。旧修订号写入会被拒绝，保存结果不明时先核对当前策略。
- 正式调用、调试和 HTTP 封装工具共用自然秒窗口。授权、参数校验与已完成结果回放之后才扣额。超限不向上游发送请求，调试记录标明未派发。
- 生产部署需先向 MCP 专用 MySQL 库应用 [增量 SQL](../../studio-mcp/src/main/resources/db/mcp-rate-limit.sql)。所有实例连接同一个主库，数据库时间和条件更新保证共享额度。开发模式由同一账本目录内的文件锁串行化，文件迁移会保留策略。详见 [运行说明](../../studio-mcp/README.md#全局工具限流)。

## 验证

以下命令从项目根目录运行，Java 测试使用隔离构建目录。测试采用本机受控上游、临时账本、H2 的 MySQL 兼容模式和前端请求替身，未修改共享环境，未接入真实 MySQL 或第三方 MCP 服务。

```sh
(cd studio-contracts && node --test test/mcp-gateway-policy.test.mjs)
(cd studio-web && pnpm exec vitest run src/features/settings/__tests__/McpGatewaySettings.test.tsx)
./mvnw -o -B -ntp -Dstudio.build.directory="$PWD/output/mcp-limit/build" -pl studio-mcp -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=JdbcLedgerTest,ManagementPolicyTest,ManagementCallsTest,HttpToolSourceTest,GatewayTest test
./mvnw -o -B -ntp -Dstudio.build.directory="$PWD/output/mcp-limit/build" -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false -Dtest=McpGatewayPolicyApiTest,McpWorkspaceTest#rateLimitIsANonDispatchedReceipt,McpManagementApiTest test
```

合同 19 项、设置页 18 项、MCP 服务 28 项、平台 11 项均通过。覆盖限额 50 的第 51 次拒绝、次秒恢复、跨绑定和跨租户共享、过期修订冲突及旧网关兼容。

## 回退

如只需关闭频率限制，将全局每秒上限设为 0。版本回退需同步恢复平台、MCP 网关和工作台原版本。保留专用表、账本与回执，不删除历史记录或重新派发工具请求。
