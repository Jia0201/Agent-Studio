# 模型媒体迁移收尾（2026-11-04）

本批承接普通模型操场的异步图片、视频及大文件链路。Agent 执行仍归官方 AgentScope Service；平台只管理普通模型 Run。没有新增表、依赖、模型厂商或媒体格式。

## 已落地代码与接口

- `ModelAsyncRuns`、`ModelAsyncMediaProvider`：固定模型、参数、凭据和附件版本；提交一次后持久保存任务 ID，再按任务查单。重启只恢复已知任务的 GET，不重新提交未知任务。每页64条启动恢复、默认5秒查单、失败15秒退避、24小时期限；空闲和终态没有任务调度。
- 取消先保存单次派发意图；缺少匹配任务 ID 的取消回执只表示收到响应。超时、断流、未知结果保留真实证据。`POST /api/runs/:id/reconcile` 只能核对原任务，拒绝重新绑定其他任务。
- `ModelMediaFiles`、`ModelMediaSpool`、`ModelAssets`、`ModelGeneratedAssets`：私有文件暂存、分块认证加密、MinIO文件流、Range对象分段读取和仅归档重试。归档失败不重新调用生成接口。下载端点及凭据版本固定，外部结果 URL 不附带厂商认证。
- `ArtifactApi`、`ModelMultipartUpload`、`AccountApi`、`PlatformServer`：单文件 multipart 流式上传及私有流式响应。验证长度、路径、MIME、容器、摘要和用户/空间权限；保留重试 ID 与存储回执丢失后的核对流程。
- 资产默认256MiB、最大可配置1GiB；账户配额默认10GiB。优先读取 `STUDIO_ASSET_MAX_BYTES` / `STUDIO_ASSET_ACCOUNT_MAX_BYTES`，兼容旧同名无前缀配置。模型输入仍限32MiB。
- `Main` 在资产绑定完成后调用恢复逻辑。异步状态保存在现有模型 Run 的 `result_json.async`，不复制官方 Agent 的运行状态机。

## 本次合并发现与修正

第一次统一低堆测试中，受控语音服务器将32MiB测试响应一次性传给 JDK HTTP 写出流，产生额外大数组并在测试线程堆溢出。测试服务现按8KiB写出，保留原有超限内容和断流断言，不提高堆限制。

超限上传用例还复现了提前拒绝请求后客户端连接错误。服务器现在对413显式发送 `Connection: close`，不复用带有未消费上传体的连接。真实HTTP定向复验中，23项全部通过。最终用例同时断言413、关闭连接语义以及对象存储零写入；没有改为期望异常或自动重发。

通用异常分支同步将请求日志状态设为实际500，避免错误响应被记成200。

## 验证与证据

最终同一源码快照、同一次 Maven package：**125项、0失败、0错误、0跳过**，测试堆限制128MiB。候选JAR SHA256为 `2223b9461cb1ea0e224150f17ff99580ad087f4abdf1117569e40264b2687ba4`。

最终统一测试结果见 `studio-deploy/evidence/model-media-complete-20261104/verification-summary.json`。受控回环HTTP、H2及文件对象存储覆盖实际PNG/MP4/WAV、重复提交、取消竞争、超时、断流续读、旧epoch、固定版本、权限隔离、用量缺失/0值、归档恢复，以及96MiB上传/下载/TTS/加密往返。

首次失败与23项定向修复日志均保留。此前113项和分批大文件验证不改写为本次结果。128MiB限制指测试JVM堆，不代表进程RSS；音视频检查为容器检查，未宣称全量编解码验证。空闲查询测试限定于模型调度器，不代表全系统各服务零查询。

复验使用新输出目录，不覆盖冻结记录；磁盘至少预留768MiB供大文件测试：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
MODEL_VERIFY_OUTPUT=$(mktemp -d /tmp/agent-studio-media-verify.XXXXXX)
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 .local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s .local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
 -f .local/verification/model-media-complete-final-20261104/project/pom.xml \
 -Dstudio.build.directory="$MODEL_VERIFY_OUTPUT" \
 '-Dtest=Model*Test,ArtifactApiTest' -DargLine=-Xmx128m package
```

## 当前运行、停用与回退

用户批准的启动已完成：平台运行制品SHA256为 `9a46a1dfaf5a9613320364a77d2b04940e110660f4561e61c9542d57d0f8521b`，MCP为 `d0c95e49204e34017193df866b42cae3b34f4baf85a97fa32e85b39743f533f7`，工作台为 `http://127.0.0.1:5180/`。新平台及官方组件健康检查通过、登录页和验证码可见。这只证明启动，不等于本批业务已完成远程端到端联调。

本次413与日志修正只进入候选制品，未再次替换或重启现有服务。没有启动原 Node/Python 平台，没有操作本机 Chrome，没有调用Live厂商、迁移数据库或推送Git。

停用入口沿用 `python3 studio-deploy/local_stack.py stop --components platform`，只在用户明确要求停用时操作。回退需先停止新提交、处理在途任务并保留未知证据；旧制品不认识新的二进制spool时不能直接接管待归档任务。保留资源版本、对象存储、原制品及私有加密文件，不删表、不重放未知生成请求，不自动启动原平台。

## 剩余边界

- 本批未验证远程MinIO吞吐、Live厂商或网页媒体的视觉交互。
- 新官方补丁的加载和完整链路验收按独立记录核实，不能以平台启动替代。
- 知识服务按要求暂停；脚本Skill执行仍需已批准独立沙箱；可写/团队记忆范围待确认。
- 这不是整个迁移项目完成声明。Skills、MCP与体验应用的实现和合同见 `EXPERIENCE-WORKSPACE-INCREMENT-20261102.md`；历史审查缺口不能直接当作当前源码事实。
