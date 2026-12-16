# 模型向量、重排序与语音增量（2026-11-02）

本增量沿用旧模型操场的 `/api/runs`、实验快照、事件流和资产接口，没有把这些操作转换成聊天请求；原生 Agent 仍经官方 AgentScope。

## 端点与结果

| 操作 | 实际适配 | 页面所读结果 |
|---|---|---|
| embedding | OpenAI `POST /embeddings`，`model/input[]/dimensions` | `{vectors, dimensions, similarity, inputs}` |
| rerank | Cohere `POST /rerank`，`model/query/documents/top_n` | `[{index, score, document}]` |
| tts | OpenAI `POST /audio/speech`，JSON 参数，实际音频字节 | 私有 `artifacts[]`，真实 MIME、大小、摘要 |
| asr | OpenAI `POST /audio/transcriptions`，固定附件字节 multipart `file` | 实际转写 `text` 与响应证据 |

这些操作使用 `mode=experiment`，不接入 chat 会话上下文。继承地址、模型基址与完整地址配置、各操作参数定义、凭据/配置版本、双侧、幂等键和实验回放沿用现有平台合同。显式重放仍固定原快照；未知结果不能重试生成或重新发送识别请求。

- 向量输入来自 `documents` 或非空输入行；1—100 条，每条最多 16000 字符。验证返回数量、唯一索引、有限数字、统一维数与请求维数。最大响应 16 MiB，总向量元素最多 1,000,000。按索引恢复顺序；稳定归一化计算相似度，零向量返回 null，不伪填 0。
- 重排序验证唯一索引、范围、有限分数和 top_n；文档文字始终引用固定输入，不采用上游回显的另一份文档。0 分保留。
- 文本转语音使用实际音频容器检查，固定加密结果后进入现有归档流程。输出支持 MP3/WAV/AAC/FLAC/Opus；适配器最大 32 MiB，实际还受更小的资产上限和配额限制。不能把已生成但归档失败当作需要再次生成。
- 识别只接收一个已归档的音频附件，固定 id/revision/versionId/hash。软删除不破坏已有运行固定引用。实际发送 multipart 文件；JSON 响应最多 2 MiB。音频不能进入图片编辑、缩略图或 chat 视觉输入。
- 转写秒数来自实际 `usage.audio_seconds/seconds/duration` 或 `response.duration`；0 和字符串 `"0"` 保留，缺失时为未知。TTS 二进制没有上报用量时，不根据字节数假算时长或 token。
- 公开运行、资产和事件不包含凭据、原始音频或 base64。资源按 tenant/space/user 隔离，资产访问继续要求平台身份。

## 状态与持久化

复用既有 run/attempt/epoch、结果、用量、事件和资源版本表。没有新增 DDL、没有数据库轮询任务、没有自动厂商 POST 重试。

向量/排序在一个事务中写入结果与终态，SSE 只通知结果已经持久化，不制造聊天 delta。ASR 只在真正收到转写后记录一次实际文本。超时、断流或不完整响应进入未知状态；取消及旧 epoch 的迟到结果不能覆盖当前运行。

TTS 已保存“生成成功”回执后，启动恢复可确认生成成功、归档待处理，不发新请求。不明确的旧运行仍保持未知。已经持久化生成成功回执、但终态写入失败的运行，可根据真实回执和资产状态修复，保留已记录用量；启动恢复也只修复这类已确认结果，不重发请求。`AUDIO_ARCHIVE_FAILED` 与资产 `archive_failed` 表示仅存储待恢复，`/api/artifacts/{id}/retry` 使用原加密字节。Spool 权限、密钥和保留规则沿用 [图片迁移说明](model-media-migration-20261102.md)。

## 验证证据与边界

- 独立结构化增量：`.local/verification/model-structured-20261102/`，实际 45 项通过（新增结构化 10 项与既有 35 项），无失败或错误；`verification.json` 包含源码与日志指纹。
- 语音完整集成：`.local/verification/model-speech-integration-20261102/`，实际 73 项通过，0 失败、0 错误；该目录 `verification.json`、`test.log` 和 Surefire XML 记录实际结果。包含真实受控音频响应、multipart、Run/SSE、私有音频下载，以及归档失败重试/取消/恢复。
- 追加终态写入故障注入回归：`.local/verification/model-generation-finalization-20261102/`，分别对图片和语音的最终资产查询注入一次 SQL 失败，并验证旧未知状态中的已确认回执可恢复。实际 3 项通过，0 失败、0 错误；首轮编译失败日志与修复后的 `test-repair.log` 均保留。
- 测试只启动有界 loopback fixture，使用 H2 和明确的内存对象存储，不是 Live 模型或远程 MinIO 验证。没有启动旧平台、切换共享服务 JAR 或进行 UI/浏览器视觉验收。
- 异步 DashScope 图片、视频等操作仍未由本增量迁移，不代表所有模型操作均已完成。

可复核隔离源而不覆盖原验收产物：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
MODEL_VERIFY_OUTPUT="$(mktemp -d "${TMPDIR:-/tmp}/agentstudio-model-verify.XXXXXX")"
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn \
  -s .local/toolchains/mcp-java/settings.xml \
  -Dmaven.repo.local=.local/toolchains/mcp-java/repository \
  -f .local/verification/model-speech-integration-20261102/project/pom.xml \
  -Dstudio.build.directory="$MODEL_VERIFY_OUTPUT" \
  -Dtest=ModelSpeechExecutionTest,ModelSpeechProviderTest,ModelAudioAssetsTest,ModelStructuredExecutionTest,ModelMediaExecutionTest,ModelMediaApiTest,ModelConversationsTest,ModelImageExecutionTest,ModelAssetsTest,ArtifactApiTest test
```

未设置生成结果持久目录时 TTS 不可用，ASR 仍需要对象存储和固定输入资产；embedding/rerank 不依赖图片/音频资产。停用这批操作可禁用对应模型部署的操作能力，不需要删表或删除旧运行。切换运行服务由根任务按授权安排，不能从源码或测试结果推断运行实例已经更新。

最终合并快照、91项package、故障修复和停用边界见 [模型能力合并验收](../../docs/history/2026-11/MODEL-OPERATIONS-VERIFICATION-20261102.md)。
