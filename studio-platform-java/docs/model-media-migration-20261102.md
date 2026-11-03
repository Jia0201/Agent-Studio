# 模型图片操作迁移（2026-11-02）

本增量承接现有图片页面的 OpenAI **同步** `image` 与 `image-edit`。它属于模型操场，直接调用选定模型的固定端点；原生 Agent 仍由官方 AgentScope 执行。

## 实际实现边界

- 原页面继续使用 `POST /api/runs`、`GET /api/runs/{id}` 和 `/events`。支持单/双侧、固定配置及凭据版本、请求幂等、固定附件版本和实验回放。
- `image` 为 JSON `POST /images/generations`；`image-edit` 为 multipart `POST /images/edits`，实际私有图片放入 `image[]`，不发送占位 URL。沿用继承、模型基址、自定义完整地址配置以及模型参数定义校验。
- 解析 `data[].b64_json` 或受限 HTTPS URL。真实字节验证 PNG/JPEG/WebP、20 百万像素上限、单资产配置大小、最多 4 张且 base64 总量不超过 32 MiB。URL 不携带厂商 Authorization，不允许重定向；DNS 拒绝私网、回环及保留地址，只有显式受控测试端点允许本地 HTTP。
- 图片保存进现有 MinIO 私有对象体系；MySQL 只存 `model-asset` 资源元数据及版本、run/attempt 关联和摘要，不保存大块 base64。不增加表或依赖。
- `GET /api/artifacts/{id}`、范围下载、会话资产列表、缩略图和 `POST /api/artifacts/{id}/retry` 供现有图片页面使用；所有读取都按租户、空间、用户隔离。
- 异步 DashScope 图片、视频、音频、embedding/rerank **仍未迁移**，不伪造结果或转换为 chat。未配置持久生成结果目录或对象存储时，图片提交明确返回 `GENERATED_ASSET_STORE_UNAVAILABLE`，文本对话继续可用。

## 生成与归档是两个阶段

1. 先调用一次生成 POST。默认关闭自动重试和重定向；网络超时、截断等结果未知进入 `submitting_unknown`，禁止运行重试接口重发。
2. 完整收到并验证结果后，先写加密结果文件，再事务记录生成成功回执及各资产。这是明确的“已生成”边界。
3. 下载 URL 返回的实际内容后，先将该内容固定为加密字节文件，再归档；重试不会重新下载一个可能已变化的 URL。
4. MinIO 写入和读取摘要核验成功、MySQL `ready` 状态提交后，才删除对应加密结果文件。失败保留文件及 `archive_failed`；重试仅保存原图片，不再次生成。
5. `reconcile` 只检查已知对象的实际字节，不能把 HTTP 200 或缺失对象当作已归档。

生成已经确认、归档失败时，Run 保持 `succeeded`（生成成功）并附 `IMAGE_ARCHIVE_FAILED`，资产状态独立表示失败。已有页面支持这一组合。用量没有上报时保留 null；实际返回 0 时保留 0。生成张数来自真实响应数组，并注明来源。

## 文件与恢复

`ModelAssets(Resources, Blobs, int maxBytes, long quotaBytes, Path generatedSpool)` 是新增可选构造；4 参构造保留。Main 可传 `STUDIO_GENERATED_ASSET_DIRECTORY`，本轮不启动或切换服务。

- 使用稳定持久目录，目录权限 `0700`、文件 `0600`；不接受符号链接结果文件。内容使用现有平台 AES-GCM 能力加密，AAD 包含 tenant/space/user 和随机文件标识，同时验证密文与原文指纹。
- MySQL 只记录随机文件标识及指纹。文件不得加入 Git，服务加密密钥必须与该目录一并保留，不能换密钥后假装可以恢复。
- 服务恢复时，已保存“生成成功”回执的旧运行恢复为生成成功、待核对归档；没有可信回执的旧运行仍为未知。不扫描目录触发厂商请求，也不自动归档。
- 显式 `artifact retry` 可使用重启后的同一目录和密钥恢复归档。已归档文件删除失败只记录资产 ID，可再次操作清理；不将清理失败当作生成失败。
- 取消或旧 epoch 在回执前被拒绝写入时，可能留下未关联加密文件；磁盘/数据库在回执边界失效也可能留下这类文件。本轮**不自动删除**它们，避免删除尚待确认结果。此情况 Run 为未知，不重发生成。需运维根据 run/attempt、资源引用及备份人工核对，不能直接清空目录。
- 归档和删除状态受资源版本/归档 claim 校验，迟到执行不能改变新的 run attempt。取消停止本地等待，不宣称厂商费用或外部生成已撤销。

## 验证与运行影响

测试使用有界 loopback HTTP、H2 和显式内存对象存储，属于受控业务链路，不是 Live 厂商或远程 MinIO 联调。包含真实 JSON 与 multipart 请求、真实 PNG 字节、HTTP API/SSE、Last-Event-ID、双侧/幂等、固定输入、取消/旧 epoch、超时未知、归档失败和对象重建后的恢复、凭据隔离、私网/重定向/MIME 拒绝、缺失/0 用量。

本次实际执行 35 项测试，0 失败、0 错误（新增媒体 16 项，既有模型/图片输入/资产 19 项）。结果见 `test-recovery.log`、`platform/surefire-reports/`；`verification.json` 记录源码和日志 SHA-256。

源码快照和输出独立存放于 `.local/verification/model-media-20261102/`，不覆盖旧验收目录：

```sh
cd /Users/ahs/project/Agents/AI-Studio/project
MODEL_VERIFY_OUTPUT="$(mktemp -d "${TMPDIR:-/tmp}/agentstudio-model-verify.XXXXXX")"
JAVA_HOME=/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home \
.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn \
  -s .local/toolchains/mcp-java/settings.xml \
  -Dmaven.repo.local=.local/toolchains/mcp-java/repository \
  -f .local/verification/model-media-20261102/project/pom.xml \
  -Dstudio.build.directory="$MODEL_VERIFY_OUTPUT" \
  -Dtest=ModelMediaExecutionTest,ModelMediaApiTest,ModelConversationsTest,ModelImageExecutionTest,ModelAssetsTest,ArtifactApiTest test
```

本轮不改 UI、未进行浏览器视觉验收、不更换常驻服务 JAR。代码通过受控测试并不代表当前已运行页面已获得该能力；服务切换须由根任务按用户授权安排。停用新图片提交可去掉生成结果目录配置；保留既有密文文件、密钥及资产记录，避免破坏待归档恢复。旧文本/视觉对话接口无需改变。
