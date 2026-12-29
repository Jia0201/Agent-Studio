# 卡片开源前的依赖、许可与回执检查

2026-12-30，范围为卡片设计助手、工作台预览和 H5 卡片渲染。沿用[卡片生成与核对协议](../../studio-contracts/docs/a2ui-card-generation.md)。没有更改网关、模型、发布权限、持久化格式或数据表。

## 依赖与静态文件

- 共享契约从 Zod 4.5.4 更新到 4.6.7，修复版本见[上游公告](https://github.com/advisories/GHSA-mrhx-c7xc-m3w5)。工作台和 H5 显式为 `@a2ui/react`、`@a2ui/web_core` 提供匹配的 Zod 3.25.76。两端使用同一份 [pnpm 补丁](../../studio-contracts/patches/zod@3.25.76.patch)，锁文件记录其摘要。
- 补丁在数组超过 `max` 或 `length`、Set 超过 `max` 时保留大小错误，跳过元素解析。覆盖 v3 的源码、ESM 和 CommonJS。未设置上限的集合仍需由调用方约束。只看版本的扫描仍会标记 3.25.76，保留告警和回归证据。跟踪 [v3 修复进展](https://github.com/colinhacks/zod/issues/6653)，上游兼容修复可用后同步更新两端依赖、移除本地补丁、重建锁文件并复测。
- [构建插件](../../studio-contracts/typescript/a2ui-licenses.ts)从 Vite 输出中选择卡片依赖，按完整许可文本去重，保留包名、版本、版权和上游条款。缺少任一 A2UI 核心包或所选包缺少许可信息时构建失败。两个站点均须分发 `dist/assets/a2ui-licenses.txt`。新增渲染依赖时复核筛选清单和[第三方声明](../../THIRD_PARTY_NOTICES.md)。

## 生成回执

提交和只读核对共用 `A2uiCardGenerationReceipt`。助手可以返回追问，也可以返回卡片及其组件列表，两种结果都支持执行步骤。追问保留当前版本，组件列表格式异常时保留原稿和输入。请求结果不明确时仍只用原键核对。

## 隔离验证

在项目根目录的隔离副本中使用 Node.js 24.18.0、pnpm 10.32.0。浏览器测试使用独立临时目录，避免让 Vite 暴露被禁止访问的 `output/`。

| 位置 | 命令 | 结果 |
|---|---|---|
| studio-contracts | `npm ci --ignore-scripts` 和 `node --test --test-concurrency=1 test/*.test.mjs` | 454 项通过，含卡片和许可测试 |
| studio-web、studio-mobile | 分别执行 `pnpm install --frozen-lockfile --ignore-scripts`、`node ../studio-contracts/test/a2ui-zod-guard.mjs`、`pnpm build` | 每端 12 项依赖检查通过，类型检查和生产构建通过 |
| studio-web | `pnpm test --testTimeout=60000 --hookTimeout=60000` | 1,369 项单元测试和 17 项边界等检查通过。单元测试中包含 76 项卡片用例，覆盖异常回执、切换空间和仅核对不重发 |
| studio-mobile | `pnpm test --maxWorkers=1 --no-file-parallelism --testTimeout=60000 --hookTimeout=60000` | 98 项通过 |
| studio-web | `pnpm exec playwright test tests/browser/card-reference.spec.ts` | Chrome 两项通过。检查错误提示不挤动布局、参考图、连续调整、手动编辑、保存、发布、重开和预览无写入 |
| 隔离副本根目录 | `python3 studio-deploy/check_source_secrets.py --include-dist` | 前端、契约、卡片相关源码和两个站点的构建输出未命中项目凭据规则 |

逐包比对 Web 16 个、H5 15 个包版本的许可原文。按版本查询这 16 个包版本和仅出现在锁文件的 `@a2ui/markdown-it`，仅余已回补的 Zod 3.25.76 命中上述公告。浏览器使用受控响应，未调用真实模型、操作共享服务或发布真实卡片。

## 分发与回退

卡片源码快照不带 Git 元数据，保留内置技能和上游许可署名。以原仓库历史对外发布前，仍需单独确认提交者信息的公开范围。

回退时一并恢复两个前端的构建配置、清单与锁文件，以及共享契约的依赖、补丁和回归测试。重新安装、构建并核验许可。回退到旧依赖会重新引入公告涉及的行为，应暂停对外分发。回执类型和对应测试可以单独回退，不需要迁移数据。
