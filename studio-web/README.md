# Agent Studio 独立工作台

React 工作台通过平台提供 Agent 创建与调试、资源配置、知识检索、评测和系统管理。开发入口为 `index.html`，独立 H5 体验端由 [studio-mobile](../studio-mobile/README.md) 提供。

## Windows 和 macOS 本地开发

安装 Node.js 24.18.x（也支持 22.22 及以上的 22.x 或 26 及以上版本）和 pnpm 10.32.0。保留仓库内同级的 `studio-contracts/`，工作台会直接安装它。无需全局安装 React 或 Vite。在仓库根目录执行以下命令，PowerShell 和终端通用。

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

前端测试覆盖组件交互和请求契约。发布前在浏览器中确认登录、列表分页、编辑保存、流式对话、H5 预览以及服务不可用时的提示，并在窄窗口复查工具栏和弹窗。

## 接口与部署

- 开发代理只转发已配置的本机服务。正常登录使用平台账号，调试身份仅供隔离的本机测试。
- 生产构建时通过进程变量 `VITE_STUDIO_H5_URL` 指定独立 H5 来源的根地址，例如 `https://h5.example.com/`。不启用 H5 时可留空。
- 发布 `dist/` 时保留 API 转发、流式响应与页面路由回退。升级和回退见[部署手册](../studio-deploy/README.md)。
- 随静态站点分发 `assets/a2ui-licenses.txt`、`assets/client-licenses.txt`、`assets/skill-ocr-v1/` 和 `licenses/`。许可文件使用固定文件名，更新版本时应同步刷新缓存。
- 原件预览和 Skill 文字提取共用 PDF.js 兼容构建和同版本 worker。升级时核对[内含的 core-js 许可](public/licenses/pdfjs-compat.txt)及[OCR 模型摘要](config/skill-ocr.ts)，再运行测试和生产构建。
- [迁入文件来源](migration-sources.json)保存历史迁入时的文件摘要。当前实现及测试以本目录源码为准。
