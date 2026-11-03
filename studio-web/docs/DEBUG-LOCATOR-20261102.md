# Debug 定位与真实采集字段接线

本批只修改 `studio-web`。正式合同来自 `@agent-studio/contracts`，没有修改后端或共享合同源码，没有启动、停止或重启 Java、MCP、H5、旧平台或本地 Chrome。

## 当前页面与接口

入口仍在同一观测中心：

```text
http://127.0.0.1:5180/#/observability/debug?run=<实际 Run UUID>
http://127.0.0.1:5180/#/observability/debug?attempt=<实际 Attempt UUID>
```

- 普通管理定位使用 `/api/agent-runs/:runId` 或 `/api/agent-attempts/:attemptId`，读取正式 `AgentRunDetailResponse.run`。Session 可选，Run 与 Attempt 同时提供时作为双重约束。
- 随后使用已返回的真实 `run.sessionId` 读取 `/events` 的 `AgentRunEventsResponse.items/nextCursor/run`，及现有 `/v2/sessions/:sessionId/evidence`。不扫描应用运行列表，不根据 URL 猜另一会话。
- 无会话的冷深链仍可能返回 `RUN_LOCATOR_NOT_CAPTURED`，页面明确要求补充 Session；不宣称全部历史冷深链都已支持。歧义、越权和标识不一致分别保留错误，不加载其他运行代替。
- 体验预览必须携带 `experience` 和 `session`，通过 `/api/studio/experiences/:id/preview/sessions/:sid` 的正式 `ExperiencePreviewSessionResponse.runs` 定位，再读取其 `/evidence`。没有使用普通管理账号的全局 Run 索引，也没有请求公开 H5 消费接口。
- 切换选中调用只更新当前 Debug URL 和详情，不重新读取同一个 Run。刷新由用户操作触发；切换定位或离开时取消仍在进行的读取。

## 页面行为

- 定位表单支持 Run、Attempt 和 Session；体验预览的 Session 明确标为必填。
- 展示真实 Run、Attempt、Turn、Agent Task、派发代次、起始序列、固定配置版本、状态及已采集的起止时间。大整数标识保留字符串，不转成浏览器 Number。
- Run 状态、本轮输入和最终结果以服务端定位回执为准。`capture.input=not_captured` 不复用上一轮文本；缺少配置时不从当前草稿重建历史。
- 总耗时仅来自 Run 的明确采集字段或实际起止时间，不把局部模型事件范围标成整个 Run 的总耗时。
- `payload.capture.timing=recorded_only` 只表示落库时间，不计算执行耗时。原始 `createdAt` 同样不作为执行时间。
- `agent.tool_use` / `tool.operation.arguments_ready` 只是工具参数记录，不作为开始执行；没有实际开始时间时，工具耗时显示未采集。
- 运行 ID、通用事件 ID 不再冒充调用 ID。调用、父调用仅展示实际关联字段；重复实例导致父关系歧义时不连接到第一个无关节点。
- 模型实际请求、响应、工具事件、记忆事件和固定配置按采集结果显示。显式 null 响应保留为 null；没有提供的推理内容不补造。
- 原会话返回入口保留，观测中心外壳与四标签切换方式保持不变。

## 修改文件

| 文件 | 用途 |
|---|---|
| `src/workbench/features/studio/OfficialDebug.tsx` | 定位表单、真实运行元数据、缺失状态、同页调用详情和原会话返回 |
| `src/workbench/features/studio/debugApi.ts` | 正式响应适配、身份作用域、响应标识核验、部分证据错误及取消读取 |
| `src/workbench/features/studio/debugPresentation.ts` | 真实 Run 时间展示规则 |
| `src/api.ts` | 证据读取支持取消；保留原始事件关联字段 |
| `src/evidence.ts` | 原始/规范化事件的调用记录与真实执行时间，不制造调用标识 |
| `src/workbench/features/agents/trace-projection.ts` | 现有调用视图同样尊重 capture 与参数就绪语义，消除歧义父关联 |
| `src/workbench/features/agents/CallTrace.tsx` | 真实总耗时、工具记录状态、统一下拉及缺失输入 |
| `src/workbench/features/agents/ExecutionEvidence.tsx` | 独立 Debug 链接携带实际 Attempt，保留原有上下文检查 |
| `official-debug.css`、`call-trace.css` | 定位与元数据布局、响应式及统一控件样式 |
| `src/evidence.test.ts`、`DebugLocator.test.tsx`、`DebugLocatorInteractions.test.tsx` | 时间语义、正式接口、作用域、冷索引、陈旧结果与 DOM 交互回归 |

以上两个 CSS 文件分别位于对应 `features/studio`、`features/agents` 目录；新增 Debug 测试位于 `features/studio`。

## 实际检查

```sh
cd /Users/ahs/project/Agents/AI-Studio/project/studio-web
pnpm typecheck
node --experimental-strip-types --test src/evidence.test.ts src/boundaries.test.ts
pnpm exec vitest run src/workbench/features/studio/DebugLocator.test.tsx src/workbench/features/studio/DebugLocatorInteractions.test.tsx src/workbench/features/agents/AgentDebug.test.tsx
pnpm build
```

结果：类型检查通过；10 项 Node 测试通过；3 个文件、36 项定向 Vitest 测试通过；构建通过。没有重复运行不受影响的资源页、模型页等整批测试。

证据：

- `output/debug-locator-typecheck.log`
- `output/debug-locator-node-tests.log`
- `output/debug-locator-tests.log`
- `output/debug-locator-build.log`
- `output/debug-locator-tests.json`
- `output/debug-locator-files.json`

DOM 和接口测试使用明确的受控响应，不是真实在线后端验收。覆盖 Attempt 单独定位、Session 可选/体验必填、实际 null 响应、未知状态、冷索引后清除旧证据、选调用不重复读取、越权/跨会话/跨 Run 拒绝和体验专属管理路径。

共享服务仍未加载本批后端产物，未执行真实在线模型、工具或 Debug 链路验收。内置浏览器再次超时，未能提供最新 1920×1080 截图；没有使用旧截图或 DOM 测试代替视觉验收。构建的分块体积警告仍保留。

## 启动与回退

继续使用已有 5180 前端实例；本批没有重启服务。后端加载需由迁移侧按用户授权约束操作。静态产物可退回上一份已验证的前端产物，本批没有数据表或历史运行数据迁移；不会自动启动旧平台，也不改变会话的执行引擎。
