# Agent Studio

所有现有及后续软件项目统一放在本目录，以 `project/` 为唯一 Git 仓库根目录。
沿用原 `studio` 的 Git 历史和远程配置，当前改造分支为 `studio-v2`。
Java 后端由根 Maven 工程统一构建，服务可独立部署。依赖和运行数据不纳入版本管理。

```text
project/
├── agent.md                协作入口
├── docs/                   项目决策、修改和变更记录
├── spce/                   团队开发规范与验收方法
├── output/                 本机临时验证脚本、测试报告与历史归档，全部忽略
├── pom.xml                 Java 多模块构建与依赖管理
├── studio-contracts/       跨服务合同、JSON Schema、样例与测试
├── studio-mcp/             Java MCP 网关、管理接口与受控调用实现
├── studio-platform-java/   Java 平台配置版本与官方对象映射（业务模块尚未全部迁移）
├── studio-agent-java/      官方完整 Service 集成、模型 SPI 与显式补丁
├── studio-mobile/          独立 H5 及正式渠道接入
├── studio-web/             独立 React 完整工作台前端及独立 Java 验证入口
├── studio-sandbox/         三底座会话节点、获批脚本执行器和离线验收探针
├── studio-observability/   独立观测服务
├── studio-eval-java/       独立 Java 评测服务
├── studio-knowledge-java/  独立 Java 知识服务
├── studio-deploy/          本地隔离启动、验证及旧部署保护
├── deploy-ai-studio.sh     已禁用的历史部署入口，执行即退出
└── .local/                 本机私密配置、工具链与运行状态，全部忽略
```

三套底座默认[仅执行时隔离](studio-contracts/docs/execution-isolation-v1.md)，普通对话在网关进程中运行，Python 和 Skill 脚本按次进入沙箱。可显式开启[整会话隔离](docs/changes/2026-12-15-session-sandbox.md)。独立沙箱源码位于 `studio-sandbox/`。[知识库](docs/changes/knowledge-enhanced.md) 支持工作空间或租户内共享，多个智能体可挂载同一资料库。[独立知识服务](studio-knowledge-java/README.md) 执行切片与检索，基础文本检索不依赖模型，也可按库启用向量、图片描述、Elasticsearch 和精排。
目录存在、构建通过和业务验收是不同状态；各工程仍需按阶段验收。

后端的统一构建、环境选择、Dockerfile 和启动命令见 [后端工程说明](studio-deploy/BACKENDS.md)。

## 协作与变更

先读 [agent.md](agent.md) 和 [开发约定](spce/README.md)。在 [docs](docs/README.md) 检索项目决策和改动。新克隆不含 `output/` 和 `.local/`，详见[本地产物与配置](docs/changes/2026-12-16-local-artifacts.md)。[2026 年 11 月的仓库和测试库决策](docs/history/2026-11/REPOSITORY-AND-DB-DECISIONS.md) 保留当时的背景。

## 工作入口

- 平台和服务的构建、配置与启动见 [后端工程说明](studio-deploy/BACKENDS.md)。旧版 `studio/` 的构建命令仅适用于对应历史版本。
- 合同：进入 `studio-contracts/`，`npm ci --ignore-scripts` 后 `npm test`。
- Java MCP：进入 `studio-mcp/`，已有 Java 服务源码；受控测试工具不代表真实业务 MCP 已联调。
- 独立工作台：见 `studio-web/README.md`。默认入口保留原页面；Java 验证入口为 `/java.html`，不能当完整平台替代品。
- 历史部署脚本：`deploy-ai-studio.sh` 已增加退出保护；原远程脚本保存在 Git 历史中。
- 多项目编辑：打开外层 `../agent-studio.code-workspace`。
- 本轮方案：`../design/agent-studio-split-20261101/`。
- UI 基准：`../UI物料/Agent-Studio-Dev-Handoff-20260927/`。

## 开源项目与致谢

感谢以下项目的贡献者。引入或借鉴其他开源项目时，请在同一次变更中补充仓库链接、用途和适用的许可说明。

