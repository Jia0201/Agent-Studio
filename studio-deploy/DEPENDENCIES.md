# 按用途准备依赖

从包含 `pom.xml`、`dev` 和 `dev.cmd` 的仓库根目录开始。新电脑建议使用 **JDK 21、Node.js 24.18.0、pnpm 10.32.0**，再准备可连接的 **MySQL 8**。这套 Node.js 版本也能运行可选的 Pi。首次构建需要访问依赖仓库，离线构建需提前准备对应版本的缓存。

## Windows 和 macOS 本地开发

| 要运行的功能 | 需要准备什么 |
|---|---|
| 登录工作台 | 设置 `JAVA_HOME` 指向 JDK 17 或以上。平台需要 MySQL 主库和两个事件分库。macOS 执行 `./dev platform`，Windows PowerShell 执行 `.\dev.cmd platform`。在 `studio-web` 单独安装依赖并执行 `pnpm dev`。首次配置和建库见[本地启动](LOCAL_DEV.md)。 |
| 知识库 | 新配置默认启动 Java 知识服务，无需独立数据库或 Redis。上传文档要配置 S3 兼容对象存储和独立私有桶。模型加工按需提供模型，使用 ES 检索和召回历史时需要 Elasticsearch。见[知识库配置](LOCAL_DEV.md#知识库配置)。 |
| Agent 对话 | 增加独立 MySQL 运行库、Redis 和模型访问凭据。启用 `runtime.enabled`，将启动命令中的 `platform` 换成 `start`。本地启动器默认启用 AgentScope 和 Google ADK。普通对话无需 Python、Go、Docker 或手工安装上游补丁。 |
| Pi | [运行环境](../studio-agent-java/pi-native/package.json)要求 Node.js `>=24.18.0 <25`。安装下表中的 Pi 依赖并设置 `runtime.pi: true`。 |
| 独立 H5 | 在 `studio-mobile` 单独安装依赖并执行 `pnpm dev`。两个前端都通过 `file:../studio-contracts` 引用契约，请保留同级目录。 |

工作台的 [React Router 8.5.4](../studio-web/pnpm-lock.yaml) 要求 Node.js ≥22.22.0。两个前端的 Vitest 5.0.3 支持 22.12 起的 22.x、24.x 和 26 及以上版本。选用 Node.js 22 时，工作台至少用 22.22.0，H5 和契约至少用 22.12。

## 构建和测试

各行命令在对应目录运行。安装前端构建工具时保留开发依赖。两份 pnpm 锁文件保留版本和完整性校验值，下载源遵循本机配置。若旧电脑配置的 npm 镜像已停用，先用 `pnpm config get registry` 核对来源，可在安装命令后加 `--registry=https://registry.npmjs.org` 单次使用官方源。

| 目录 | 版本依据 | 安装与验证 |
|---|---|---|
| 仓库根目录 | [Wrapper 3.3.4](../.mvn/wrapper/maven-wrapper.properties) 下载并校验 Maven 3.9.11。[父 POM](../pom.xml) 要求 Maven ≥3.9.11 且 <4，编译目标 Java 17。 | macOS 用 `./mvnw verify`，Windows 用 `.\mvnw.cmd verify`，无需全局 Maven。已运行预览服务时按[隔离验证](BACKENDS.md#隔离验证)选择独立输出目录。 |
| `studio-web`、`studio-mobile` | pnpm 10.32.0，分别使用 [Web 锁文件](../studio-web/pnpm-lock.yaml)和 [H5 锁文件](../studio-mobile/pnpm-lock.yaml)，格式 9.0。React 19.2.8、Vite 8.3.7、TypeScript 5.9.3。A2UI 所需的 Zod 3.25.76 由两端 pnpm 复用[同一补丁](../studio-contracts/patches/zod@3.25.76.patch)。 | 分别执行 `pnpm install --frozen-lockfile`、`pnpm test`、`pnpm build`。Web 的 [Playwright 1.63.0 端到端测试](../studio-web/playwright.config.ts)另需 Chrome。 |
| `studio-contracts` | [npm 锁文件](../studio-contracts/package-lock.json)格式 3，运行依赖 Zod 4.6.7，测试依赖 Ajv 8.18.0。 | 单独验证契约时执行 `npm ci --ignore-scripts` 和 `npm test`。 |
| `studio-agent-java/pi-native` | [npm 锁文件](../studio-agent-java/pi-native/package-lock.json)格式 3，`pi-ai` 和 `pi-coding-agent` 均为 1.12.0。 | `npm ci --ignore-scripts`，需要验证时执行 `npm test`。 |
| `studio-sandbox` | [pyproject.toml](../studio-sandbox/pyproject.toml) 要求 Python 3.12.x，[uv.lock](../studio-sandbox/uv.lock) 锁定 FastAPI 0.170.3、HTTPX 0.28.1、Pydantic 2.11.9、Uvicorn 0.37.0 等。 | `uv sync --frozen` 和 `uv run --frozen pytest -q`。生产镜像用 `--no-dev` 排除 pytest 等测试工具。 |

父 POM 和各模块 POM 共同管理 Java 依赖，仓库没有 Maven 全量传递依赖锁。主要版本包括 Spring Boot 4.0.11、MyBatis-Plus 3.5.12、MySQL Connector/J 9.3.0、AgentScope 2.0.5 和 [Google ADK 1.16.0](../studio-agent-java/pom.xml)。JUnit 6.0.2 和 H2 2.3.232 用于测试。

## 生产部署和分发

- **服务与数据。** [Compose](compose.yaml) 定义平台、评测、知识服务和执行网关。MySQL、Redis、模型服务须另备。评测、观测和生产 MCP 各用独立库。文件存储按功能准备 MinIO 私有桶，知识检索可接 Elasticsearch。账号、初始化和连接要求见[后端部署](BACKENDS.md)。[H5 生产入口](../studio-mobile/README.md) 还要用 Node.js 执行 `pnpm start`，按体验策略返回 CSP。
- **Java 镜像。** 从仓库根目录使用支持 BuildKit 的 Docker 构建。主要 Java 服务使用 Maven 3.9.11 和 Temurin 21 编译，运行镜像为 `eclipse-temurin:21.0.9_10-jre-jammy`。[平台镜像](../studio-platform-java/Dockerfile) 另含 Ruff 0.14.3。[网关镜像](../studio-agent-java/Dockerfile) 的 `runtime` 目标包含 Node.js 24.18.0 和 Pi SDK，默认执行网关分发时核对 [Maven Central 构件摘要](../studio-agent-java/distribution/java.tsv)。旧版 Service 使用 [AgentScope 锁定提交](../studio-agent-java/components.lock.json)和本地补丁，两种构建需要隔离 Maven 缓存。直接发布网关时需同时交付主 JAR 和完整 `runtime-libs/`，启用 Pi 时另带[运行脚本与依赖](../studio-agent-java/pi-native/README.md)。
- **可选的完整 AgentScope Service。** 控制面另需 PostgreSQL。构建 `control` 目标使用 Go 1.26.10 编译上游 `aistiod`，以 `-mod=readonly` 使用上游模块定义。控制台用 Node.js 24.18.0 和上游 npm 锁文件构建。
- **可选的隔离节点。** 生产需要专用 Linux、Docker、runsc 和获批镜像摘要，见[节点运维](../studio-sandbox/OPERATIONS.md)。[节点镜像](../studio-sandbox/Dockerfile) 使用 Python 3.12.14、uv 0.12.10 和 Docker CLI 27.5.1。整会话隔离另构建 `session-probe` Maven 配置中的会话工作进程。
- **沙箱程序镜像。** 使用 Go 1.26.10 和 Docker BuildKit 构建 `linux/amd64` [执行镜像](../studio-sandbox/guest-launcher/IMAGES.md)。[Python 哈希锁](../studio-sandbox/guest-launcher/requirements.lock)、[Node.js 锁](../studio-sandbox/guest-launcher/package-lock.json)独立于节点服务锁文件。[Java 启动器 POM](../studio-sandbox/guest-launcher/pom.xml)固定直接依赖，按实际 JAR、配套 POM 及摘要复核。

[发布检查](RELEASE.md)提供无历史源码导出、跨模块依赖核对和 Java 许可打包命令。分发前按实际交付的 JAR、前端资源、Pi 运行目录和镜像核对传递依赖、基础镜像摘要及随附声明。各组件许可与署名见[第三方组件与致谢](../THIRD_PARTY_NOTICES.md)。
