# P17／P18 手机首页闭环实施记录

基准：20260927 交接包 P17、P18。此批为最小真实纵向闭环，不代表两个页面的全部原型功能完成。

## 本批文件

- `packages/contracts/agent/mobile-home.ts`：首页展示、运行输入、会话绑定合同与安全 JSON 结果读取。
- `packages/domain/agent-mobile-home.ts`：私人首页版本／卡片验证、会话固定绑定、真实发布入口调用。
- `apps/api/agents/mobile-home.ts`：首页发布、读取、会话和运行接口。
- `apps/web/src/features/studio/MobileHomePage.tsx`：P18 编辑与预览，P17 手机对话与实际执行记录。
- `apps/web/src/features/studio/useMobileExperience.ts`：真实运行提交、幂等核对、持久事件读取、SSE 恢复。
- `apps/web/src/features/studio/mobile-home.css`：新版双栏、手机框、弹窗及响应式样式。
- `tests/unit/agent-mobile-home.test.ts`、`tests/contract/agent-mobile-home.test.ts`、`apps/web/src/features/studio/MobileHomePage.test.tsx`：本地端口、HTTP 与 SSR 测试。

主集成负责 `server.ts` 注册 `registerMobileHomes(app, db, env)` 和 P17／P18 页面路由；旧 `#agent?view=mobile-preview` 调试入口保持兼容。

## 真实行为

1. 为当前账户的应用新建首页，保存到现有 `agent_resources` / `agent_resource_versions`，不新增重复表。
2. 页面编辑名称、五种风格、标题、补充文字、占位符、最多六条快捷提问、历史开关、已发布结果卡片引用。预览不调用模型。
3. `If-Match` 检查草稿并发修订，保存／复制／发布分别使用稳定请求幂等键。保存不会自动发布。
4. 发布必须关联同一账户、空间内的应用，且应用已有私人发布入口；卡片引用必须是已经发布的不可变版本。不能以预设样例代替缺失结果。
5. 新会话发送前，持久化首页版本与部署入口绑定；正式运行通过已有 `DrizzleAgentReleaseRepository.invoke`，不调用草稿编译或独立模拟执行器。
6. 第一次运行成功提交后，绑定真实 Session 与 Run。运行请求结果未知时只允许用原幂等键核对，不自动重新生成。写回绑定失败后也沿用原发布运行幂等键。
7. 旧会话按绑定的首页／卡片版本读取；应用版本沿用原发布入口已有的首次 Release 固定机制。发布新版或回滚后不会重写旧会话。
8. 页面聊天和四类观测读取同一真实 Run 及持久事件。断开 SSE 只关闭观察连接，轮询补读，不触发取消。
9. 卡片映射只读取本次真实 `run.result`。当结果文本是完整 JSON 对象时可读取其字段；非 JSON、数组、代码块或缺失字段不会执行或被样例补全。模型 Markdown 复用已有安全渲染。

## 接口与持久化

- `GET /api/studio/mobile-homes/:id/published`
- `POST /api/studio/mobile-homes/:id/publish`（`versionId`、`expectedRevision`、`Idempotency-Key`）
- `POST /api/studio/mobile-homes/:id/runs`（`input`、可选 `sessionId`、`Idempotency-Key`）
- `GET /api/studio/mobile-homes/:id/sessions`
- `GET /api/studio/mobile-homes/:id/sessions/:sessionId`

首页草稿继续复用 `/api/studio/design-documents`。会话绑定使用既有 `configuration` 资源和 `mobile-home-session/1` 版本清单，保存 `homeVersionId`、`deploymentId`、幂等请求摘要、`sessionId` 与 `firstRunId`，不保存密钥或另一份模型配置。每次访问重新校验账户、空间和租户授权。

## 与原型的明确差异／未完成

- 不提供原型中的示例订单、模拟运行场景切换和回放。
- H5 页面登记／安全容器、头像、背景与更多显示开关、服务模块排序、独立可重命名模板库、保存草稿执行体验未实现。当前“首页风格”只负责外观，“另存首页”为真实配置副本，不冒充模板库。
- 附件／语音尚未接入；编辑开关与手机入口禁用，不请求设备权限。
- 结果卡片当前在真实运行观测区展示；手机聊天内嵌多卡片及高级映射顺序未完成。
- 版本记录可重新发布历史版本，等价更新新会话入口；没有删除历史版本或覆盖快照。
- HTTP／编排使用受控端口、组件另有 SSR 验证；本分工没有运行 MySQL 迁移、Live 厂商或部署验收。总集成发生的外部测试环境事件另见 `TEST-ISOLATION-20260927.md`，不能由本分工结果推断总体未触库。
- 收尾补充 2 项 P17／P18 浏览器测试，包含 1440／390px 截图、保存／发布分离、旧会话固定版本、实际返回 JSON 映射、未知提交原幂等核对。最终新版 UI 套件 14 项通过，全部是 Vite＋受控 API fixture，不是数据库联调。
- HomeDialog 初次聚焦输入区／容器，避免关闭按钮 Tooltip 吞掉首次 Escape，关闭后恢复触发按钮焦点。
- 真实 MySQL 锁竞争、崩溃恢复、全栈四种尺寸和部署仍需在经过确认的隔离环境验证。
