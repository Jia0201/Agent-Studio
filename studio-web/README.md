# Agent Studio 独立工作台

此工程独立安装、构建和启动。默认 `index.html` 已迁入旧工作台的完整前端，
保留工作台导航、模型单/双对话、参数调试、资源管理、设置与 Agent 工作区；记忆管理入口按本轮要求暂时下线。
`java.html` 是第一条 Java 执行链的隔离验证入口，不替代完整工作台。

## Windows 和 macOS 本地开发

安装 Node.js 22.12 及以上和 pnpm 10.32.0。保留仓库内同级的 `studio-contracts/`，工作台会直接安装它。无需全局安装 React 或 Vite。在仓库根目录执行以下命令，PowerShell 和终端通用。

```sh
cd studio-web
pnpm install --frozen-lockfile
pnpm dev
```

打开 <http://127.0.0.1:5180/>。首次安装或依赖变动时执行安装命令，之后在 `studio-web` 下执行 `pnpm dev` 即可。默认无需创建配置文件。登录需要[Java 平台](../studio-deploy/BACKENDS.md)已启动，启动前端不会创建后端服务、数据库或账号。

如果工作台的 5180 端口已被占用，可执行 `pnpm dev --port 5200`。在[本地开发配置](../studio-deploy/LOCAL_DEV.md) `.local/dev/application-dev.yml` 中将 `platform.webPort` 同步设为 `5200`，重启平台后访问 `http://127.0.0.1:5200/`。若同时使用 H5 预览，请把 `studio-mobile` 的 `VITE_STUDIO_PARENT_ORIGINS` 也改为 `http://127.0.0.1:5200`。

| 变量 | 开发默认值 | 用途 |
| --- | --- | --- |
| `STUDIO_COMPAT_API_URL` | `http://127.0.0.1:18100` | Java 平台的 `/api`、`/agent/chat_stream`、`/v2` |
| `STUDIO_AGENT_RUNTIME_URL` | `http://127.0.0.1:18108` | 执行网关的 `/agent-runtime` 代理 |
| `VITE_STUDIO_H5_URL` | `http://127.0.0.1:5181/` | 智能体验预览，需要时另启 [H5](../studio-mobile/README.md) |

需要换端口时，把 [.env.example](.env.example) 复制为 `studio-web/.env.development.local`，修改后重启 `pnpm dev`。进程环境优先于 `.env.development.local`，后者优先于 `.env.development`。两个代理地址仅支持本机 `http://127.0.0.1:端口`。请勿把密钥、密码或令牌写入前端配置。生产构建只接受由进程显式提供的公开 H5 地址，不会把开发默认地址写入产物。

## 构建与检查

在已安装依赖的 `studio-web` 目录执行。

```sh
pnpm typecheck
pnpm build
pnpm test
```

本轮使用用户指定的内置浏览器验收，主尺寸为 1920×1080、100% 缩放，不启动本地 Chrome。
旧 `output/browser/` 为此前受控 fixture 证据，不能当成本轮新增页面或真实接口验收。
DOM 单元测试同样不能代替浏览器渲染验收。当前内置浏览器导航、读取帧与截图均超时，最新视觉验收尚未完成。

Skills、MCP、智能体验页面改动及本轮检查记录见 [UI-SKILLS-MCP-20261102.md](docs/UI-SKILLS-MCP-20261102.md)。
Run／Attempt 定位、真实时间采集与本批定向检查见 [DEBUG-LOCATOR-20261102.md](docs/DEBUG-LOCATOR-20261102.md)。

## 接口边界

- 完整工作台：http://127.0.0.1:5180/ 。账户及资源页面仍使用原 `/api` 合同。
- Java 配置/对话/Debug：http://127.0.0.1:5180/java.html 。只使用 `/v2` 合同。
- 隔离测试可显式将 `STUDIO_COMPAT_API_URL` 设为空，此时 `/api` 和 `/agent/chat_stream` 返回 503。
- 普通账户通过 HttpOnly Cookie 调用 Java `/api` 和 `/v2`，写入要求同源 CSRF 标识。
  只有无账户 Cookie 且显式声明受控入口的 `/v2` 请求才使用 Vite 本地测试身份；
  该入口始终固定到本机 18100，不将测试 Bearer 注入普通账户请求。旧账户正式导入和公网部署仍未完成。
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

## 浏览器验收与历史脚本

现有工作台测试入口见 `package.json`。使用内置浏览器验收页面，单元测试与历史截图分开记录。旧版直接启动本机 Chrome 的脚本已在本机归档，仅供核对历史流程，禁止执行。请求级检查 `tests/account-boundary-live.mjs` 和 `tests/pagination-live.mjs` 仍保留。执行前核实测试身份、环境与写入范围。
