# 模型能力合并验收：2026-11-02

本批把旧模型操场的 embedding、rerank、TTS、ASR 接入 Java 现有 `/api/runs`、固定快照、尝试、SSE 与私有资产接口。它们不是原生 Agent 运行；原生 Agent 仍由官方 AgentScope Service 执行。本批没有启动原平台、替换共享服务、访问 Live 厂商或增加数据库表。

## 完成范围

- `ModelStructuredProvider`：真实 OpenAI 向量请求、Cohere 重排序请求、响应校验与固定输入对应；缺失用量保留未知，零值不丢失。
- `ModelSpeechProvider`、`ModelConversations`：语音生成及单音频转写、固定凭据/参数/附件、实际结果和事件；断流或结果未知不自动重投。
- `ModelAssets`、`ModelGeneratedAssets`、`ArtifactApi`：私有音频上传、固定引用、受控下载与 Range、加密生成回执和仅归档重试。音频不能作为图片输入。当前最大 32 MiB，实际仍受配置上限和用户配额约束；不等于旧工程 256 MiB 媒体能力已全部承接。
- 生成结果已经持久化、但最终状态写入失败时，根据真实回执和资产状态修复，保留用量；不能重新调用模型。
- 文件校验、配额明确拒绝或旧 attempt 被隔离时清理未发布 spool。数据库提交回执丢失时保留文件供证据恢复，不盲目删除。注入“数据库已 commit 但客户端收到异常”的测试确认此边界。
- `ModelUsage`：使用实际操作类型，音视频秒数按十进制累计，缺失、0、小数与整数 token 分开处理。
- `ModelAsyncMediaProvider`：OpenAI 视频和 DashScope 异步图片/视频的提交、查单、取消协议适配已通过受控测试。**尚未接入运行任务持久化、定点查单、恢复及视频归档，不是视频完整功能交付。**

## 验证

最终同一源码快照、同一次 Maven package：**91 项，0 失败、0 错误、0 跳过**。覆盖真实 loopback HTTP、multipart、SSE、私有音频下载、H2 故障注入、明确的内存对象存储、并发 attempt/epoch、幂等、取消、未知及归档恢复。不是远程数据库/MinIO/正式官方 Service 的本批端到端联调。

证据：`studio-deploy/evidence/model-operations-20261102/verification-summary.json`、`package-01.log`、`surefire-reports/`、`source-sha256.json`。

冻结源码：`.local/verification/model-operations-final-20261102/project/`。

冻结产物：`.local/verification/model-operations-final-20261102/platform/studio-platform-java-0.1.0.jar`。

SHA-256：`71f24f6a1e2d1cb38615b37245213c26e044565278f448c515fe1cbf42ac93de`。

此前 45、73 项及故障修复批次分别保留，不将不同批次的总数相加冒充单次全量。协议测试第一轮 multipart 断言错误、故障修复批次首次编译变量重名的失败记录均保留在各自隔离目录；最终批次第一次运行即通过。

复核同一源码，使用新的输出目录，不覆盖冻结验收产物：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
MODEL_VERIFY_OUTPUT=$(mktemp -d /tmp/agent-studio-model-verify.XXXXXX)
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
 .local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn -o \
 -s .local/toolchains/mcp-java/settings.xml \
 -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
 -Dstudio.build.directory="$MODEL_VERIFY_OUTPUT" \
 -f .local/verification/model-operations-final-20261102/project/pom.xml \
 -Dtest=ModelConversationsTest,ModelAssetsTest,ArtifactApiTest,ModelImageExecutionTest,ModelMediaApiTest,ModelMediaExecutionTest,ModelStructuredExecutionTest,ModelSpeechProviderTest,ModelAudioAssetsTest,ModelSpeechExecutionTest,ModelAsyncMediaProviderTest,ModelGenerationFinalizationTest,ModelGeneratedSpoolTest,ModelUsageTest \
 package
```

## 运行与回退

平台仍使用原共享进程 PID 2573，MCP PID 75860；源码和打包不会热替换运行中的 JAR。后续按用户单实例规则获准切换时，使用 `studio-deploy/local_stack.py` 的平台组件及已批准的私密配置；TTS 需要持久 `STUDIO_GENERATED_ASSET_DIRECTORY` 和私有对象存储。没有读取或重写旧平台配置，也没有自动修改模型部署记录。

停用本增量可禁用对应模型部署的操作能力；实例切换回先前记录的制品前需按原停启流程处理在途请求。保留资源、生成回执、加密 spool 和未知提交证据；不清库，不重投未知请求，不自动启动原 Node/Python 平台。本批无新 DDL，故没有数据表回滚操作。

## 尚未完成

- 视频及异步图片的完整任务生命周期和大文件流式归档。
- MP3、Opus 的成功编码样本验收；当前成功音频测试包含 WAV、AAC、FLAC。容器校验不代表完整压缩音频解码验证。
- 共享实例加载、Live 厂商、远程 MinIO 的本批联调和浏览器视觉验收。
- 知识服务仍按用户要求暂停；脚本 Skill 执行仍需已批准独立沙箱；可写记忆和团队记忆不在本批完成范围。

Skills/MCP 工作区实现、合同及其此前验证独立记录在 [工作区增量](EXPERIENCE-WORKSPACE-INCREMENT-20261102.md)，不把本批模型测试替代它们的测试，也不把这些候选批次称为整个迁移项目已完成。
