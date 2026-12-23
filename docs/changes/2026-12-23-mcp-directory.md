# MCP 管理页

MCP 管理沿用 Agent 操场的来源分组、筛选工具栏和底部分页。卡片沿用 Agent 广场的图标、标题、状态标签和详情入口。来源用文字和图标区分，发布状态与最近一次连接检测分别显示。检测来自旧配置时保留提示。列表和卡片使用同一批服务端查询结果。

## 范围

- [McpDirectory](../../studio-web/src/features/resources/McpDirectory.tsx) 负责筛选、视图切换、目录状态和分页。切换来源或状态后回到第一页，清除筛选保留每页数量。打开详情后目录保持挂载，返回时保留筛选和视图。
- [McpPage](../../studio-web/src/features/resources/McpPage.tsx) 保留详情、调试和发布流程。[页面样式](../../studio-web/src/features/resources/styles/mcp.css) 限定在 MCP 页面，沿用工作台的搜索框、下拉框、按钮和分页控件。
- 目录读取已有检测结果，不会主动连接工具。工作区保存、发现、试调和发布仍按原权限分别执行。

## 系统设置中的 MCP 网关

平台管理员在 `/settings?tab=mcp-gateway` 查看只读策略。页面按当前身份和空间读取共享网关，切换身份或查询失败时不展示旧白名单。工具名和脱敏端点可在本地搜索。表中允许的端点与当前用户已经创建的 MCP 是两组独立数据。

平台经 [McpGatewayPolicyApi](../../studio-platform-java/src/main/java/io/agentstudio/platform/resources/McpGatewayPolicyApi.java) 校验权限后访问网关。网关从当前运行的连接器及内存策略读取监听范围、端口、线程与连接上限、超时和白名单。当前实现没有按时间窗口计数的限流。响应体大小、工具目录数量与请求频率分别说明。规则页不会连接名单中的外部服务。

响应采用[只读策略合同](../../studio-contracts/docs/mcp-gateway-policy.md)。首次启用时需要平台和独立 MCP 网关都加载支持该合同的版本。仅前端更新时不能显示生效规则。Agent 运行网关不参与策略查询。

## 验证

- 在 `studio-web` 执行 `pnpm exec vitest run src/features/resources/__tests__ src/router/__tests__/routes.test.tsx --testTimeout=30000 --hookTimeout=30000`，5 个文件、123 项测试通过。新增的[目录交互测试](../../studio-web/src/features/resources/__tests__/McpDirectory.test.tsx)覆盖切换来源、清除筛选、视图偏好、零工具、权限和旧配置检测。
- `pnpm build` 通过。窄屏表格行高调整后，`pnpm exec vite build` 也通过，共享 UI 包仍有体积警告。仓库根目录执行 `python3 studio-deploy/check_source_secrets.py --include-dist`，无命中。
- UI 验证阶段使用模拟数据检查了 1920×1080、1440×900 及窄屏卡片、视图切换、分页、筛选、慢查询、详情返回和无权限状态。在主 Chrome 复查了 320、390、600 像素宽的列表。临时操作页已删除，截图和检查记录移至前端根目录之外的本机 `output/mcp-directory-20261223/`。Vite 产物只包含两个正式 HTML 入口。
- 实际接入阶段，在指定测试账号通过平台工作区接口保存 10 个公开服务，共发现 63 个工具，启用 22 个只读工具。10 个服务各验证一次只读调用，核对操作账本为完成且无业务错误。未发布账号资源，未改 Agent 绑定。配置仅在本机私有网关配置和测试账号中，仓库不内置第三方授权。
- 入口、目录、路由与网关组件的 75 项前端测试通过，MCP 合同的 63 项测试通过。Web 类型检查和 Vite 生产构建通过。使用 `javac --release 17 -proc:none` 静态编译 14 个相关源码与测试文件。静态检查未执行 Java 测试。
- 本机经授权分两次切换独立 MCP 服务，第一次加载只读名单，第二次加载规则接口。第二次通过 `./mvnw -pl studio-mcp -am -DskipTests package` 构建，确认新包生效且配置相同。使用主浏览器当前账号在正式设置页查看 11 个端点，其中一个是原有的本机受控端点。按天气工具名搜索得到 1 条，清除并刷新恢复 11 条。切换后再次查询 AWS 区域成功。未登录访问平台策略接口和缺少平台身份访问内部接口均返回 401。未部署至远程环境。

- 扩大回归共 145 项，143 项通过。余下两项位于 `BuilderRuntimeField.test.tsx`，涉及 pi 和 google-adk 的完整 Chat URL 兼容性，本次未改动模型选择逻辑。

## 公开服务的实际查询

以下服务均使用 Streamable HTTP。验证时没有提交第三方密钥。公共托管服务可能限额或变更，查询请使用公开信息。除下表列出的操作外，其他已启用工具仅验证了目录与授权。

| 来源 | 账号内已启用 | 已实际调用 |
| --- | ---: | --- |
| [DeepWiki](https://docs.devin.ai/work-with-devin/deepwiki-mcp) | 3 | `read_wiki_structure` |
| [Microsoft Learn](https://github.com/MicrosoftDocs/mcp) | 2 | `microsoft_docs_search` |
| [Cloudflare Docs](https://github.com/cloudflare/mcp-server-cloudflare) | 1 | `search_cloudflare_documentation` |
| [GitMCP](https://github.com/idosal/git-mcp) | 3 | `search_generic_code` |
| [AWS Knowledge](https://awslabs.github.io/mcp/servers/aws-knowledge-mcp-server) | 3 | `aws___list_regions` |
| [Open-Meteo 社区服务](https://github.com/cyanheads/open-meteo-mcp-server) | 2 | `openmeteo_get_forecast` |
| [Wikipedia 社区服务](https://github.com/cyanheads/wikipedia-mcp-server) | 2 | `wikipedia_get_summary` |
| [Open Library 社区服务](https://github.com/cyanheads/openlibrary-mcp-server) | 1 | `openlibrary_search_books` |
| [OpenStreetMap 社区服务](https://github.com/cyanheads/openstreetmap-mcp-server) | 2 | `openstreetmap_reverse_geocode` |
| [World Bank 社区服务](https://github.com/cyanheads/worldbank-mcp-server) | 3 | `worldbank_get_country` |

## 回退

目录回退时还原 McpPage 的目录引用与页面容器，移除 McpDirectory、对应测试和 mcp.css。设置页回退时移除该页签与对应的只读路由，保留其他设置页。无需回退共享分页或迁移业务数据。运营授权独立管理，按端点撤销时保留其他规则和既有操作账本。