| 项目 | 在 Agent Studio 中的用途 |
|---|---|
| [Netty](https://github.com/netty/netty) | 执行网关的 WebSocket 升级、帧聚合与连接管理，Apache-2.0。 |
| [Bucket4j](https://github.com/bucket4j/bucket4j) | 对外智能体接口按 API Key 和自然秒执行限流，Apache-2.0。 |
| [Caffeine](https://github.com/ben-manes/caffeine) | 管理短期令牌桶、待接管连接和已校验的绑定摘要，Apache-2.0。 |
| [Lobe Icons](https://github.com/lobehub/lobe-icons) | 模型管理卡片使用 `@lobehub/icons-static-svg` 1.107.0 的 10 个本地图标，OpenAI 和小米 MiMo 使用自定义配色。[MIT 许可](studio-web/public/licenses/lobe-icons.txt)。 |
| [PDF.js](https://github.com/mozilla/pdf.js) | Skills 物料的 PDF 文字提取和扫描页渲染，Apache-2.0。 |
| [Apache PDFBox](https://github.com/apache/pdfbox) | Java 知识服务按页提取知识库 PDF 中的文字并保留页码，Apache-2.0。 |
| [zip.js](https://github.com/gildas-lormeau/zip.js) | 浏览器内解包 ZIP、DOCX 和 XLSX，BSD-3-Clause。 |
| [Tesseract.js](https://github.com/naptha/tesseract.js)、[WASM 核心](https://github.com/naptha/tesseract.js-core) 和 [tessdata](https://github.com/naptha/tessdata) | Skills 图片和扫描页的本地中英文识别。引擎 Apache-2.0，语言数据 npm 包标注 MIT。 |
| [阿里巴巴 P3C](https://github.com/alibaba/p3c) | 参考《Java 开发手册》黄山版 MySQL 建表与索引规约。感谢原作者和维护者，未复制手册或引入其运行时代码。 |
| [JTokkit](https://github.com/knuddelsgmbh/jtokkit) | 执行服务通过 Maven 引入 `com.knuddels:jtokkit:1.1.0`（MIT），按成员检查模型文本输入长度。 |
| [AgentScope Java](https://github.com/agentscope-ai/agentscope-java) | 官方执行服务、Java 扩展和组件装配，版本、提交与本地补丁见 [组件清单](studio-agent-java/components.lock.json)。 |
| [Model Context Protocol Java SDK](https://github.com/modelcontextprotocol/java-sdk) | MCP 客户端、服务传输和工具协议实现。 |
| [Apache Maven](https://github.com/apache/maven) 与 [Maven Wrapper](https://github.com/apache/maven-wrapper) | 多模块构建及固定工具版本。参考 [贡献指南](https://github.com/apache/maven/blob/master/CONTRIBUTING.md) 组织分模块测试和完整回归。 |
| [Spring Boot](https://github.com/spring-projects/spring-boot) | Java 平台启动、配置、Bean 生命周期和可执行包，另参考其贡献指南。 |
| [MyBatis-Plus](https://github.com/baomidou/mybatis-plus) | Java 平台与评测的数据映射、条件构造和 MySQL 分页。 |
| [MyBatis-Spring](https://github.com/mybatis/spring) | 评测通过 SqlSessionTemplate 参与 Spring JDBC 事务，沿用 Apache-2.0 许可。 |
| [Logback](https://github.com/qos-ch/logback) 与 [SLF4J](https://github.com/qos-ch/slf4j) | 请求关联、分级记录、文件滚动和异步访问日志。 |
| [MADR](https://github.com/adr/madr/blob/develop/template/adr-template-minimal.md) | 参考其决策记录结构，补充验证与回退。 |
| [Dify](https://github.com/langgenius/dify) | 参考知识库父子分段、混合召回和图文加工的产品设计。未引入 Dify 代码或运行服务。 |
| [Elasticsearch](https://github.com/elastic/elasticsearch) | 参考官方过滤 kNN 和 RRF 文档，使用 REST 接口建立可选的 BM25 和向量索引。融合由平台执行。 |
| [google-java-format](https://github.com/google/google-java-format) | 用 AOSP 风格统一 Java 源码格式。 |
| [f/prompts.chat](https://github.com/f/prompts.chat/blob/main/prompts.csv) | 从提示词集选取 20 个场景，改写为带变量的中文模板。提示词数据采用 [CC0 1.0](https://github.com/f/prompts.chat/blob/main/LICENSE)。 |
| [OpenAI Skills · skill-creator](https://github.com/openai/skills/tree/49f948faa9258a0c61caceaf225e179651397431/skills/.system/skill-creator) | Skill 创建助手使用其创建与渐进式加载规范，适配平台候选包与输入约定。[Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/skill-builder/skill-creator/LICENSE.txt)。 |
| [Superpowers · verification-before-completion](https://github.com/obra/superpowers/tree/522986dabe61efd8bee711a6ffe30df679cf6195/skills/verification-before-completion) | Skill 创建助手将完成前核实证据的流程用于脚本检查和沙箱回执。© 2025 Jesse Vincent，[MIT](studio-platform-java/src/main/resources/builtin-skills/skill-builder/verification-before-completion/LICENSE.txt)。 |
| [anthropics/skills · frontend-design](https://github.com/anthropics/skills/blob/719bc4d770751e89b8937629f83a2f87bcdef070/skills/frontend-design/SKILL.md) | 卡片设计助手的「视觉设计与配色」依据上游方法改写，适配 Studio 卡片协议。[Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-ui-design/LICENSE.txt)。 |
| [pbakaus/impeccable · layout](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/layout.md) | 卡片设计助手的「信息布局与数据配比」依据上游方法改写，适配 Studio 卡片协议。[Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-layout/LICENSE.txt)。 |
| [pbakaus/impeccable · adapt](https://github.com/pbakaus/impeccable/blob/db524262c0fb5816e768eb54929d5ff7bcd0b143/plugin/skills/impeccable/reference/adapt.md) | 卡片设计助手的「H5 窄屏与触控适配」依据上游方法改写，适配 Studio 卡片协议。[Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-h5-adapt/LICENSE.txt)。 |
| [a2ui-project/a2ui · a2ui](https://github.com/a2ui-project/a2ui/blob/dcc9f1820f6daacb2b8cd78ef2aa630c7f517651/skills/a2ui/SKILL.md) | 卡片设计助手的「A2UI 结构与交互配置」依据上游方法改写，适配 Studio 卡片协议。[Apache-2.0](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-a2ui-compose/LICENSE.txt)。 |
| [addyosmani/agent-skills · code-review-and-quality](https://github.com/addyosmani/agent-skills/blob/702dac3bb2282d8c88c003acb15070e21331cd08/skills/code-review-and-quality/SKILL.md) | 卡片设计助手的「代码规范与生成自检」依据上游方法改写，适配 Studio 卡片协议。[MIT](studio-platform-java/src/main/resources/builtin-skills/a2ui-builder/card-code-quality/LICENSE.txt)。 |
| [Ruff](https://github.com/astral-sh/ruff) | Skills 的 Python 静态检查与格式化。 |
| [OWASP Cheat Sheet Series](https://github.com/OWASP/CheatSheetSeries) | 感谢 OWASP 社区提供凭据保管、授权与接口保护指南，供安全检查与部署设计参考。 |
| [Pi Coding Agent](https://github.com/earendil-works/pi) | 感谢 Pi 维护者提供会话树、分支与上下文压缩。执行网关使用 1.10.0 官方 SDK，见 [Pi 原生进程](studio-agent-java/pi-native/README.md)。 |
| [Jedis](https://github.com/redis/jedis) | 感谢 Redis 团队提供 Java 客户端。平台缓存与网关通知使用独立身份、密钥和命名空间。 |
| [Google ADK Java](https://github.com/google/adk-java) | `studio-agent-java` 通过 Maven 依赖 `com.google.adk:google-adk:1.16.0`（Apache-2.0）接入的并存执行底座（`LlmAgent` / `Runner` / `EventsCompactionConfig` / `BaseTool`），详见 [模块致谢](studio-agent-java/README.md#开源项目与致谢)。 |
| [A2UI (Agent-to-User Interface)](https://github.com/a2ui-project/a2ui) | `studio-web` 与 `studio-mobile` 通过官方 `@a2ui/react` 与 `@a2ui/web_core`（Apache-2.0）实现声明式动态交互卡片渲染与 `userAction` 回传，详见 [A2UI 动态卡片变更记录](docs/changes/2026-12-15-a2ui-dynamic-cards.md)。 |
| [pi-mono](https://github.com/badlogic/pi-mono) 与 [pi-mono-java](https://github.com/MarcelLeon/pi-mono-java) | `studio-agent-java` 旧版 Java Pi 执行器（MIT 参考）借鉴 `pi-agent-core` 多轮循环、Steering 队列、工具钩子及可分支 JSONL 会话树架构。详见 [模块致谢](studio-agent-java/README.md#开源项目与致谢)。 |
| [PyMySQL](https://github.com/PyMySQL/PyMySQL) | 观测服务使用 PyMySQL 1.1.2 连接独立 MySQL 8.0 观测库，感谢项目维护者。详见[分表与回溯](studio-observability/README.md)。 |
| [OpenTelemetry Python](https://github.com/open-telemetry/opentelemetry-python)、[OpenInference](https://github.com/Arize-ai/openinference) 与 [OpenAI Agents SDK](https://github.com/openai/openai-agents-python) | 可观测服务采用 OpenTelemetry 协议和工具，参考智能体追踪约定。详见[模块致谢](studio-observability/README.md)。 |
| [Google ADK](https://github.com/google/adk-python)、[OpenAI Evals](https://github.com/openai/evals)、[Inspect AI](https://github.com/UKGovernmentBEIS/inspect_ai)、[DeepEval](https://github.com/confident-ai/deepeval) 与 [Promptfoo](https://github.com/promptfoo/promptfoo) | 评测模块参考了工具轨迹、评分器、回归集和声明式配置的设计。详见[评测模块致谢](studio-eval-java/README.md)。 |

以上列举直接关联的项目与参考资料。各项目适用自身的许可证和声明，分发时按对应版本保留所需的许可和署名文件。
