# 2026-12-30 执行底座与内置助手开源专项复核

## 交付范围

本次覆盖默认执行网关、Pi 原生进程和内置创建助手。保留现有 WebSocket 提交协议、模型网关、主子智能体的模型分工和会话存储。未改变长期记忆、公开授权和运行数据库。全仓发布仍按[总检查记录](2026-12-29-open-source-readiness.md)复核最终版本。

| 问题 | 改动及复核方式 |
|---|---|
| 同版本 AgentScope 出现两种实现 | [Dockerfile](../../studio-agent-java/Dockerfile) 将默认 runtime 与旧版 Service 的构建阶段和缓存分离。默认路径只使用 Maven 发布构件，分发时校验第三方 JAR 完整集合与 SHA-256。旧版沿用 18 个补丁。 |
| Git 自动换行导致补丁摘要改变 | [模块属性](../../studio-agent-java/.gitattributes) 固定补丁、Shell 脚本和分发清单的换行。隔离仓库设置 core.autocrlf=true 并重新检出后，18 个补丁、2 个脚本及 27 份许可材料均符合要求。 |
| Pi 依赖不完整仍显示可用 | Node 版本检查和 SDK 导入完成后才接受 ready。目录只读本机握手状态，未就绪显示 degraded。已认证的建会话请求复用握手，保留超时和有界补位。可选 Pi 未配置时仍不可用。 |
| 测试跳过未被发现 | [专项命令](../../studio-agent-java/tests/check_pi_native.py) 在临时目录安装 Pi，检查本次 Surefire 报告及三底座参数化用例，缺失、失败和跳过均返回失败。默认 execution 使用网关存储，仅旧 off 模式使用独立 Pi 分支库。 |
| 首页缺少 Skill 引用影响其他助手 | [BuilderProposal](../../studio-platform-java/src/main/java/io/agentstudio/platform/applications/BuilderProposal.java) 在请求提示词时编译。缺包时预热和后续调用均能收到 503 BUILDER_SKILLS_UNAVAILABLE，Skill 与卡片提示词仍可编译。 |
| 历史中存在开发机路径 | 使用[源码导出命令](../../studio-agent-java/distribution/README.md#无历史源码包)只打包复核过的 Git 树。原仓库保留私有历史，禁止直接推送到公开仓库。 |
| 二进制材料不完整 | 按[分发清单](../../studio-agent-java/distribution/README.md)生成 notices，保留原包内声明。缺失、替换或多余的第三方 JAR 均阻止分发。 |

## 验证

在独立源码副本用 JDK 23 编译 Java 17 目标，Node.js 24.18.0 运行 Pi 1.10.0。模型、HTTP 工具及存储使用受控夹具。两条构建路径分别按 Maven reactor 和 Dockerfile 中三步 Maven 命令执行，核对了 246 个第三方运行 JAR。官方 AgentScope harness、core 和 OpenAI 扩展的字节与 Maven Central 一致。包含 Pi 的分发材料核对了 121 个 npm 包及 Node.js 许可。

```sh
python3 studio-agent-java/tests/check_pi_native.py
npm --prefix studio-agent-java/pi-native test
python3 studio-agent-java/tests/test_distribution.py
./mvnw -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false \
  '-Dtest=BuilderSkillCatalogTest,BuilderPromptTest,AgentBuilderTest,BuilderIsolatedRuntimeTest#startupPreloadsThreeBuildersAndFirstCardOnlyOpensChat' test
```

上述测试依次为 17、10、5 和 13 项，均无失败、无跳过。未运行 Docker 引擎、Windows 实机、真实模型或共享服务。未审核基础镜像和其他服务的完整分发条件。

## 回退

恢复匹配版本的网关、Pi SDK、平台与分发清单。旧版 Service 保留专用构建缓存。回退不需要变更数据库或 Git 历史。重新核对三底座注册、Pi 握手和首页助手预热情况。
