# AgentScope Java 2.0.5 升级记录

本次只更新项目与构建产物。共享预览沿用原来的启动文件，未切换服务、迁移数据库或更改沙箱策略。

## 版本与会话

- [组件锁文件](../../studio-agent-java/components.lock.json) 固定 [AgentScope Java v2.0.5](https://github.com/agentscope-ai/agentscope-java/releases/tag/v2.0.5) 的提交 `5df96ea7262e9d2e50953cdb1ac01061ff6e6002`。原有八个补丁的顺序与 SHA-256 保持不变。项目 Maven 依赖、镜像构建路径、本地启动器及运行网关同步更新。Pi 和 Google ADK 版本不变。
- 新版平台为新建会话写入 `agentscope-service-java-2.0.5`。工作台、发布渠道和移动体验仍识别 `agentscope-service-java-2.0.4`。运行记录的 `engine` 和事件的 `sourceId` 从原会话关联读取。未改写历史数据，也未提供两套 AgentScope 服务并行分流。
- 运行网关的 `GET /api/v1/runtimes` 返回网关声明的引擎版本。核对实际执行服务时还应检查数据面加载的 JAR。前端回退数据不作为部署凭证。

## 从源码构建

在 `project/` 下使用 Maven Wrapper、JDK 23 和 Go 1.26.10。本轮平台回归使用项目工具目录下的 Ruff。首次准备上游源码时使用空目录。已有同名目录时先核实提交和补丁，避免重复应用。

```sh
U="$PWD/.local/upstream/agentscope-java-v2.0.5"
if [ ! -e "$U" ]; then
  python3 studio-agent-java/docker/checkout.py studio-agent-java/components.lock.json "$U"
fi
./mvnw -B -ntp -f "$U/pom.xml" -am \
  -pl agentscope-service/service-gateway,agentscope-service/service-dataplane,agentscope-service/service-scheduler,agentscope-extensions/agentscope-extensions-model/agentscope-extensions-model-openai \
  '-DspotlessFiles=^(?!.*(agentscope-harness|service-dataplane)/).*' \
  -Dgpg.skip=true -Dmaven.javadoc.skip=true \
  -Dtest=FixedSubagentsTest,FixedSkillResourcesTest,FixedDefinitionSkillRepositoryTest,FixedMemoryMountsTest,ManagedTeamAssemblerTest,SessionTurnRunnerEvidenceTest,SkillResolvePayloadTest,SessionEventMapperTest,EnvironmentSpecFactoryE2bTest \
  -Dsurefire.failIfNoSpecifiedTests=false install
(
  cd "$U/agentscope-service/aistio" || exit 1
  export CGO_ENABLED=0
  go test -mod=readonly -count=1 -run '^TestStudioWake' ./internal/product &&
  go build -mod=readonly -trimpath -ldflags="-s -w" -o aistiod ./cmd/aistiod
)
BUILD_ROOT="$(mktemp -d)"
./mvnw -B -ntp -Dstudio.build.directory="$BUILD_ROOT" \
  -Dstudio.test.ruff="$PWD/.local/toolchains/skill-checks/bin/ruff" \
  -pl studio-agent-java,studio-platform-java -am verify
python3 -B -m unittest discover -s studio-deploy
```

两次 Maven 构建使用同一个本地依赖仓库。上游 Spotless 会拒绝已有补丁中的排版和通配符导入，因此本地和镜像构建仅将两个打过补丁的 Java 模块 `agentscope-harness`、`service-dataplane` 排除在格式检查之外。两者仍参加编译和上面的定向测试。

隔离构建在 `$BUILD_ROOT` 下按模块分目录。常规本地启动器从各模块的 `target/` 读取平台、插件和 OpenAI 扩展，从 `$U/agentscope-service` 读取控制面可执行文件和三个服务 JAR。切换前应统一准备对应版本，独立运行网关还需要同批的 `runtime-libs/`。仅生成隔离制品不会重启服务。

## 本轮验证

本机交付目录为 `.local/verification/agentscope-2.0.5/`，包含官方四组件、Studio 平台与运行网关、插件、扩展、合同、运行依赖及工作台构建。控制面二进制面向本机构建。执行 `(cd .local/verification/agentscope-2.0.5 && shasum -a 256 -c SHA256SUMS)` 已核验 266 个文件。原模块 `target/` 和共享预览的 `launch-artifacts/` 均未替换。

- 上游 27 个 Maven 模块构建成功，定向测试 41 项通过。控制面 2 项测试通过并生成 `aistiod`。数据面的 Spring Boot 类加载器能实例化 Studio 模型提供方、官方 OpenAI 提供方和观测中间件，实际加载的核心为 `agentscope-core-2.0.5.jar`。
- Studio 合同 12 项、Agent 18 项、平台 386 项、部署脚本 10 项通过。未提供独立 MySQL 登录测试配置，`MysqlLoginRoutineTest` 跳过 1 项。包依赖检查在合同和 Agent 模块通过。平台的 `DatabaseConfiguration` 引用 `DirectMysqlSocketFactory`，`PlatformMigration` 又引用 `DatabaseConfiguration`，因此平台包依赖检查未通过。本次未改动这三个类。
- 工作台的运行时选择、移动体验和提交交互测试共 24 项通过。应用和 Node 两套 TypeScript 检查及 Vite 生产构建通过。隔离端口启动打包的独立网关，版本接口返回 HTTP 200，AgentScope 为 2.0.5，Pi 为 0.1.0，Google ADK 为 1.16.0。验证后关闭该临时进程。
- 未构建 Docker 镜像，未在共享预览中发起真实模型对话或浏览器验收，未验证历史会话在新服务上续跑。

## 回退

本次没有切换共享预览，现有服务无需回退。若后续切换，先核对在途任务和存储备份，保留新旧制品。出现不兼容时停止新请求，按同一批次恢复原 2.0.4 的平台、运行网关、控制面、服务、扩展和前端。原上游提交为 `0b6743b263ba8e39eb417e35048026f1e0196548`。单独处理已在新版创建的会话，保留原引擎标识，避免自动重放结果未知的请求。
