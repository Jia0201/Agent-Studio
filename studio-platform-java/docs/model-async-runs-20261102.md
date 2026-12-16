> 历史记录。旧库脚本已退役。当前安装和运行请使用[正式库说明](../../studio-deploy/TEST-DATABASES.md)。

# 异步图片与视频运行迁移（2026-11-02）

本增量属于普通模型操场。原生 Agent 仍由官方 AgentScope 执行；没有在平台增加 Agent 循环。

## 实现范围

- `ModelConversations` 保存固定 deployment/provider/credential、参数定义、附件版本和 endpoint 快照；`ModelAsyncRuns` 管理同一 Run/attempt/epoch 的异步任务关联。
- DashScope `image` / `image-edit` / `video` 与 OpenAI `video` 使用各自真实协议。厂商 POST 只发一次；成功回执先持久保存 `result.async.jobId` 再安排查单。协议、附件、凭据引用校验失败不会伪装为成功。
- 活跃任务独立调度。生产默认每 5 秒 GET 指定任务，读取错误每 15 秒退避，连续 3 次无法核对进入结果未知。任务默认期限 24 小时。最多 128 个本进程跟踪任务、每任务最多 20000 次读取；容量不足保留已知任务和明确错误，可显式核对。
- 无全局定时扫描。启动恢复仅一次，每页最多 64 条、每页独立事务；只恢复已持久任务 ID 的 GET。无任务 ID 的未知提交不自动重发。重启后的旧 epoch 无法写回。
- 取消先保存意图与单次派发 claim；收到 ACK 不视为终态，后续 GET 确认。取消请求丢响应不会重发。厂商没有配置取消端点时明确记录不支持，并继续核对任务；不宣称外部副作用撤销。
- `/api/runs/{id}/reconcile` 仅对已持久任务执行读取恢复。可接受旧页面的 `providerJobId`，但必须与持久关联完全一致；不能用手填 ID 重新绑定另一个厂商任务。
- 已确认生成后使用独立加密暂存和资产归档机制；归档失败只恢复下载/存储，不再次生成。签名 URL 不进入公共运行回执；厂商内容下载仅绑定固定任务端点和固定凭据版本，普通结果 URL 不携带厂商认证。
- 语音和异步附件上传切换到文件流式适配，生成结果通过私有文件暂存；不把整个大文件装入请求堆内存。

## 数据和接口

继续使用 V004 `studio_v2_model_run`、事件及资产资源表，没有新增 DDL。`snapshot_json` 不因查单变更；可变任务回执保存在 `result_json.async`。平台是普通模型 Run 的唯一写入方。

原有 `/api/runs`、`/cancel`、`/events` 和资产接口保持。SSE 返回真实提交、查单状态变化、资产和终态事件；通过 Last-Event-ID 读取后续事件，终态即关闭。取消、核对、事件和资产都保持租户/空间/用户约束。

## 验证与复现

受控测试使用回环 HTTP、H2、测试对象存储和真实 PNG/MP4 文件；没有调用厂商、远程数据库、共享服务或真实 MinIO。测试 JVM 和临时 HTTP fixture 在结束后关闭。

本轮独立快照和日志目录：`.local/verification/async-runs-20261102/`。最终测试数字以该目录 `verification.json` 为准，失败轮次日志保留，不能把先前 91 项测试当成本增量通过证据。

可复制运行（使用新输出目录，不覆盖冻结证据）：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
MODEL_ASYNC_OUTPUT="$(mktemp -d "${TMPDIR:-/tmp}/agentstudio-async-verify.XXXXXX")"
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn \
  -s .local/toolchains/mcp-java/settings.xml \
  -Dmaven.repo.local=/Users/ahs/project/Agents/AI-Studio/project/.local/toolchains/mcp-java/repository \
  -f studio-platform-java/pom.xml \
  -Dstudio.build.directory="$MODEL_ASYNC_OUTPUT" \
  -Dtest=ModelAsyncRunsTest,ModelAsyncMediaProviderTest,ModelGeneratedAsyncAssetsTest,ModelSpeechExecutionTest,ModelMediaExecutionTest,ModelConversationsTest,ModelGenerationFinalizationTest test
```

## 启动与回退边界

没有在本轮更换常驻服务 JAR。正式启动需平台初始化 `ModelAssets` 后调用一次 `ModelConversations.recover()`，然后开始接收请求。仍采用平台单实例写者约束；并行启动两个互相接管 epoch 的实例不在本增量支持范围。

停用新链路时停止接收新异步提交并停止该实例调度，保留运行/任务关联/资产数据。禁止把未知提交重放到旧执行器，也不能在任务未结束时把同一 Run 同时交给两个写者。

尚未完成的验收：真实厂商联调、正式 MinIO、实际浏览器页面视觉验收和常驻部署。本增量未修改 UI。旧页面手动关联未知厂商任务的能力没有迁移为无依据绑定；只支持对已经确认的任务读取恢复。
