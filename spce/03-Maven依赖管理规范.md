# 03 Maven依赖管理规范

## 1. 构建工具与父 POM 管理

- 全仓库统一使用根目录 `./mvnw`（Maven Wrapper），由 [父 POM](../pom.xml) 的 `maven-enforcer-plugin` 校验 Java 与 Maven 版本，禁止依赖开发者本机全局 `mvn` 版本差异。
- 公共依赖版本、Spring Boot BOM、MyBatis-Plus、HikariCP 与插件版本统一在父 POM 的 `<dependencyManagement>` 和 `<pluginManagement>` 管理；子模块只声明自身直接使用的依赖和打包入口，避免在子模块重复写死版本号。
- 禁止使用 `LATEST`、`RELEASE`、范围版本或本机绝对路径（`<systemPath>`）。

## 2. 依赖卫生与版本冲突治理

- 每个模块只引入直接依赖，测试专用库（JUnit、H2 等）严格限定 `<scope>test</scope>`。
- 统一日志绑定为 **SLF4J + Logback**：引入第三方或内部公共模块时，必须用 `<exclusions>` 排除 `slf4j-nop`、`slf4j-simple`、`slf4j-reload4j` 及冲突的 `commons-logging`，避免多绑定告警或日志丢失。
- 子模块因第三方 SDK 二进制兼容确需覆盖父 BOM 版本（如 `studio-agent-java` 兼容 `google-adk` / `docker-java` 所需 Jersey、OpenTelemetry 版本）时，必须在子模块 `<dependencyManagement>` 顶部注释说明原因、受影响依赖及兼容测试结果。

## 3. 打包规范与双产物兼容

- 独立运行的 Spring Boot 服务模块（如 `studio-platform-java`、`studio-eval-java`、`studio-mcp`、`studio-observability`）配置 `spring-boot-maven-plugin` 执行 `repackage`，并显式声明 `<studio.mainClass>`。
- 同时作为 SPI 扩展或 Maven 库被其他模块/镜像引用的模块（如 `studio-agent-java` 供 `dataplane` `-Dloader.path` 与 `studio-sandbox` 引用），主产物保持 **thin JAR**，通过 `<classifier>exec</classifier>` 同步产出 Spring Boot 可执行包，避免 fat JAR 破坏类加载。

## 4. 离线与隔离构建

- 共享预览服务正在使用运行产物时，严禁直接覆盖正在运行的制品，按[隔离构建](../studio-deploy/BACKENDS.md#隔离验证)执行验证。
- 离线环境构建统一指定受控本地仓库路径与 `-o`，禁止在未核对来源的情况下向 `pom.xml` 添加非官方镜像源。

## 5. 示例与验收

**示例**　独立构建并验证平台及其上游依赖模块：

```sh
./mvnw -pl studio-platform-java -am clean verify
./mvnw -pl studio-platform-java dependency:tree -Dincludes=org.slf4j,ch.qos.logback
```

**验收**　确认各模块独立产物完整（可执行 JAR 或 thin JAR + `exec` JAR）、SLF4J 仅存在单一 Logback 绑定，并记录实际执行的测试数与结果。

[返回规范目录](README.md)
