# 评测配置、Spring 事务与统一构建

## 背景

平台代理把评测服务锁定在单一地址，连接池参数、启动文件、提示词和部署默认值分别维护。根工程遗漏了评测模块。真实机评还需要网关执行模型，只检查评测库的就绪状态无法证明整条链路可用。

## 改动

- 通过[共享 YAML](../../studio-deploy/application.yaml) 管理服务端与调用方都需要的端口和请求上限。平台和评测的 Spring Boot 配置分别导入它。移除评测三套环境默认文件，以及平台和网关中重复的配置。保留旧预览私密输入，既有私密文件不用迁移。
- [平台](../../studio-platform-java/src/main/resources/application.yaml) 管理种子与机评提示词、执行预算和转发策略。平台端只向受信评测源站发送服务授权。支持 HTTPS 跨机部署。外部覆盖提示词后重启平台，模型仍由空间授权和已发布版本决定。
- [评测](../../studio-eval-java/src/main/resources/application.yaml) 用 Spring Binder 绑定参数，统一服务、离线迁移和显式初始化的配置读取。评测继续使用独立数据源。MyBatis-Plus 负责实体、查询及分页，MyBatis-Spring 的 SqlSessionTemplate 与 Spring 事务管理器共用同一个数据源。异常时先回滚再读幂等回执。租户范围和公共异常分别移到 context、error 包。
- [执行网关](../../studio-agent-java/src/main/resources/runtime/application.yaml) 单独加载 Spring Config Data，保留原有运行入口和官方 SPI。预览中平台集成地址、网关监听和探测使用同一端口。平台和网关的模式、路由不一致时提前拒绝启动。
- [根 Maven 工程](../../pom.xml) 默认包含评测，复用 studio-contracts 模块。镜像构建同步纳入依赖。三服务的[编排与凭据说明](../../studio-deploy/README.md#评测链路的容器配置) 区分本机回环和跨机器 TLS 入口。

## 离线检查

在仓库根目录执行。检查范围限于编译、打包、配置、进程内 H2 事务、机评证据与部署脚本。未执行启动 HTTP 监听器的测试。

```sh
./mvnw -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=EvalProductionConfigTest,EvalYamlConfigurationTest,EvaluationConfigurationTest,PlatformEvaluationPropertiesTest,DatabaseConfigurationTest,GatewayConfigurationTest,EvalTypedValuesTest,EvalMigrationTest,ExperimentEngineTest \
  package
python3 -B studio-deploy/check_backend_layout.py --module studio-contracts --module studio-eval-java
(cd studio-deploy && python3 -B -m unittest test_backend_profiles test_preview_environment test_preview_runtime test_repository_layout test_local_stack test_source_secrets)
python3 -B studio-deploy/check_source_secrets.py
```

本次从独立输出目录完成默认 Maven 模块打包。43 项 Java 测试、70 项部署脚本测试通过。评测与合同模块包依赖检查通过。平台 resources、execution、applications 和网关 runtime.support、model 仍有循环依赖。Compose 只做静态结构检查。未启动服务、浏览器或 Docker，未连接真实数据库或模型，未更新现有运行实例。

## 回退

配置变更可撤回外部覆盖并重启对应服务。回退版本时配套恢复先前的平台、评测和网关制品及相应启动配置。恢复旧代理版本前确认服务回到它原先支持的本机地址。无需修改数据库或清理评测数据。
