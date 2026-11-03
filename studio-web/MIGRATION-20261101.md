# G1 / G5 前端承接增量 — 2026-11-01

本次纠正 Java 验证页替代完整平台入口的问题。没有完成整个平台拆分。

## 实际变更

- `studio-web/src/workbench/`：迁入 90 个现有 React/样式/组件测试文件。
- `studio-web/src/workbench-ui/`：提取原 UI 组件；没有重新设计视觉。
- `studio-contracts/typescript/legacy/`：13 个 TypeScript 兼容合同；无 ORM 或业务实现。
- 默认 index.html 加载完整工作台；java.html 保留独立 Java 配置、对话与 Debug。
- 新建独立构建、测试配置及锁文件。兼容 API 必须显式配置，不自动启动原工程。
- 原 frontend 的源文件逐一核对 SHA-256 未改变；本阶段无表、数据和服务端依赖变化。

## 测试结果

在 studio-web 执行：

| 命令 | 本次实际结果 |
| --- | --- |
| `pnpm build` | 类型检查及两个 HTML 入口构建通过；工作台主包约 734 kB，保留体积告警 |
| `pnpm test` | 108 项组件/路由测试、3 项事件测试、2 项工程边界测试通过 |
| `pnpm exec playwright test` | 3 项浏览器测试通过；检查 17 菜单、单/双模型、右侧调试、设置及窄屏 |
| `cd ../studio-contracts && npm test` | 10 项合同测试通过 |

浏览器第一次失败是新测试误写按钮名称“新建应用”，第二次修正为“创建应用”后遇到
工具栏/空态重复按钮的严格定位错误；第三次限定到页头后通过。
失败报告与 trace 分别保存在 output/browser-first-attempt/ 与 output/browser-second-attempt/，
未修改业务代码或删除断言绕过错误。最终报告 output/browser/results.json。
人工检查第三次截图后发现参数区域只验证了容器，未提供参数 fixture；随后补入温度参数数据，
增加参数字段可见断言并重新执行浏览器回归。第三次记录保留于 output/browser-third-attempt/。

## UI 证据边界

以下截图是实际浏览器渲染，使用受控 API fixture，仅验证前端，不代表账户/资源 Java 接口已完成：

- output/browser/screenshots/workbench-1440.png
- output/browser/screenshots/dual-model-debug-1440.png
- output/browser/screenshots/models-1440.png
- output/browser/screenshots/settings-1440.png
- output/browser/screenshots/settings-390.png

以上桌面为 1440×900、deviceScaleFactor=1，窄屏为 390×844。

另读取了真实受控 Java 链路的已持久运行，不重新提交：

- Session：a3eb7d14-1eb2-35ab-958c-48fd7f7d738d
- Run：6357e392-b117-4341-babd-15f54ea712f0
- 固定配置内部修订：6（不是正式发布版本）
- 实际 readonly 工具：orders__lookup_order，结果“已发货”。
- 截图：output/playwright/java-debug-real-1440.png。
- 证据 API 返回 200，此次请求约 5.46 秒，性能仍需改进。
- Debug 可展示工具输入输出和最终结果；Attempt、模型请求快照、调用父子关系及记忆证据
  尚缺，不宣称完整 Debug 验收。未调用 Live 厂商。

## 剩余边界

| 模块 | 当前可确认状态 |
| --- | --- |
| 完整工作台 UI | 源码迁入、独立构建和上述受控回归通过 |
| 平台账户/租户/资源、模型操场后端 | 尚未完成 Java 迁移，原接口合同仍在使用 |
| Java 单 Agent → 官方 Service → MCP | 受控接口脚本通过，Debug 只验证实际已采集字段 |
| 正式发布、H5、多成员委派、沙箱与知识服务独立化 | 未完成本阶段验收 |

按照用户最新要求，原平台保持未启动。完整工作台没有账户 API 时明确返回 503；
不会在正式页面注入测试登录或空数据。原 SkillPackage 后端交叉测试留在旧工程，
未计入独立前端通过数量。

## 启动、回退和下一步

`pnpm dev` 启动独立工作台 5180。测试阶段用 Java 本地栈提供 /v2；
完整 /api 承接仍需下一阶段 Java 账户与资源模块。下一阶段先接身份、空间权限与资源读取，
然后按模块接模型操场和 Agent 页面，不把全部旧路由简单转给一个未实现的新后端。
停止 Vite 或撤回本次前端制品即可停用；无数据库回退动作，旧源码和会话仍保留。
