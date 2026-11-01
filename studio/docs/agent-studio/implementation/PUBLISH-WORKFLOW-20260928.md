# 智能体编辑与正式发布流程（2026-09-28）

## 已实施行为

- 编辑、保存后的配置标为「等待发布」，保存不创建用户可见版本。
- 移除单独冻结、候选版本和 d1/d2 等草稿版本展示。发布页展示当前编辑配置、当前正式版及正式版历史。
- 点击「发布智能体」自动保存未保存内容，完成配置校验、官方 AgentScope 对象加载及发布指针切换；首次成功发布为 v1，后续不同配置为 v2、v3。发布不自动调用模型。
- 只有成功激活的配置参与正式版本编号；调试快照、加载失败及未激活的发布记录不占号。相同配置重复发布和 Runtime 构建切换不制造新版本。
- 支持回退上一版本及选择历史正式版回退，要求确认。回退不生成版本号、不覆盖未发布编辑、不改写已有 Run。
- 单智能体的「返回编辑」直接进入成员配置，多智能体返回编排配置。

## 数据与兼容

未重建数据库、未执行 DDL 迁移、未删除历史数据。内部配置修订只用作 If-Match 并发校验；不可变执行快照继续用于运行、重试和历史证据，不再作为页面发布版本。

正式版编号由成功发布的持久化激活历史投影；新发布指针同时保存正式版本号及对应配置修订。旧记录采用兼容投影，不重写历史快照和事件。发布阶段再次检查配置修订与发布指针修订，冲突保留原正式版。

## 本次验证

| 验证 | 结果与证据 |
| --- | --- |
| 版本投影、配置文件、合同、React 组件 | 34 项通过；`output/vitest/results.json` |
| 页面与交互（受控 API fixture） | 8 项通过；`output/playwright/studio-ui-20260927/results.json`；覆盖自动保存后发布、回退确认、编辑保留及 390px 页面 |
| 真实 Fastify、MySQL、Python 官方服务发布 | 通过；`output/agent-core/publication-workflow-tests.json`；覆盖失败不占号、幂等重试、v1/v2/v3、回退保留编辑，模型请求数未增加 |
| 多团队、下一轮热发布、通知丢失与回退 | 首跑失败，复跑通过，尚未定位偶发失败原因；两次结果分别保留在 `output/agent-core/publication-hot-update-tests.json` 和 `publication-hot-update-diagnostic.json`，不标为稳定通过 |
| 静态与构建 | `pnpm lint`、`pnpm typecheck`、`pnpm build` 通过 |
| Live 厂商 / Docker / 公网部署 | NOT RUN |

热发布复跑使用真实官方 AgentScope 服务、BullMQ 和远程测试存储，只有模型厂商 HTTP 为受控服务；运行证据保存在 `output/agent-core/official-service-420a3250-1a37-4666-96df-4a8240176207.json`。测试增强为断言前保留全部团队的终态事件，避免失败团队证据丢失。

页面截图：`output/playwright/studio-ui-20260927/p12-release-workflow-1440.png`、`p12-release-workflow-390.png`。未代用户发布或回退真实应用。
