# Agent Studio 独立工作台

此工程独立安装、构建和启动。默认 `index.html` 已迁入旧工作台的完整前端，
保留工作台导航、模型单/双对话、参数调试、资源管理、设置与 Agent 工作区；记忆管理入口按本轮要求暂时下线。
`java.html` 是第一条 Java 执行链的隔离验证入口，不替代完整工作台。

## 构建与检查

要求 Node >=22.12、pnpm 10.32.0；依赖锁定在 pnpm-lock.yaml。

```sh
cd /Users/ahs/project/Agents/AI-Studio/project/studio-web
pnpm install --frozen-lockfile
pnpm typecheck
pnpm build
pnpm test
```

本轮使用用户指定的内置浏览器验收，主尺寸为 1920×1080、100% 缩放，不启动本地 Chrome。
旧 `output/browser/` 为此前受控 fixture 证据，不能当成本轮新增页面或真实接口验收。
DOM 单元测试同样不能代替浏览器渲染验收。当前内置浏览器导航、读取帧与截图均超时，最新视觉验收尚未完成。

Skills、MCP、智能体验页面改动及本轮检查记录见 [UI-SKILLS-MCP-20261102.md](docs/UI-SKILLS-MCP-20261102.md)。
Run／Attempt 定位、真实时间采集与本批定向检查见 [DEBUG-LOCATOR-20261102.md](docs/DEBUG-LOCATOR-20261102.md)。

## 启动和接口边界

```sh
pnpm dev
```

- 完整工作台：http://127.0.0.1:5180/ 。账户及资源页面仍使用原 `/api` 合同。
- Java 配置/对话/Debug：http://127.0.0.1:5180/java.html 。只使用 `/v2` 合同。
- 未配置兼容 API 时 `/api` 返回明确 503，不伪造用户、空数据或登录成功。
- 本轮兼容 API 指向新 Java `STUDIO_COMPAT_API_URL=http://127.0.0.1:18100`。
  账户、空间、模型资源、提示词、头像和 API Key 管理通过现有页面连接 Java；原平台未启动。
- 普通账户通过 HttpOnly Cookie 调用 Java `/api` 和 `/v2`，写入要求同源 CSRF 标识。
  只有无账户 Cookie 且显式声明受控入口的 `/v2` 请求才使用 Vite 本地测试身份；
  不将测试 Bearer 注入普通账户请求。旧账户正式导入和公网部署仍未完成。
- 不自动读取旧工程 `.env`，不导入旧 ORM 或业务实现。旧会话不会自动转入 Java。

## 来源与剩余工作

`migration-sources.json` 记录 90 个迁入文件及源文件 SHA-256。
`src/workbench-ui` 是随此前端提取的 UI 组件，
`@agent-studio/contracts/legacy` 是版本兼容合同包，不含数据库实现。
旧工程保持完整；迁移期间两份前端不应分别增加产品功能，新增变更需明确承接位置。

原 SkillPackage.test.tsx 直接调用 Node 沙箱业务实现，因此仍留在旧工程执行；
未复制该后端实现进前端，也未把它计入独立前端通过数量。

尚未完成：旧库账号/资源导入、脚本沙箱包接口、模型操场后端、正式发布与 H5、
完整 Debug 证据和全链路权限验收。页面可构建不代表这些接口已经迁移。

## 停用及回退

停止本工程 Vite 或撤回静态资源即可；没有数据库变更。
原 studio 源码及入口保持原样，本工程不会自动启停它。
本地受控 Java 栈可用 `python3 ../studio-deploy/local_stack.py stop --components web`
单独停用验证前端，不影响旧任务。

## 真实页面联调

`tests/account-live-probe.mjs` 通过真实验证码和私密测试账号登录；
`tests/resource-live-probe.mjs` 验证头像读取/401、目录、厂商和模型表单；
`tests/permissions-resources-live.mjs` 验证提示词历史、分页、API Key 管理、
指令 Skill、MCP 配置、空间切换隔离和空闲请求。后两者使用前一项保存的私密 Cookie。
这些脚本会在独立测试库创建明确标识的测试资源，不调用 Live 模型，也不连接测试配置中的示例厂商地址。
新尝试分别写入 `output/resources/<timestamp>` 与 `output/permissions/<timestamp>`，失败不能被后一次成功覆盖。
