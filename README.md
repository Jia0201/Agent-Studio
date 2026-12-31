# Agent Studio

**用 Java 和 React 搭建、调试和发布 AI 智能体。** 在工作台选模型、接知识库、配置工具，再用同一组问题比较不同版本的回答。应用可以通过独立 H5 页面或流式 API 提供给用户。

[首次安装](studio-deploy/LOCAL_DEV.md) · [依赖清单](studio-deploy/DEPENDENCIES.md) · [部署手册](studio-deploy/README.md) · [模块总览](#模块总览) · [开源致谢](#开源项目与致谢) · [使用与署名](#许可证)

**允许商用和自行修改，对外分发时须保留原作者 [Jia0201](https://github.com/Jia0201) 的署名。** [Apache-2.0](LICENSE) · [署名声明](NOTICE)

## 项目简介

以售后助手为例，可以先在模型广场对比两种模型，再在 Agent 操场创建应用。把退换货规则接入知识库，用 MCP 或 HTTP 工具查询订单，最后把结果呈现为可交互的卡片。发布前，用一组典型问题做回归评测，结合请求链路检查检索结果和工具调用。

| 要做的事 | 从这里开始 |
| --- | --- |
| 在 Windows 或 macOS 上登录工作台 | [本机安装、建库和创建管理员](studio-deploy/LOCAL_DEV.md) |
| 运行一次 Agent 对话 | [执行网关和三种执行底座](studio-agent-java/README.md)，另需可用模型及凭据 |
| 接入文档、搜索和外部工具 | [知识服务](studio-knowledge-java/README.md) · [MCP 网关](studio-mcp/README.md) |
| 在移动端展示应用或嵌入已有页面 | [H5 发布与宿主通信](studio-mobile/README.md) · [平台消费接口](studio-platform-java/EXPERIENCE-CONSUMERS.md) |
| 比较回答质量、排查请求耗时 | [自动评测](studio-eval-java/README.md) · [链路观测](studio-observability/README.md) |

## 快速开始

准备 **JDK 21、Node.js 24.18.x、pnpm 10.32.0、可连接的 MySQL 8**。仓库自带 Maven Wrapper。仅启动工作台和 Java 平台无需 Docker、Python 或 Redis。其他兼容版本与可选服务见[依赖清单](studio-deploy/DEPENDENCIES.md)。

在含 `pom.xml` 的仓库根目录打开终端。按数据库情况选择第一行或第二行，完成右侧说明后再启动。

| 步骤 | macOS | Windows PowerShell | 操作说明 |
| --- | --- | --- | --- |
| 新建本机开发库 | `./dev init-new` | `.\dev.cmd init-new` | 按[首次安装手册](studio-deploy/LOCAL_DEV.md)执行生成的 `platform.sql`，为专用账号授权，填写 `.local/dev/application-dev.yml` |
| 使用已有开发库 | `./dev init` | `.\dev.cmd init` | 填写连接信息、原库密钥和独立节点号，保留现有数据与账号 |
| 仅新建本机库首次执行 | `./dev account` | `.\dev.cmd account` | 按提示创建本地管理员 |
| 校验配置 | `./dev check` | `.\dev.cmd check` | 离线检查参数 |
| 启动平台和知识服务 | `./dev platform` | `.\dev.cmd platform` | 检查[平台](http://127.0.0.1:18100/healthz)和[知识服务](http://127.0.0.1:18119/readyz) |

新生成的配置默认启动知识服务。旧配置保持原样。要为旧配置启用知识服务、上传文档或查看召回记录，请按[知识库配置](studio-deploy/LOCAL_DEV.md#知识库配置)设置。

另开终端，在仓库根目录启动 React 工作台。两种系统使用同一组命令。

```sh
cd studio-web
pnpm install --frozen-lockfile
pnpm dev
```

打开 <http://127.0.0.1:5180/>。再次启动时保留本机配置，直接启动平台和前端即可。要运行 Agent 对话，请先准备执行网关的 MySQL 库和 Redis，启用 `runtime.enabled`，将平台启动命令换成 `./dev start` 或 `.\dev.cmd start`。在工作台配置模型后再发起请求。

## 系统架构

```mermaid
flowchart LR
    Web[React 工作台] --> Platform[Java 平台]
    H5[独立 H5] --> Platform
    API[外部应用] --> Platform
    Platform --> Runtime[执行网关]
    Platform --> Knowledge[知识服务]
    Platform --> Eval[评测服务]
    Platform --> Obs[观测服务]
    Platform --> Models[模型网关]
    Runtime --> Models
    Models --> Provider[模型服务]
    Runtime --> MCP[MCP 网关]
    Platform -. 获批脚本 .-> Sandbox[沙箱节点]
    Runtime -. 整会话隔离 .-> Sandbox
    Knowledge -. 可选 .-> ES[Elasticsearch]
```

图中展示主要调用关系。模型网关随平台进程装配。AgentScope、Google ADK 和 Pi 由执行网关按配置启用。各服务的数据库、凭据、内部端口及反向代理要求见[后端运行手册](studio-deploy/BACKENDS.md)。

## 模块总览

| 模块 | 技术栈 | 默认端口 | 核心职责 | 文档入口 |
|---|---|---|---|---|
| `studio-contracts` | JSON Schema · Node.js · Java | — | 跨服务接口契约、TypeScript 类型与多语言一致性测试 | [README](studio-contracts/README.md) |
| `studio-model-gateway` | Java 17 · OkHttp · WebSocket | `18118` | 统一出站模型网关、目标源校验、限流与 Token 计量 | [契约说明](studio-contracts/docs/model-gateway.md) |
| `studio-platform-java` | Java 17 · Spring Boot 4 · MyBatis-Plus | `18100` | 账户权限、租户空间、Agent/Skill/卡片编排、模型操场与发布 | [README](studio-platform-java/README.md) |
| `studio-agent-java` | Java 17 · AgentScope · Pi · ADK · Netty | `18108` / `18208` | 三底座执行网关、多智能体协作、会话持久化与事件推送 | [README](studio-agent-java/README.md) |
| `studio-knowledge-java` | Java 17 · Spring Boot 4 · PDFBox · POI | `18119` | 文档解析、父子分段、本地与可选 ES 混合检索（无业务表） | [README](studio-knowledge-java/README.md) |
| `studio-mcp` | Java 17 · MCP Java SDK · Tomcat 11 | `18105` | 远程 MCP 代理、HTTP 工具封装、策略审批与幂等审计账本 | [README](studio-mcp/README.md) |
| `studio-observability` | Java 17 · Spring Boot 4 · MyBatis-Plus | `18116` | OTLP/HTTP 链路采集、100 分片明细、调试检索与告警 | [README](studio-observability/README.md) |
| `studio-eval-java` | Java 17 · Spring Boot 4 · MyBatis-Plus | `18117` | Agent/Skills 自动化评测、`pass@k` / `pass^k` 与 Trace 回流 | [README](studio-eval-java/README.md) |
| `studio-sandbox` | Python 3.12 · FastAPI · Docker / gVisor | `8092` | 获批脚本禁网执行、可选整会话隔离 | [README](studio-sandbox/README.md) |
| `studio-web` | React · TypeScript · Vite | `5180` | Agent Studio Web 工作台 | [README](studio-web/README.md) |
| `studio-mobile` | React · TypeScript · Vite | `5181` | 独立 H5 体验渠道与 A2UI 移动端渲染 | [README](studio-mobile/README.md) |
| `studio-deploy` | Docker Compose · YAML · Python | — | 共享服务配置、容器编排、本地隔离启动与仓库合规检查 | [后端指南](studio-deploy/BACKENDS.md) |

## 部署

[部署手册](studio-deploy/README.md)介绍构建顺序、数据库初始化、服务身份、前端发布、健康检查和回退。生产环境需单独准备首位管理员，开发库的 `dev account` 仅限本机测试。

- [Compose 文件](studio-deploy/compose.yaml)编排平台、执行网关、知识服务和评测服务。MySQL、Redis、Web、H5、MCP、反向代理及其他可选组件需另行准备。
- Web 发布静态构建目录。H5 需要独立 Node.js 服务处理入口策略和 API 代理。两个前端使用不同来源。
- 保留原有数据库对应的密钥。私有配置放在受控目录中。请勿提交 `.local/`、`output/`、个人环境文件、运行日志或模型凭据。

## 完整构建与验证

在仓库根目录运行 `./mvnw verify`，Windows 使用 `.\mvnw.cmd verify`。如需单独构建服务，可用 `./mvnw -pl studio-platform-java -am verify`。Java 测试包含媒体处理，若测试 JVM 堆空间不足，可在命令后追加 `"-DargLine=-Xmx2560m"`。

| 工作目录 | 按顺序执行 |
| --- | --- |
| `studio-web/` 和 `studio-mobile/`，分别运行 | `pnpm install --frozen-lockfile`、`pnpm typecheck`、`pnpm test`、`pnpm build` |
| `studio-contracts/`、`studio-agent-java/pi-native/`，分别运行 | `npm ci --ignore-scripts`、`npm test` |
| `studio-sandbox/` | `uv sync --frozen`、`uv run --frozen pytest -q` |
| 根目录，Java 构建后 | `python3 studio-deploy/check_backend_layout.py`、`python3 studio-deploy/check_business_storage.py` |
| 根目录，提交前 | `python3 -B -m unittest discover -s studio-deploy`、`python3 studio-deploy/check_source_secrets.py --include-dist` |

Windows 使用对应的 Python 3 命令。独立镜像、外部模型和真实部署的集成用例依赖相应环境，检查测试输出中的跳过项。贡献前请阅读[协作约定](agent.md)、[工程规范](spce/README.md)和[架构决策与变更记录](docs/README.md)。

## 许可证

Agent Studio 自有代码采用 [Apache License 2.0](LICENSE)。你可以将它用于个人或商业项目，也可以自行修改，无需公开修改后的源码。

**对外分发源码、安装包或修改版时**，请按许可证第 4 条保留原作者署名。

1. 随包附上完整的 [LICENSE](LICENSE) 和 [NOTICE](NOTICE)。也可以把 `NOTICE` 中适用的署名内容放在随附文档或产品通常展示第三方声明的位置。
2. 在改动过的文件中显著说明已做修改。分发源码时，保留适用的版权、专利、商标和署名声明。

如果只在内部使用，或仅提供在线服务且没有向用户分发软件副本，也欢迎在项目介绍或「关于」页面注明来源。

**署名示例**

> 本项目基于 [Agent Studio](https://github.com/Jia0201/Agent-Studio) 开发，原作者为 [Jia0201](https://github.com/Jia0201)。

第三方代码、素材、模型和运行环境保留各自的许可及署名。分发前请核对[第三方组件、使用范围和许可声明](THIRD_PARTY_NOTICES.md)。

## 开源项目与致谢

感谢以下项目的维护者与贡献者。表中同时列出直接依赖和设计参考，实际依赖版本以构建清单与锁文件为准。

<details>
<summary>展开查看框架、协议、图标、提示词和内置 Skill 的来源与用途</summary>

### 核心框架、存储与网络设施

| 项目 | 许可证 | 在 Agent Studio 中的用途 |
|---|---|---|
| [Spring Boot](https://github.com/spring-projects/spring-boot) | Apache-2.0 | 各 Java 后端服务启动、配置装配、Bean 生命周期与可执行 JAR 打包 |
| [MyBatis-Plus](https://github.com/baomidou/mybatis-plus) & [MyBatis-Spring](https://github.com/mybatis/spring) | Apache-2.0 | 平台、观测与评测服务的 ORM 映射、动态分表、条件构造、分页与 Spring 事务集成 |
| [HikariCP](https://github.com/brettwooldridge/HikariCP) | Apache-2.0 | 各 Java 后端服务的高性能 JDBC 数据库连接池 |
| [Netty](https://github.com/netty/netty) | Apache-2.0 | 执行网关 WebSocket 握手、帧聚合与高并发连接管理 |
| [OkHttp](https://github.com/square/okhttp) | Apache-2.0 | 模型网关、知识回调与固定 DNS 防 SSRF 出站 HTTP 传输 |
| [Bucket4j](https://github.com/bucket4j/bucket4j) | Apache-2.0 | 对外智能体接口按 API Key 与自然秒执行限流 |
| [Caffeine](https://github.com/ben-manes/caffeine) | Apache-2.0 | 短期令牌桶、待接管连接与已校验绑定摘要的有界本地缓存 |
| [Jedis](https://github.com/redis/jedis) | MIT | 平台缓存、网关通知与运行时上下文缓存的 Redis Java 客户端 |
| [Logback](https://github.com/qos-ch/logback) & [SLF4J](https://github.com/qos-ch/slf4j) | EPL-2.0 / LGPL-2.1 · MIT | 请求链路 MDC 关联、分级日志、滚动归档与脱敏输出 |
| [Apache Maven](https://github.com/apache/maven) & [Maven Wrapper](https://github.com/apache/maven-wrapper) | Apache-2.0 | Java 多模块统一构建与工具版本锁定 |
| [gVisor](https://github.com/google/gvisor) | Apache-2.0 | 沙箱节点生产级容器运行时隔离（`runsc`）与网络隔离依据 |

### 智能体底座与协议生态

| 项目 | 许可证 | 在 Agent Studio 中的用途 |
|---|---|---|
| [AgentScope Java](https://github.com/agentscope-ai/agentscope-java) | Apache-2.0 | 智能体核心执行底座、Java 扩展与组件装配（版本与补丁见 [组件清单](studio-agent-java/components.lock.json)） |
| [Google ADK Java](https://github.com/google/adk-java) | Apache-2.0 | 并存执行底座（`com.google.adk:google-adk:1.16.0`，`LlmAgent` / `Runner` / `EventsCompactionConfig` / `BaseTool`） |
| [Pi Coding Agent](https://github.com/earendil-works/pi) | MIT | 会话树、分支与上下文压缩，执行网关使用 1.12.0 官方 SDK（详见 [Pi 原生进程](studio-agent-java/pi-native/README.md)） |
| [pi-mono](https://github.com/badlogic/pi-mono) & [pi-mono-java](https://github.com/MarcelLeon/pi-mono-java) | MIT | 借鉴 `pi-agent-core` 多轮循环、Steering 队列、工具钩子及可分支 JSONL 会话树设计 |
| [Model Context Protocol Java SDK](https://github.com/modelcontextprotocol/java-sdk) | MIT | `studio-mcp` 的 MCP 客户端、服务端传输与工具协议实现 |
| [A2UI (Agent-to-User Interface)](https://github.com/a2ui-project/a2ui) | Apache-2.0 | `studio-web` 与 `studio-mobile` 通过 `@a2ui/react` / `@a2ui/web_core` 实现声明式动态交互卡片渲染与 `userAction` 回传 |
| [JTokkit](https://github.com/knuddelsgmbh/jtokkit) | MIT | 执行服务通过 `com.knuddels:jtokkit:1.1.0` 按成员校验模型文本输入 Token 长度 |

### 知识库、文档解析与检索

| 项目 | 许可证 | 在 Agent Studio 中的用途 |
|---|---|---|
| [Apache PDFBox](https://github.com/apache/pdfbox) | Apache-2.0 | `studio-knowledge-java` 按页提取 PDF 文本并保留页码 |
| [Apache POI](https://github.com/apache/poi) & [Apache Commons CSV](https://github.com/apache/commons-csv) | Apache-2.0 | `studio-knowledge-java` 解析 DOCX / XLSX / PPTX / DOC / CSV 文档 |
| [Elasticsearch](https://github.com/elastic/elasticsearch) | REST 客户端与服务端分别核对 | 参考官方过滤 kNN 与 RRF 规范，通过 REST Client 提供可选 BM25 与向量检索后端 |
| [Dify](https://github.com/langgenius/dify) | 仅作设计参考 | 参考知识库父子分段、混合召回与图文加工的产品设计（未引入其源码或运行服务） |
| [PDF.js](https://github.com/mozilla/pdf.js) | Apache-2.0 | 浏览器端 Skills 物料 PDF 文本提取与扫描页渲染 |
| [zip.js](https://github.com/gildas-lormeau/zip.js) | BSD-3-Clause | 浏览器端解包 ZIP、DOCX 与 XLSX |
| [Tesseract.js](https://github.com/naptha/tesseract.js)、[WASM Core](https://github.com/naptha/tesseract.js-core) & [tessdata](https://github.com/naptha/tessdata) | Apache-2.0 / MIT | Skills 图片与扫描页的浏览器本地中英文 OCR 识别 |

### 可观测与自动化评测体系

| 项目 | 许可证 | 在 Agent Studio 中的用途 |
|---|---|---|
| [OpenTelemetry GenAI Semantic Conventions](https://github.com/open-telemetry/semantic-conventions) | Apache-2.0 | 标准化 `gen_ai.*` Span、Token 用量与 `gen_ai.evaluation.result` OTLP/HTTP 语义规范 |
| [Arize OpenInference](https://github.com/Arize-ai/openinference) & [Langfuse](https://github.com/langfuse/langfuse) | Apache-2.0 · MIT | 借鉴智能体追踪分类体系、Trace/Span 瀑布流与评测反馈闭环设计（详见 [观测模块致谢](studio-observability/README.md#开源项目与致谢)） |
| [Google ADK](https://github.com/google/adk-python)、[OpenAI Evals](https://github.com/openai/evals) & [OpenAI Agents SDK](https://github.com/openai/openai-agents-python) | Apache-2.0 · MIT | 参考工具轨迹评估、结构化评分器与 Trace-to-Eval 数据飞轮设计 |
| [Promptfoo](https://github.com/promptfoo/promptfoo)、[Inspect AI](https://github.com/UKGovernmentBEIS/inspect_ai) & [DeepEval](https://github.com/confident-ai/deepeval) | MIT · Apache-2.0 | 参考声明式评测配置互通、安全护栏与多维评估指标（详见 [评测模块致谢](studio-eval-java/README.md)） |
| [networknt/json-schema-validator](https://github.com/networknt/json-schema-validator) & [SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) | Apache-2.0 | Draft 2020-12 JSON Schema 校验与安全模式 YAML 解析 |

### 前端图标、提示词与内置 Skill 参考

| 项目 | 许可证与本地声明 | 在 Agent Studio 中的用途 |
|---|---|---|
| [Lobe Icons](https://github.com/lobehub/lobe-icons) | [MIT 许可](studio-web/public/licenses/lobe-icons.txt) | 模型管理卡片使用 `@lobehub/icons-static-svg` 1.107.0 的 10 个本地图标（OpenAI 与小米 MiMo 使用自定义配色） |
| [f/prompts.chat](https://github.com/f/prompts.chat/blob/main/prompts.csv) | [CC0 1.0](https://github.com/f/prompts.chat/blob/main/LICENSE) | 选取 20 个提示词场景改写为带变量的中文提示词模板 |
| [OpenAI Skills · skill-creator](https://github.com/openai/skills/tree/49f948faa9258a0c61caceaf225e179651397431/skills/.system/skill-creator) | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/skill-builder/skill-creator/LICENSE.txt) | Skill 创建助手的创建与渐进式加载规范 |
| [Superpowers · verification-before-completion](https://github.com/obra/superpowers/tree/522986dabe61efd8bee711a6ffe30df679cf6195/skills/verification-before-completion) | [MIT](studio-platform-java/src/main/resources/builtin-skills/skill-builder/verification-before-completion/LICENSE.txt) | Skill 创建助手的完成前核实证据流程（© 2025 Jesse Vincent） |
| [anthropics/skills · frontend-design](https://github.com/anthropics/skills/blob/719bc4d770751e89b8937629f83a2f87bcdef070/skills/frontend-design/SKILL.md) | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-ui-design/LICENSE.txt) | 卡片设计助手「视觉设计与配色」方法适配 |
| [pbakaus/impeccable · layout](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/layout.md) | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-layout/LICENSE.txt) | 卡片设计助手「信息布局与数据配比」方法适配 |
| [pbakaus/impeccable · adapt](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/adapt.md) | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-h5-adapt/LICENSE.txt) | 卡片设计助手「H5 窄屏与触控适配」方法适配 |
| [a2ui-project/a2ui · a2ui](https://github.com/a2ui-project/a2ui/blob/dcc9f1820f6daacb2b8cd78ef2aa630c7f517651/skills/a2ui/SKILL.md) | [Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-a2ui-compose/LICENSE.txt) | 卡片设计助手「A2UI 结构与交互配置」方法适配 |
| [addyosmani/agent-skills · code-review-and-quality](https://github.com/addyosmani/agent-skills/blob/702dac3bb2282d8c88c003acb15070e21331cd08/skills/code-review-and-quality/SKILL.md) | [MIT](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-code-quality/LICENSE.txt) | 卡片设计助手「代码规范与生成自检」方法适配 |

### 工程规范、工具与安全参考

| 项目 | 在 Agent Studio 中的用途 |
|---|---|
| [阿里巴巴 P3C](https://github.com/alibaba/p3c) | 参考《Java 开发手册》黄山版 MySQL 建表与索引规约（未复制手册或引入其运行时代码） |
| [OWASP Cheat Sheet Series](https://github.com/OWASP/CheatSheetSeries) | 凭据保管、授权边界、防 SSRF 与接口安全设计参考 |
| [MADR](https://github.com/adr/madr/blob/develop/template/adr-template-minimal.md) | 架构决策记录（ADR）结构参考 |
| [FFmpeg](https://ffmpeg.org/) | 从颜色源生成单帧视频测试样本，见[样本生成说明](THIRD_PARTY_NOTICES.md) |
| [google-java-format](https://github.com/google/google-java-format) & [Ruff](https://github.com/astral-sh/ruff) | Java 代码格式化（AOSP 风格）与 Skills Python 静态检查/格式化 |

</details>
