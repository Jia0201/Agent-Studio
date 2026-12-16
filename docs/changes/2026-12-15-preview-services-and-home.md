# 2026-12-15 预览服务和首页动效

## 运行状态

上次重启使用了两个服务的单元测试配置。观测的 100 张明细表曾在[演练库](2026-12-15-platform-cutover.md)验证。该库已清理。只读查询当前 MySQL 实例未发现观测、评测的专用库或其关键表。平台的模型事件库与观测明细库各自独立。当前两个进程仍为内存模式，默认范围的查询没有返回记录，不能据此推断所有租户均为空。

## 统一启动入口

在仓库根目录使用 `python3 studio-deploy/local_stack.py start --components runtime` 管理独立网关。其它操作为 `status` 和 `stop`。首次启动生成两枚独立的本机服务凭据，保存在忽略目录下仅所有者可读写的文件中，后续启动复用。浏览器不接收这两枚凭据。官方执行仍由平台直连，未给独立网关复用官方管理员身份。本机已验证两类授权请求可到达不存在的合成资源，未授权和带浏览器来源的请求均返回 401。

观测和评测准备好持久库后可用 `python3 studio-deploy/local_stack.py start --components observability,eval`。此入口禁止回退到 H2，关闭自动建表。独立单元测试仍可直接使用各模块的 test 配置。

| 组件 | 专用测试库及结构 | 连接配置前缀 | 独占节点号 |
| --- | --- | --- | --- |
| observability | `studio_obs_test`，100 张明细表、6 张核心表、4 张告警表 | `STUDIO_OBS_DB` | `STUDIO_OBS_NODE_ID` |
| eval | `studio_eval_test`，8 张业务表 | `STUDIO_EVAL_DB` | `STUDIO_SNOWFLAKE_NODE` |

每个前缀配置 `_URL`、`_USER`、`_PASSWORD`。用进程环境或 `.local/v2-runtime/preview-observability.env`、`.local/v2-runtime/preview-eval.env` 分别注入，文件权限为 0600。使用单一主机、对应库名和 `?sslMode=VERIFY_IDENTITY` 的 MySQL JDBC URL。仅本机测试允许 `REQUIRED`，它不能校验服务端身份。平台凭据不自动转交。观测查询、采集和评测授权分别使用服务自己的配置。

## 切换和回退

1. 来自临时启动器的进程仍有独立 PID 记录。切换前确认实例、库名、空库状态和访问范围。核实旧进程全范围数据，有待保留数据时先冻结写入并完成导出和恢复验证。关闭 H2 进程会销毁内存数据。
2. 经授权后仅对全新专用空库执行[观测初始化](../../studio-observability/src/main/java/io/agentstudio/observability/persistence/ObservabilityOrmConfig.java)和[评测建表](../../studio-eval-java/src/main/resources/db/eval-mysql.sql)。严禁在平台主库执行。使用不同节点号和专用身份，先在隔离端口验证，再切换预览。
3. 校验 00–99 全部分表和辅助表、连接目标、租户范围、写读及重启留存。单独健康检查不足以证明存储切换。采集导出与评测回溯另行验证。
4. 切换前失败保留原进程。切换后已有写入时先停写、保留并核对增量，修复配置后恢复同一持久库。不要回退到临时内存库或删除数据。

## 首页

创建区右侧的粒子带沿输入框上沿展开，24 秒循环。左侧的 SVG 小熊平时露头搭爪，先转向再起身侧行，停下后趴回边框。每次往返 20 秒。鼠标靠近时小熊转头，悬停时停步，点击或键盘激活显示爱心。装饰仅用于首页，不参与表单提交、对话、后端请求和数据存储。

位置随输入框宽度调整。页面离开视口、切到后台或系统选择减少动效时停止连续动画。步态测试覆盖两侧转向、不同路程、支撑脚落点与循环衔接。走动时身体朝向行进方向，脸保留四分之三视角，双眼与双耳保持可见。受控浏览器核对前后走向、悬停和光标保留。工作台产物下的 `output/playwright/creation-bear-turn.gif` 为按 50 毫秒取样的浏览器局部录屏。

侧身版工作台运行 `pnpm test`，12 项边界测试与 309 项单元测试通过。调整侧脸后再运行 `pnpm exec vitest run src/features/studio/__tests__/{CreationBear,BuilderSession,BuilderApi,StudioShell}.test.tsx`，56 项通过。受控数据覆盖 320、390、620、821、1280、1440 和 1920 像素宽度，另检查切换减少动态效果、重新跟随鼠标、键盘触发、草稿内容和焦点。

如需撤回，移除 StudioHome 中的 creation-stage 和 creation-scene 包裹及两个动效组件的引用，保留原 Composer 和模型选择。相应文件为 builder 下的 CreationOrbit、CreationBear、cubMotion 及单独的 CreationBear 测试。

验证通过的项目包括启动脚本 34 项、两个 Java 生产配置测试、工作台 42 项、前端类型检查和构建。Chrome 使用受控数据核对 1920、1440、1280、390 像素宽度，验证循环、减少动态效果及快捷输入。未执行远端 DDL、真实模型调用或生产部署。
