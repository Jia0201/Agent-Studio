# 创建助手误报缺少沙箱节点

## 触发条件与修复

本地预览使用 `execution`，只有脚本执行需要独立沙箱。排查时发现运行网关到 MySQL 和 Redis 的本地转发已中断，平台多次记录到约 5 秒后返回的 502。日志未记录具体请求路径和数据库异常，无法仅凭这些记录确定每次 502 的原因。

`BuilderRuntime` 原先把两种受控模式的网关错误都归为整会话隔离失败。现在运行目录不可用、建会话返回通用 5xx 或新会话历史无法确认时，创建助手在派发前返回 `BUILDER_RUNTIME_UNAVAILABLE`。`BuilderSandboxSession` 按实际隔离要求区分错误。执行器或会话标识不匹配时仍拒绝派发。明确要求整会话隔离时仍需满足该要求。

首页保留输入，明确告知派发前失败，允许手动重试。派发后丢失回执仍须核对结果，禁止自动重放。见[创建助手合同](../../studio-contracts/docs/agent-builder.md)。没有改表、变更授权或降低隔离级别。

## 验证

从项目根目录执行以下命令可复查相关用例。

```sh
./mvnw -pl studio-platform-java -am -Dtest=BuilderIsolatedRuntimeTest,BuilderRuntimeTest,BuilderSandboxTest,SkillBuilderApiTest -Dsurefire.failIfNoSpecifiedTests=false package
(cd studio-web && pnpm typecheck && pnpm exec vitest run src/features/studio/__tests__/BuilderApi.test.tsx)
```

- 离线 Maven 构建使用独立输出目录。新增回归用例在旧逻辑下有 10 项失败。修复后 39 项 Java 测试通过，前端类型检查和 57 项组件测试通过。
- Chrome 在 1440×900 和 1920×1080 下使用受控接口返回运行服务故障。输入保留、发送按钮可用、只提交一次。截图只保存在本机 `output/playwright/builder-availability/`。
- 本地转发恢复后，网关报告 Redis 通知可用。通过网关使用随机会话标识只读查询游标与事件，两者均返回预期的 `SESSION_NOT_FOUND`。平台加载新包，嵌套依赖解包后，仅两个创建助手类有变化。未重放用户消息，未验证真实模型生成或新会话写入。

## 运行与回退

本次仅为当前预览网关进程启用了本地转发断线重连，网关退出后随之结束。下次启动需先确认受保护的数据库与缓存连接可用。健康接口只能说明进程与通知状态，还需分别核验会话存储和实际业务。

回退时恢复原平台制品及对应的前端错误处理，只重启平台并刷新工作台。保留原有隔离配置和存储连接，历史请求按原幂等键核对。
