# 客服 Agent 实测与 Debug 模型调用配对

## 验证范围

在本地预览使用工作台已配置的真实模型，从首页创建一个客服草稿，刷新确认已保存。在同一会话连续调试两轮，轮间刷新页面。第二轮正确引用第一轮的虚构订单号，在没有物流查询权限时明确说明无法核实。两轮运行都成功，配置版本一致，刷新后能读回对话。通过 Session 和 Trace 定位两轮 Debug，点“原会话”能回到对应记录。此次没有发布应用、查询真实订单或验证脚本沙箱。

## 发现与处理

这两轮的隔离执行网关均为每次模型调用发送了携带相同 `request_id` 的开始和结束事件。工作台未识别该字段，导致同一次调用出现两个节点，并误报缺少请求记录。

`studio-web/src/entries/java/evidence.ts` 在会话和运行范围内优先用明确的 span 或调用标识配对。缺少这些标识时，按模型请求标识配对，旧事件仍兼容回复标识。重叠且无法区分的开始记录保持分开。请求标识仅用于配对，不用于推断父节点。模型名、调用关系与请求响应正文缺失时仍显示未采集。

## 复查与回退

新增两项回归测试在修复前失败。修复后，以下类型检查和 36 项测试通过。

```sh
cd studio-web
pnpm typecheck
pnpm test:boundaries
pnpm exec vitest run src/features/records/__tests__/DebugLocator.test.tsx src/features/records/__tests__/DebugLocatorInteractions.test.tsx
```

在 Chrome 的 1440×900 和 1920×1080 视口检查 Debug。重新读取原始运行记录后，每轮各显示一次模型调用，未重发请求。截图留在本机 `output/playwright/`。如需回退，撤回 `evidence.ts` 的本次配对改动和对应测试，重新构建工作台。本次未变更后端、合同或存储结构。
