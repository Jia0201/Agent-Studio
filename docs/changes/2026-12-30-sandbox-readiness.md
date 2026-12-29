# 沙箱开源专项复核与修复

沿用[仅执行时隔离](2026-12-15-execution-isolation.md)和[会话编程](2026-12-26-sandbox-programs.md)。本次不改变隔离模式，不增加数据库列，不开启运行时安装依赖或默认联网。此记录补充[全仓开源检查](2026-12-29-open-source-readiness.md)中的镜像、授权及部署事项。

## 行为变化

- 节点在创建时分配一次性标签。脚本、在线会话和离线探针只按完整容器 ID 清理。创建失败或删除应答丢失后要先按标签核实，确认不存在才释放对应容量。工作区权限异常仍拒绝访问，定时任务继续处理会话并在权限恢复后重试。过期时间仍为最后使用满七天。
- 区分脚本自身失败、明确未启动和结果未知。只有已核实的执行失败或超时才给草稿返回确定失败。平台、托管回调和运行网关按[容量回执](../../studio-contracts/docs/skill-sandbox-execute-v1.md#容量与输出)处理忙状态，不自动重发。原有请求表记录新状态 `not_started`，未知结果仍禁止自动重放。
- 输入按紧凑 UTF-8 JSON 校验，网关分开控制输出正文和传输大小。模型上下文中的大结果会标记截断，完整平台回执保留。整会话默认中间回调等待时间改为 360 秒。手写配置缺少 `maxScriptMode` 时上限从 `full` 收紧为 `auto`，首次安装使用[策略样例](../../studio-sandbox/config/policy.example.json)。旧控制面需显式开启脚本，生产回调要求 HTTPS。
- [程序镜像](../../studio-sandbox/guest-launcher/IMAGES.md)统一为 linux/amd64，Python 和 Node.js 使用独立锁，工作台按锁展示预装包。新镜像默认不包含 PyMuPDF。使用该库的脚本应先迁移，或由部署方另行审核授权和镜像。

## 验证范围

在独立源码快照和临时目录中执行，未切换共享预览或改写 Git 历史。

| 命令和范围 | 结果 |
| --- | --- |
| 沙箱 `python -B -m pytest -p no:cacheprovider -q` | 269 通过，2 项本机 Docker 用例默认跳过。另用已有的四种本机测试镜像运行 `test_guest_references_across_disposable_containers` 通过，核对附件、跨容器工作区和输出。 |
| Maven 离线 `-pl studio-platform-java -am test`，限定 SandboxPolicy、SkillExecution、PythonAnalysis、InternalToolAccess、CodeToolRunner、SkillPreviewRun、SkillSandboxRun、ToolWorkspaceDispatch、NativeToolTurns 九类测试 | 69 通过。 |
| Maven 离线 `-Psession-probe -pl studio-sandbox/session-worker -am test`，限定沙箱回执、工具、隔离对话与工作进程测试 | 网关 83 通过，会话工作进程 20 通过。三底座使用受控模型响应。 |
| `node --test studio-contracts/test/sandbox-protocols.test.mjs studio-deploy/tests/tool-environment.test.mjs` 和工作台 ToolsPage 的运行环境测试 | 20 项契约和清单测试、1 项工作台组件测试通过。 |
| `./build-programs.sh --prepare-context`、`npm ci`、ExcelJS 多工作表读写与 ZIP 解压、Python 3.12 Linux wheel 哈希锁解析 | 通过。已实际编译 Go 启动器。Python 为目标平台解析，未实际安装 Linux wheel。Node.js 24 上 WorkbookReader 的额外流式读取检查存在间歇性失败，见镜像说明。 |

本次未构建或分发完整镜像，未在生产 Linux/runsc、真实模型、生产数据库上验收。历史提交含作者邮箱，公开历史需由全仓发布流程核实。发布前仍应按最终摘要核验依赖、许可材料和镜像层。

## 全仓依赖升级后的复测

- 节点改为 FastAPI 0.170.3 和 Starlette 1.11.2。pytest 与 pytest-asyncio 升级到 9.2.0 和 1.5.0。测试使用已有 HTTPX 的异步 ASGI 传输，启动、关闭生命周期与工作区均在隔离目录中验证。冻结安装后 270 项通过，需镜像的 2 项按默认条件跳过。
- Python 程序镜像更新 Requests、Pillow、pdfplumber 和 pdfminer.six。Linux x86-64 的 38 个锁定包通过 Python 3.12 wheel 解析与哈希约束检查。只执行了安装预检。节点和程序镜像合并去重后 58 个 Python 包版本中，Pillow 13.0.0 仍匹配 [GHSA-rr9w-vmjp-9cg9](https://github.com/advisories/GHSA-rr9w-vmjp-9cg9)，当次核对时没有上游修复版。
- Node.js 程序镜像使用 csv-parse 7.0.2，限定 ExcelJS 的 unzipper 和 uuid 版本。冻结安装后，在 macOS 的 Node.js 22.23.2 上验证 CSV、ExcelJS 含条件格式的多表读写、ZIP 流式解压及 WorkbookReader，Node.js 24 也通过默认测试。补齐 saxes 的 ISC 声明。按 npm 锁文件去重查询 92 个版本，未匹配 OSV 公告。
- Java 程序镜像升级到 Jackson 2.21.9 和 Log4j API 2.25.6。20 个 JAR 和同名 POM 均与 Maven Central 校验值一致，在线、离线打包共同核对 [SHA-256 清单](../../studio-sandbox/guest-launcher/java-libraries.sha256)，复用 curvesapi 的 BSD 声明。20 个 Java 依赖版本未匹配 OSV 公告。以 JDK 23 的 `--release 21` 编译后在本地验证 POI、PDFBox 与 Jackson 的基础读写，Log4j API 提示缺少日志提供者。20 项沙箱契约和工作台运行环境清单测试通过。

上述安全公告匹配按 2026-12-30 的公开包版本查询，未覆盖基础镜像及操作系统组件。复测没有启动 Docker，未用新版本镜像重复容器验收。

## 发布与回退

按[运维说明](../../studio-sandbox/OPERATIONS.md)准备策略和镜像。先排空调用，按节点、平台、网关顺序部署并核对运行时及容量回执。旧节点的普通 429 仍按未知处理。回退前排空请求，恢复先前审批的镜像摘要和匹配的服务版本、配置及工作台清单。保留工作区卷与回执。旧版本无法识别的新回执须人工核对，禁止清表或重放。
