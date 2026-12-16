# 本地执行扩展验证

`model-evidence-build-20261101.json` 记录构建产物指纹和实际 JUnit 结果。它仅证明源码编译、单测和官方数据面打包；真实 Service 往返、网页验收、Live 厂商与公网部署是独立验收项。

在 `project/` 下使用本次已缓存工具链复现：

```sh
export JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home
.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
  -s .local/toolchains/mcp-java/settings.xml \
  -Dmaven.repo.local="$PWD/.local/toolchains/mcp-java/repository" \
  -f studio-agent-java/pom.xml package

.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
  -s .local/toolchains/mcp-java/settings.xml \
  -Dmaven.repo.local="$PWD/.local/toolchains/mcp-java/repository" \
  -f .local/upstream/agentscope-java-v2.0.4/pom.xml \
  -pl agentscope-service/service-dataplane -am \
  -Dtest=SessionEventMapperTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dspotless.skip=true package
```

官方源码必须是 `components.lock.json` 指定提交并已依次应用 `patches/` 的全部已锁定补丁；首次使用无缓存环境需允许 Maven 下载锁定依赖，不要把离线依赖缺失误报为代码通过。上述命令没有启动旧平台、修改业务数据库或调用模型厂商。

增量验证覆盖：模型配置指纹和固定凭据接口、参数零值、DNS 固定、私网拒绝、禁重定向、调用超时；官方 ReAct 输出流中的单次请求/响应观测、末尾片段、跨片段脱敏、失败/取消不重试；真实 reply ID 与提供的 Run 关联在官方持久化映射中的保留。请求证据是 SDK 规范化输入，不宣称原始 HTTP 报文或模型没有返回的推理内容。

构建不能覆盖在途服务加载的 JAR。启动脚本应将带指纹产物复制到独立路径，然后在上一轮运行已终态时切换进程。历史事件保留，新增观测不会倒填到旧运行。

固定团队定向回归和官方数据面打包（不会重启服务）：

```sh
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
  -s .local/toolchains/mcp-java/settings.xml \
  -Dmaven.repo.local="$PWD/.local/toolchains/mcp-java/repository" \
  -f .local/upstream/agentscope-java-v2.0.4/pom.xml \
  -pl agentscope-service/service-dataplane -am \
  -Dtest=ManagedTeamAssemblerTest,FixedSubagentsTest,SessionEventMapperTest,AgentSpawnToolForceSyncTest,AgentSpawnToolPermissionTest,AgentSpawnToolCancelEndEventTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dspotless.skip=true package
```

`0005` 已验证可在锁定上游提交依次应用 `0001—0004` 后重放，逐文件比对与实际测试源码相同。该补丁不引入新平台 Run 表或执行状态机。默认关闭多成员能力开关；旧共享数据面未切换时不能打开。
