# Agent Studio

面向企业与开发者的全栈 **AI Agent 开发、编排、知识检索、工具集成、评测与可观测平台**。

[![Java](https://img.shields.io/badge/Java-17%2B-orange)](pom.xml)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0-6DB33F)](pom.xml)
[![MyBatis-Plus](https://img.shields.io/badge/MyBatis--Plus-3.5-blue)](pom.xml)
[![React](https://img.shields.io/badge/Frontend-React%20%2B%20TypeScript-61DAFB)](studio-web/README.md)
[![Python](https://img.shields.io/badge/Sandbox-Python%20%2B%20gVisor-3776AB)](studio-sandbox/README.md)
[![MCP](https://img.shields.io/badge/Protocol-MCP%20%2F%20A2UI%20%2F%20OTLP-purple)](studio-contracts/README.md)

---

## 项目简介

**Agent Studio** 提供从智能体设计、提示词与 Skills 管理、知识库 RAG、MCP 工具接入、多模型操场调试，到自动化评测、全链路可观测及多端发布（Web 工作台、独立 H5 与对外 API）的一体化工程底座。

项目采用 **契约先行（Contract-First）** 与 **多服务边界隔离** 架构：

- **Java 后端服务集群** 基于 Maven 多模块工程统一构建（Spring Boot 4 + MyBatis-Plus 3.5 + HikariCP），各服务职责清晰、凭据最小化隔离，支持独立打包与容器化部署。
- **跨服务共享契约**（`studio-contracts`）使用 JSON Schema 与同一批正反例同时约束 Java 后端与 TypeScript 前端。
- **按需隔离沙箱**（`studio-sandbox`）采用「默认仅执行时隔离」策略：普通对话无需 Docker，脚本 Skill 与 Python 代码分析在获批的受控沙箱（支持 Linux `runsc` / gVisor）中运行。

---

## 核心能力

- **多底座智能体执行网关（`studio-agent-java`）**：统一承接 **AgentScope Java 2.0.5 Harness**、**Pi Coding Agent SDK 1.10.0** 与 **Google ADK Java 1.16.0** 三套执行底座，支持多智能体协作、会话持久化（MySQL + Redis）、原生上下文压缩与 Netty WebSocket 实时事件推送。
- **统一模型网关与模型操场（`studio-model-gateway` & `studio-platform-java`）**：出站模型调用经认证多路复用网关统一管控，支持固定 DNS 防 SSRF、限流与用量计量；模型操场覆盖对话、视觉、生图/编辑、Embedding、Rerank、TTS/ASR 与异步媒体任务。
- **独立知识库服务（`studio-knowledge-java`）**：无独立业务表、零上游密钥暴露的独立 Spring Boot 知识加工与检索服务；支持 PDF/Office/CSV/图文解析、父子分段、本地词法/向量召回以及可选 Elasticsearch 过滤 kNN + RRF 混合检索，支持工作空间与租户内多 Agent 共享挂载。
- **独立 MCP 网关与 Skills 体系（`studio-mcp`）**：基于官方 Java MCP SDK，提供远程 MCP 发现、HTTP API 工具封装、管理员独立只读策略审批、绑定级消费身份与幂等操作账本；Skills 支持在线辅助创建、静态规范检查、版本固定发布与受控沙箱执行。
- **全链路可观测与自动化评测（`studio-observability` & `studio-eval-java`）**：基于 OpenTelemetry GenAI 语义规范支持 OTLP/HTTP 结构化上报与 100 分片明细存储；内置 12 类代码级/模型级评分器、$\text{pass}@k$ / $\text{pass}^k$ 统计、Skills 规范审计与触发 F1 评测、生产 Trace 回流数据集及人工校准闭环。
- **A2UI 动态交互卡片与多端渠道（`studio-web` & `studio-mobile`）**：内置声明式 A2UI 动态卡片编排与渲染、Web 工作台、独立 H5 体验端及支持 API Key 限流与 SSE 流式输出的对外对话接口。
- **企业级安全与多租户隔离**：覆盖租户 / 工作空间 / 自定义 RBAC 权限管理、敏感凭据加密存储与日志全链路脱敏、服务间最小权限令牌分离及无状态防重放签名校验。

---

## 系统架构

```mermaid
flowchart LR
    subgraph Clients["客户端与消费渠道"]
        WEB["studio-web<br/>React 工作台"]
        H5["studio-mobile<br/>独立 H5 体验端"]
        API["External Clients<br/>API Key / SSE"]
    end

    subgraph Core["核心平台与执行平面"]
        PLATFORM["studio-platform-java<br/>主工作台与控制面 :18100"]
        RUNTIME["studio-agent-java<br/>三底座执行网关 :18108"]
        MGW["studio-model-gateway<br/>统一出站模型网关 :18118"]
        KNOW["studio-knowledge-java<br/>独立知识服务 :18119"]
        MCP["studio-mcp<br/>独立 MCP 网关 :18105"]
        SBX["studio-sandbox<br/>脚本与会话沙箱 :8092"]
    end

    subgraph Quality["观测与评测平面"]
        OBS["studio-observability<br/>可观测服务 :18116"]
        EVAL["studio-eval-java<br/>评测服务 :18117"]
    end

    subgraph Infra["基础设施（按服务隔离）"]
        MYSQL[("MySQL 8.0<br/>分库隔离")]
        REDIS[("Redis<br/>缓存与通知")]
        MINIO[("MinIO / S3<br/>私有对象存储")]
        ES[("Elasticsearch<br/>可选混合检索")]
    end

    WEB & H5 & API --> PLATFORM
    PLATFORM --> RUNTIME
    PLATFORM --> KNOW
    PLATFORM --> MCP
    PLATFORM --> OBS
    PLATFORM --> EVAL
    PLATFORM --> MGW
    RUNTIME --> MGW
    RUNTIME --> MCP
    RUNTIME --> SBX
    PLATFORM --> SBX
    EVAL -.->|"只读签名回溯"| OBS
    PLATFORM --> MYSQL & REDIS & MINIO
    RUNTIME --> MYSQL & REDIS
    KNOW -.->|"可选"| ES
    MCP & OBS & EVAL --> MYSQL
```

---

## 仓库目录结构

以下为 GitHub 仓库实际纳入版本管理的完整顶层结构（本机私密配置 `.local/` 与临时构建/验证产物 `output/` 已在 `.gitignore` 中忽略，不随仓库分发）：

```text
.
├── .dockerignore               Docker 构建上下文白名单
├── .gitignore                  Git 忽略规则（忽略 .local/、output/、构建产物与本地环境文件）
├── .mvn/                       Maven Wrapper 配置与版本锁定
├── mvnw / mvnw.cmd             跨平台 Maven Wrapper 启动脚本（Maven 3.9.11）
├── pom.xml                     Java 多模块父 POM（统一版本、编译与打包规则）
├── README.md                   项目总览与开源说明
├── agent.md                    研发与 AI 协作入口说明
├── deploy-ai-studio.sh         历史部署入口保护脚本（已停用，部署请使用 studio-deploy/）
├── docs/                       架构决策记录（ADR）、变更文档与历史归档
├── spce/                       工程规范体系（Java/前端/Python/数据库/安全/测试/部署）
├── studio-contracts/           跨语言服务契约、JSON Schema、共享正反例与校验测试
├── studio-model-gateway/       统一出站模型网关（认证多路复用 WebSocket、防 SSRF、计量）
├── studio-platform-java/       核心工作台与业务平台服务（Spring Boot 4 + MyBatis-Plus）
├── studio-agent-java/          多底座智能体执行网关（AgentScope / Pi / Google ADK）与扩展
├── studio-knowledge-java/      独立知识库解析、分段、向量化与混合检索服务
├── studio-mcp/                 独立 Java MCP 网关（工具发现、HTTP 封装、审批与审计账本）
├── studio-eval-java/           独立智能体与 Skills 评测服务
├── studio-observability/       独立可观测服务（OTLP/HTTP 接入、100 分片存储与告警）
├── studio-sandbox/             Python 沙箱 Broker 与 gVisor Guest 镜像（按需隔离执行）
├── studio-web/                 React + TypeScript 工作台前端
├── studio-mobile/              独立 H5 智能体验端
└── studio-deploy/              统一后端配置、Docker Compose 编排、本地隔离启动与质量门禁脚本
```

---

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
| `studio-eval-java` | Java 17 · Spring Boot 4 · MyBatis-Plus | `18117` | Agent/Skills 自动化评测、$\text{pass}@k$ / $\text{pass}^k$ 与 Trace 回流 | [README](studio-eval-java/README.md) |
| `studio-sandbox` | Python 3.12 · FastAPI · Docker / gVisor | `8092` | 获批脚本与会话容器隔离执行、受控 HTTPS 出口代理 | [README](studio-sandbox/README.md) |
| `studio-web` | React · TypeScript · Vite | `5180` | Agent Studio Web 工作台 | [README](studio-web/README.md) |
| `studio-mobile` | React · TypeScript · Vite | `5181` | 独立 H5 体验渠道与 A2UI 移动端渲染 | [README](studio-mobile/README.md) |
| `studio-deploy` | Docker Compose · YAML · Python | — | 共享服务配置、容器编排、本地隔离启动与仓库合规检查 | [后端指南](studio-deploy/BACKENDS.md) |

---

## 快速开始

### Windows 和 macOS 本地启动

准备 JDK 17+、Node.js 22.12+、pnpm 10.32.0 和可连接的 MySQL 8。使用仓库自带的 Maven Wrapper。首次配置和新库建表见[从源码启动](studio-deploy/LOCAL_DEV.md)。

| 操作 | macOS | Windows PowerShell |
| --- | --- | --- |
| 已有开发库，生成本地配置 | `./dev init` | `.\dev.cmd init` |
| 全新空库，生成本地配置、密钥和 SQL | `./dev init-new` | `.\dev.cmd init-new` |
| 填好 `.local/dev/application-dev.yml` 后启动平台 | `./dev platform` | `.\dev.cmd platform` |
| 启用 Agent 对话后按配置启动平台和执行网关 | `./dev start` | `.\dev.cmd start` |

在另一个终端执行 `cd studio-web`、`pnpm install --frozen-lockfile`、`pnpm dev`，打开 <http://127.0.0.1:5180/>。默认代理已配置。运行普通工作台无需 Python、Docker 或旧电脑的 `.local` 目录。

## 完整构建与验证

### 环境要求

- **JDK 17+**（推荐 JDK 21 或 23，通过 `JAVA_HOME` 指定）
- **Node.js >= 22.12**（用于 `studio-contracts`、`studio-web`、`studio-mobile` 及可选 Pi SDK 进程）
- **Python 3.12+** 与 [`uv`](https://github.com/astral-sh/uv)（用于 `studio-sandbox` 与 `studio-deploy` 检查脚本）
- **MySQL 8.0**（各业务/观测/评测服务按独立逻辑库隔离部署）
- **可选依赖**：Redis（会话与平台缓存）、MinIO / S3（私有附件与知识库对象存储）、Elasticsearch 8.x（知识库增强混合检索）、Linux + Docker + gVisor `runsc`（生产级沙箱节点）

### 1. 构建与验证 Java 后端

在仓库根目录执行 Maven Wrapper，一次性构建并验证全部 Java 模块：

```sh
./mvnw clean verify
```

也可以按需构建单个服务模块（例如平台服务或知识服务）：

```sh
./mvnw -pl studio-platform-java -am clean verify
./mvnw -pl studio-knowledge-java -am clean verify
./mvnw -pl studio-eval-java -am clean verify
./mvnw -pl studio-observability -am clean verify
./mvnw -pl studio-agent-java -am clean verify
./mvnw -pl studio-mcp -am clean verify
```

### 2. 验证共享契约与仓库门禁

```sh
# 跨语言契约校验
(cd studio-contracts && npm ci --ignore-scripts && npm test)

# 沙箱安全策略单测（无需启动 Docker）
(cd studio-sandbox && uv sync --frozen && uv run --frozen pytest -q)

# 后端包循环依赖、表结构规范、凭据泄漏与仓库合规检查
python3 studio-deploy/check_backend_layout.py
python3 studio-deploy/check_business_storage.py
python3 studio-deploy/check_source_secrets.py
(cd studio-deploy && python3 -B -m unittest discover)
```

### 3. 启动前端与 H5（可选）

- Web 工作台构建与开发指南见 [`studio-web/README.md`](studio-web/README.md)
- 独立 H5 体验端见 [`studio-mobile/README.md`](studio-mobile/README.md)

### 4. 配置、部署与安全模型

- **零密钥入库**：仓库仅包含非敏感默认值（如 [`studio-deploy/application.yaml`](studio-deploy/application.yaml) 与各模块 `src/main/resources/application.yaml`）。所有数据库账号密码、服务间令牌、主密钥和外部模型凭据均在部署时通过环境变量或只读密钥目录（如 `/run/secrets/`）注入。
- **容器编排与运行说明**：完整的单机 Docker Compose 编排、镜像构建、数据库初始化与多服务联调配置请查阅：
  - [后端构建与运行指南（`studio-deploy/BACKENDS.md`）](studio-deploy/BACKENDS.md)
  - [容器编排配置（`studio-deploy/compose.yaml`）](studio-deploy/compose.yaml)
  - [本地隔离预览与部署说明（`studio-deploy/README.md`）](studio-deploy/README.md)

---

## 文档与工程规范

- **研发协作入口**：[`agent.md`](agent.md)
- **架构决策与变更记录**：[`docs/README.md`](docs/README.md)
- **团队开发与安全规范**：[`spce/README.md`](spce/README.md)（涵盖工程结构、Java/前端/Python 规范、数据库设计、防凭据泄漏、防御性编程与测试门禁）
- **核心设计专题**：
  - [执行时隔离协议](studio-contracts/docs/execution-isolation-v1.md) · [整会话隔离说明](docs/changes/2026-12-15-session-sandbox.md)
  - [知识库架构与图文检索](docs/changes/knowledge-enhanced.md) · [独立知识服务内部契约](studio-contracts/docs/knowledge-internal-v1.md)
  - [A2UI 动态交互卡片](docs/changes/2026-12-15-a2ui-dynamic-cards.md)

---

## 开源项目与致谢

Agent Studio 的构建受益于开源社区众多优秀项目、协议与工程实践。感谢以下项目的作者与贡献者；引入或借鉴新的开源项目时，请在同一次变更中补充仓库链接、用途及适用的许可说明。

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
| [Logback](https://github.com/qos-ch/logback) & [SLF4J](https://github.com/qos-ch/slf4j) | EPL-1.0 / LGPL-2.1 · MIT | 请求链路 MDC 关联、分级日志、滚动归档与脱敏输出 |
| [Apache Maven](https://github.com/apache/maven) & [Maven Wrapper](https://github.com/apache/maven-wrapper) | Apache-2.0 | Java 多模块统一构建与工具版本锁定 |
| [gVisor](https://github.com/google/gvisor) | Apache-2.0 | 沙箱节点生产级容器运行时隔离（`runsc`）与网络隔离依据 |

### 智能体底座与协议生态

| 项目 | 许可证 | 在 Agent Studio 中的用途 |
|---|---|---|
| [AgentScope Java](https://github.com/agentscope-ai/agentscope-java) | Apache-2.0 | 智能体核心执行底座、Java 扩展与组件装配（版本与补丁见 [组件清单](studio-agent-java/components.lock.json)） |
| [Google ADK Java](https://github.com/google/adk-java) | Apache-2.0 | 并存执行底座（`com.google.adk:google-adk:1.16.0`，`LlmAgent` / `Runner` / `EventsCompactionConfig` / `BaseTool`） |
| [Pi Coding Agent](https://github.com/earendil-works/pi) | MIT | 会话树、分支与上下文压缩；执行网关使用 1.10.0 官方 SDK（详见 [Pi 原生进程](studio-agent-java/pi-native/README.md)） |
| [pi-mono](https://github.com/badlogic/pi-mono) & [pi-mono-java](https://github.com/MarcelLeon/pi-mono-java) | MIT | 借鉴 `pi-agent-core` 多轮循环、Steering 队列、工具钩子及可分支 JSONL 会话树设计 |
| [Model Context Protocol Java SDK](https://github.com/modelcontextprotocol/java-sdk) | MIT | `studio-mcp` 的 MCP 客户端、服务端传输与工具协议实现 |
| [A2UI (Agent-to-User Interface)](https://github.com/a2ui-project/a2ui) | Apache-2.0 | `studio-web` 与 `studio-mobile` 通过 `@a2ui/react` / `@a2ui/web_core` 实现声明式动态交互卡片渲染与 `userAction` 回传 |
| [JTokkit](https://github.com/knuddelsgmbh/jtokkit) | MIT | 执行服务通过 `com.knuddels:jtokkit:1.1.0` 按成员校验模型文本输入 Token 长度 |

### 知识库、文档解析与检索

| 项目 | 许可证 | 在 Agent Studio 中的用途 |
|---|---|---|
| [Apache PDFBox](https://github.com/apache/pdfbox) | Apache-2.0 | `studio-knowledge-java` 按页提取 PDF 文本并保留页码 |
| [Apache POI](https://github.com/apache/poi) & [Apache Commons CSV](https://github.com/apache/commons-csv) | Apache-2.0 | `studio-knowledge-java` 解析 DOCX / XLSX / PPTX / DOC / CSV 文档 |
| [Elasticsearch](https://github.com/elastic/elasticsearch) | Elastic / Apache-2.0 | 参考官方过滤 kNN 与 RRF 规范，通过 REST Client 提供可选 BM25 与向量检索后端 |
| [Dify](https://github.com/langgenius/dify) | Apache-2.0 (modified) | 参考知识库父子分段、混合召回与图文加工的产品设计（未引入其源码或运行服务） |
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
| [google-java-format](https://github.com/google/google-java-format) & [Ruff](https://github.com/astral-sh/ruff) | Java 代码格式化（AOSP 风格）与 Skills Python 静态检查/格式化 |

> 各第三方项目均适用其各自的许可证与版权声明，分发与二次开发时请按对应版本保留所需的许可与署名文件。
