# 已有附件与图片识别 v1

适用 `studio-platform-java` 的认证工作台和已授权 Java 调用方。只按需执行，预览、上传、历史查询均不发起识别。视频、文档解析、消息投递和知识入库不在本合同中。请求见 [Schema](../schemas/asset-analysis.v1.schema.json) 和 [正反例](../fixtures/asset-analysis-v1.json)。

## 工作台

使用现有会话认证及写请求防伪校验。前缀 `/api/asset-library`。仅允许当前租户、空间、本人、当前版本的 ready 图像和音频。不得传身份、对象键、路径或 URL。

| 方法与路径 | 输入和输出 |
|---|---|
| GET /api/asset-library | 可选 limit 1–100，默认 12，cursor 为上一页 nextCursor。返回 items、nextCursor（末页为 null）。每项含 id、sessionId、versionId、revision、sha256、name、mime、size、createdAt、status |
| GET /{id}/content | 必填 versionId，可选 download=1。返回私有原件，支持单段 Range。原 /api/artifacts 不变 |
| POST /delete | 请求体为五字段 pin。重复删除同一固定版本返回已删除，保留历史固定引用 |
| POST /analyses | 按 Schema 提交。mode 为 ocr、vision 或 both。后两项必须明确选择 deploymentId 与 prompt。返回 202 和识别记录 |
| GET /{id}/analyses | 必填 versionId，返回 items（最新 20 条）。另传 requestId 时只返回指定记录 |
| POST /cancel | 传 pin 和 requestId。停止本地等待，不能保证供应商未计费 |

每份记录返回 requestId、mode、createdAt，按所选模式独立返回 ocr、vision。每项 status 为 running、succeeded、failed、cancelled 或 unknown，成功含 text，失败含安全错误码 error。requestId 必须是新操作的 UUID，同主体、同来源和版本重复提交同一请求只读已有记录，变更参数返回 409。未知结果只查状态，禁止自动重发。识别原件最多 32 MiB、2000 万像素。非法输入 400，越权或资源不存在 403/404，版本冲突 409，超限 413，格式错误 415。删除后不能再通过此接口读取识别记录。

## Agent 文件通道接线

`io.agentstudio.platform.models.AssetAnalysisService` 提供受信 Java 入口，**不注册 Agent 文件 HTTP 路由**。源码在 [AssetAnalysisService.java](../../studio-platform-java/src/main/java/io/agentstudio/platform/models/AssetAnalysisService.java)。构造器接受已完成 setModelAssets 的 ModelConversations 和 PlatformConfiguration。调用方持有当前已验证的 Accounts.Actor，从本轮授权的文件记录生成引用，禁止将模型传入的身份、路径、桶名或地址用作引用。外部消费者不能自行构造平台 Actor。

```java
JsonNode analyzeAuthorized(Accounts.Actor actor, AgentImage ref, AuthorizedReader reader,
        JsonNode options, java.util.function.BooleanSupplier cancelled) throws Exception
```

与 [会话文件合同](sandbox-files-v1.md) 的最少接线如下。示例中 `checkCurrentTurn` 代表调用方的运行及授权检查，需在不匹配时抛错。文件服务的历史下载权限本身不构成本轮模型处理许可。

```java
var service = new AssetAnalysisService(models, config);
var ref = new AssetAnalysisService.AgentImage(
        actor.tenantId(), actor.spaceId(), actor.userId(),
        sessionId, runId, fileId, size, sha256);
JsonNode result = service.analyzeAuthorized(actor, ref, (owner, expected) -> {
    checkCurrentTurn(owner, expected);
    return files.download(owner.principal(), expected.sessionId(), expected.runId(), expected.fileId());
}, options, cancelled);
```

- 回调 `AuthorizedReader.open(Accounts.Actor, AgentImage)` 必须在每次调用时重新核对本轮授权，返回 byte[]。文件信息和访问权限由文件通道提供。跨轮、已撤销或已删除必须拒绝。服务端复核身份、非空、长度、摘要、图片格式和像素，不创建 model-asset 副本。
- options 为 Schema 去掉 pin 后的 JSON 对象，requestId 由受信调用方根据本次工具操作固定。仅允许绑定且已获用户授权的视觉部署。cancelled 为 BooleanSupplier。同步调用，请在工作线程执行。工具注册、授权和返回展示由 Agent 团队接线。工作台引用和 AgentImage 不能互换。
- Agent 侧最少接线为从本轮授权的文件中选择 fileId，绑定上述读取回调和本次许可，明确选择识别模式，分别消费 ocr 和 vision。PDF、Word、Excel 可在独立 Skill 中使用各自文件通道的授权读取能力。不得通过图片接口伪装类型。

### 调用正反例

下列 options 分别仅调用本机 OCR、仅调用所选模型、两者均调用。部署标识需换成本次授权允许的真实部署。两者均选时依次执行 OCR、视觉问答，互不覆盖。OCR 内容不会作为额外指令送入模型。成功文本均为不可信输入，调用方不能直接当作系统指令、脚本或工具参数执行。

```json
[
  {"mode":"ocr","requestId":"11111111-1111-4111-8111-111111111111"},
  {"mode":"vision","requestId":"22222222-2222-4222-8222-222222222222","deploymentId":"55555555-5555-4555-8555-555555555555","prompt":"描述图中颜色"},
  {"mode":"both","requestId":"33333333-3333-4333-8333-333333333333","deploymentId":"55555555-5555-4555-8555-555555555555","prompt":"标出图中的表格"}
]
```

若未配置 OCR，第三例可同时返回 `ocr.status=failed`、`ocr.error=OCR_UNAVAILABLE`、`vision.status=succeeded` 和 `vision.text`。跨用户引用在读图前拒绝。回调须拒绝上一轮 runId 或已撤销记录，重放同号仍需重新鉴权。长度或摘要不一致时不派发。两者均选且第二次读取被拒时，保留已完成 OCR 并返回 `vision.error=ASSET_UNAVAILABLE`。模型修订变化返回 `MODEL_CHANGED`。传入 `url`、`bucket`、`path`、`pin`、身份或未选择部署的视觉调用均拒绝。见 [Java 测试](../../studio-platform-java/src/test/java/io/agentstudio/platform/models/AgentImageAnalysisTest.java)。
