# 后端迁移增量：2026-11-01

## 范围与协作

知识服务产品/接口按用户最新回复暂停。旧平台保持停止。本批后端和独立 H5 由迁移组负责，`studio-web` 交由 UI 会话修改；接口变化已同步，不改其页面源码。没有推送 Git、执行旧部署脚本或生产迁移。

## 实现

|模块|源码|实际能力与边界|
|---|---|---|
|网页发布与外部消费|PublishedChannelsApi、ExternalAgentApi、AgentPublications|网页 deployment runs；外部 API Key 限空间/应用/会话；幂等、终态及游标重连。SSE 输出官方消息完成快照，不是逐 token delta；并发限制目前是单实例。|
|测试工作区|AgentTestingApi|测试集版本、候选/基线固定配置、真实官方派发和事件断言。有限线程/队列，GET短缓存，没有启动扫描；已领取而结果未知不重投。|
|图标|AgentIconsApi、LegacyDefinitions、ExecutionResources|私有上传、规范化PNG、历史对象不覆盖；表单及 canonical 配置引用均校验作用域。|
|Skills|SkillPackagesApi、RuntimeResourcesApi|MinIO归档、文件/路径/哈希校验、资源版本与指令更新。没有获批独立沙箱，策略列表明确未配置，脚本执行仍被拒绝。|
|模型附件|ModelAssets、ArtifactApi、ModelApi、ModelConversations|PNG/JPEG上传/列表/读取/范围下载/缩略图/软删除；实际三协议图片请求，固定历史资产版本；网络I/O不占数据库事务。WebP、音视频和其他生成操作仍未实现。|
|接线|Main、AccountApi、PlatformServer|上述路由实际注册，测试线程在服务关闭时释放。模型图片16MiB/用户空间256MiB，软删除保留历史对象及配额。|
|合同|studio-contracts 新schema/fixtures/test|Skill包、测试集/批次，同一批JSON正反例供Java和Node；JSON Schema与Zod跨字段业务校验明确分层。|

平台独占写配置、资源、版本、派发回执和官方会话映射。官方 Service 独占写 Run/事件/检查点；本批没有第二套运行状态机，也没有新增DDL。MinIO保存私有字节，MySQL存引用/指纹；旧库不动。

## 已执行验证

- Java平台：23个测试类、123项，0失败/错误/跳过。`target/backend-migration-test.log`及Surefire XML。
- Java合同：5项通过，`../studio-contracts/target/backend-contract-test.log`。
- Node合同：44项通过，同一批正反例；报告副本见`../studio-deploy/evidence/backend-increment-20261101/`。
- 平台package成功：`target/backend-migration-package.log`。本地18100已切换到不可变JAR，健康200；该健康结果不代表业务链通过。
- 受控HTTP测试包括真实服务路由、图片三协议请求体、删除后的历史图片、API Key隔离、SSE重连与未知不重投、测试批次固定版本和工具实际事件断言。
- 共享远程基础设施联调单独保留报告：首次配置注册超过官方响应写入时限，创建会话返回502；没有提交模型turn。不得将此失败覆盖成通过。后续固定版本独立尝试创建会话成功（53.3秒），消息提交409 `DELIVERY_RESULT_UNKNOWN`；仅GET核对官方与数据面事件均200但0事件，未重发。两次尝试都不计端到端通过，见`remote-probes.json`与`unknown-readback.json`。
- 私有测试登录状态已过期，只读工作台盘点首请求401后停止；没有伪造登录。此次新增头像/附件/Skills的远程MinIO写入仍未验收。
- UI会话报告IAB空白页可控制，但导航5180超时；本批无内置浏览器视觉验收和页面截图。不操作用户Chrome。

## 复现

在`/Users/ahs/project/Agents/AI-Studio/project`执行；Maven工具和配置只指向已安装的本地锁定工具链。

```sh
cd studio-contracts
npm ci --ignore-scripts
npm test
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 ../.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s ../.local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository install
cd ../studio-platform-java
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 ../.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s ../.local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository package
cd ..
python3 studio-deploy/local_stack.py status --components platform,mobile
# 仅对应组件已停止时启动；不得对正在工作的共享服务重复启动
python3 studio-deploy/local_stack.py start --components platform,mobile
```

受控执行探针 `python3 studio-deploy/probe_platform_execution.py --existing-version` 会创建独立测试会话并调用受控模型/MCP，不是只读；不要对结果未知的原运行重新派发。它不会调用Live厂商。只读页面探针需有效的私有测试会话：`node studio-deploy/http-readonly-regression.mjs`；401即停。

## 未完成及停用

多成员动态委派、官方记忆、脚本沙箱执行、WebP/音视频及媒体生成、完整MCP管理页面接口、旧数据导入仍未全部迁移；已有会话下一轮自动采用新发布版尚未实现。不得宣称整个迁移已完成。知识服务暂停，不作为自选产品实施。

需继续定位远程官方链路延迟及未知会话配置恢复，完成真实登录后的新接口与MinIO联调，再做内置浏览器验收。没有Live厂商、Docker或公网部署结果。

停用本批：等待在途运行结束后执行 `python3 studio-deploy/local_stack.py stop --components platform,mobile`。保留所有表、资源、发布版本及证据；不自动启动旧平台，不将Java检查点交给Python恢复。不可变旧JAR保留在私有launch-artifacts，切包回退前应先核对版本兼容和在途状态。

## 本批运行环境证据

平台不可变JAR SHA-256：`00dd79d0b6d351443e2554e2204ea9046e02314f345a99060c62cc456a0eb4b4`。18100、5180、5181直接HTTP均200；5180由UI会话管理，旧launcher PID记录显示stopped不代表实际端口停止，已用HTTP实测核对。

官方CP日志记录固定配置创建耗时约70秒，响应写入`i/o timeout`，其源码`server.go`配置WriteTimeout30秒；DP同期有PG连接获取/读超时。一次独立只读PG探针连接3660ms、SELECT 1为1519ms，另一查询243ms，观测14个idle与1个idle-in-transaction；这是一次采样，不足以判断服务器负载或网络根因。未扩大连接池、未终止数据库会话、未改远程数据库配置。

第二次测试会话`681c4486-9558-32db-a11d-0da56ce59c9e`的提交结果未知；只读事件读取约14.5秒、完整证据读取约24.4秒且均0事件。不能当成运行失败已确认，也不能自动重放。当前保留原会话和失败证据，远程链路问题未解决。
