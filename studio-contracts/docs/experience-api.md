# 体验应用管理 API（本轮增量）

本合同对应 `ExperienceApplications` / `ExperienceApplicationsApi`。它管理体验配置和发布，不创建消费者、不写官方运行状态。所有管理请求使用现有平台登录、租户/空间/用户权限；不能传外部消费者凭据访问管理接口。

## 类型与身份边界

- 所有 `revision`、`version`、`publishedVersion`、`configurationRevision`、`expectedRevision` 均为十进制字符串。禁止前端 `Number()` 转换。请求只接受正整数串，Java Long 溢出返回 400。
- `publicId` 是随机资源 UUID，用于稳定定位，**不是访问凭据**。当前与体验 id 同值；不要凭它跳过消费身份校验。
- 公开地址由后端配置 base 拼 `/e/{publicId}`；未配置时不可发布，不返回假有效入口。
- 能力字段为 `create / preview / publish / publicVisitor / floating`。后端就绪供应器控制预览和外部身份能力；`floating=false`。有 base 不代表访客服务已就绪。
- Agent 的系统提示词不作为业务介绍返回。当前详情没有虚构 description，页面应显示未配置说明或省略。
- 新建或编辑对话首页时，`document.inputsVersion` 填数字 `1`，`showAttachments` 为必填布尔值，新建默认开启，明确关闭后保留 `false`。旧版本缺少 `inputsVersion`，其中固定的 `showAttachments: false` 从未控制原有附件入口，读取时维持可见，保留原快照。入口可见性不授予文件权限。`showVoice` 仍须为 `false`。非法版本和字段类型返回 400 `INVALID_MOBILE_HOME`，见[共享样例](../fixtures/mobile-home-controls.json)。

## 首页图标

工作台用登录态向 `POST /api/agent-icons` 提交 `multipart/form-data`，字段 `file` 接受不超过 5 MiB 的 PNG、JPEG 或 WebP。服务端重编码为 256 × 256 PNG，成功返回 201 和 `{kind:"upload",assetId}`。保存首页时只把有权使用的 `assetId` 写入 `document.iconAssetId`，发布时随首页版本固定。恢复内置图标时省略该字段，旧首页无需迁移。字段必须为 UUID，传入 `null`、空串、外链、图片数据或整个上传结果均返回 400 `INVALID_MOBILE_HOME`。见[图标正反例](../fixtures/mobile-home-icons.json)。

独立 H5 沿用当前渠道的 `Authorization: Bearer` 凭证。智能体验的路径前缀为 `/api/mobile/experience-channel`，对话首页为 `/api/mobile/channel`。两个渠道均支持以下相对路径。

| 方法与路径 | 允许读取的图标 |
|---|---|
| `GET /icon` | 当前凭证固定的首页版本 |
| `GET /sessions/{sessionId}/icon` | 当前身份有权读取的该会话所绑定的首页版本，后续发布不改变其图标 |

成功返回 200 和 `image/png` 二进制内容，消费端最多读取 512 KiB。两条路径都不接受资产 ID，有非空查询串返回 400 `INVALID_QUERY`。H5 无需工作台 Cookie，也不能调用管理端图标接口。未配置图标时直接显示内置图标，若请求接口则返回 404 `HOME_ICON_NOT_FOUND`。

## 管理接口

|方法与路径|请求|响应|
|---|---|---|
|GET `/api/studio/experiences?search=&status=all&page=1&pageSize=12`|search<=120，status 见[列表合同](experience-directory.md)，page正整数；pageSize 1..100，默认 12|ExperiencePage：items/total/page/pageSize/capabilities|
|POST `/api/studio/experiences`|`{name,homeId,applicationId}`；Idempotency-Key|201 ExperienceDetail|
|GET `/api/studio/experiences/{id}`|当前owner权限|ExperienceDetail|
|PATCH `/api/studio/experiences/{id}/draft`|同三个字段；`If-Match: <draft.revision>`；Idempotency-Key|ExperienceDetail，revision递增，既有publication不变|
|POST `/api/studio/experiences/{id}/publish`|`{expectedRevision:"1",accessMode:"public",embedOrigins:[精确origin]}`；Idempotency-Key|ExperienceDetail，固定首页/Agent版本，发布版本递增|
|POST `/api/studio/experiences/{id}/unpublish`|`{expectedRevision:"2"}`；Idempotency-Key|ExperienceDetail，status=offline，旧发布快照保留但入口拒绝新请求|

`Idempotency-Key` 长度 1..120，字符 `A-Z a-z 0-9 . _ : -`。相同键及正文返回同一保存结果；同键不同正文 409。发布、下线也是版本化修改，客户端始终采用响应 `draft.revision` 作为下一次 If-Match/expectedRevision。

保存草稿只要求引用属于当前用户作用域，不要求发布完成。发布/预览要求首页和 Agent 均已有发布版本。旧首页若固定绑定 Agent A，选择 Agent B 返回 `HOME_APPLICATION_MISMATCH`，不会覆盖首页原绑定。新体验引用未绑定首页时只把 Agent id 放入 presentation，不修改原首页模板。

预览逐次核验登录成员和空间。体验渠道只提交原始问题，不预查知识库、不缓存检索正文、不添加检索前缀。绑定知识库的 Agent 可在本人有效预览中发送消息，成功受理返回 202。会话和回执仍归独立的预览身份。登录失效返回 401。访客不能借用发布者身份检索，绑定知识库时返回 403 和 `KNOWLEDGE_VERIFIED_MEMBER_REQUIRED`。

发布固定：homeVersionId、applicationVersionId、configurationRevision、configurationSha256、releaseId、presentation、accessMode、embedOrigins。新发布仅影响新会话；消费者模块保留旧会话快照并在每次访问时校验体验仍启用。

服务端在发布快照中保留正式版的引擎标识。体验渠道支持 AgentScope、Google ADK 和 Pi，会在创建会话前核对引擎与配置摘要，续聊时核对会话归属和引擎。旧版 AgentScope 快照可以缺少引擎字段。管理端和消费端请求均不接受调用方指定的引擎。

精确嵌入 origin 不允许路径、查询、通配符、userinfo。生产域名使用 HTTPS；开发可使用 `http://127.0.0.1:<port>`、localhost、::1。空数组表示没有获准嵌入宿主，仍可按消费模式使用独立入口；不是允许任意来源。

## 响应结构及共享示例

JSON Schema：`schemas/experience-detail.schema.json` 与 `schemas/experience-page.schema.json`。下面示例直接来自 `fixtures/experience-responses.json`，仅为合同合成案例，**不是已部署或真实运行证据**。

### 草稿详情

```json
{
  "experience": {
    "id": "33333333-3333-4333-8333-333333333333",
    "name": "Order experience",
    "status": "draft",
    "updatedAt": "2026-11-01T00:00:00Z",
    "homeId": "11111111-1111-4111-8111-111111111111",
    "applicationId": "22222222-2222-4222-8222-222222222222",
    "publishedVersion": null,
    "hasUnpublishedChanges": true
  },
  "draft": {
    "name": "Order experience",
    "homeId": "11111111-1111-4111-8111-111111111111",
    "applicationId": "22222222-2222-4222-8222-222222222222",
    "revision": "1"
  }
}
```

### 已发布详情

```json
{
  "experience": {
    "id": "33333333-3333-4333-8333-333333333333",
    "name": "Order experience",
    "status": "published",
    "updatedAt": "2026-11-01T00:00:00Z",
    "homeId": "11111111-1111-4111-8111-111111111111",
    "applicationId": "22222222-2222-4222-8222-222222222222",
    "publishedVersion": "1",
    "hasUnpublishedChanges": false
  },
  "draft": {
    "name": "Order experience",
    "homeId": "11111111-1111-4111-8111-111111111111",
    "applicationId": "22222222-2222-4222-8222-222222222222",
    "revision": "2"
  },
  "publication": {
    "version": "1",
    "publicId": "33333333-3333-4333-8333-333333333333",
    "url": "https://chat.example.com/e/33333333-3333-4333-8333-333333333333",
    "homeId": "11111111-1111-4111-8111-111111111111",
    "homeVersionId": "77777777-7777-4777-8777-777777777777",
    "applicationId": "22222222-2222-4222-8222-222222222222",
    "applicationVersionId": "44444444-4444-4444-8444-444444444444",
    "configurationRevision": "1",
    "configurationSha256": "0000000000000000000000000000000000000000000000000000000000000000",
    "releaseId": "55555555-5555-4555-8555-555555555555",
    "draftHash": "1111111111111111111111111111111111111111111111111111111111111111",
    "accessMode": "public",
    "embedOrigins": [
      "https://customer.example"
    ],
    "publishedAt": "2026-11-01T00:00:00Z",
    "presentation": {
      "homeId": "11111111-1111-4111-8111-111111111111",
      "versionId": "77777777-7777-4777-8777-777777777777",
      "revision": "1",
      "applicationId": "22222222-2222-4222-8222-222222222222",
      "deploymentId": "66666666-6666-4666-8666-666666666666",
      "document": {
        "kind": "mobile_home",
        "name": "Order home",
        "applicationId": null,
        "style": "chatgpt",
        "title": "How can I help?",
        "description": "",
        "inputPlaceholder": "Message",
        "showHistory": true,
        "showAttachments": false,
        "showVoice": false,
        "questions": [],
        "cardVersionIds": []
      },
      "cards": []
    }
  }
}
```

### 列表

```json
{
  "items": [
    {
      "id": "33333333-3333-4333-8333-333333333333",
      "name": "Order experience",
      "status": "draft",
      "updatedAt": "2026-11-01T00:00:00Z",
      "homeId": "11111111-1111-4111-8111-111111111111",
      "applicationId": "22222222-2222-4222-8222-222222222222",
      "publishedVersion": null,
      "hasUnpublishedChanges": true
    }
  ],
  "total": 1,
  "page": 1,
  "pageSize": 12,
  "capabilities": {
    "create": true,
    "preview": false,
    "publish": false,
    "publicVisitor": false,
    "floating": false
  }
}
```

## 内部消费模块接入

```java
new ExperienceApplications(resources, configurationStore, publicBaseUrl,
    previewReady, publicVisitorReady);
Snapshot published(String publicId);
JsonNode owned(Accounts.Actor owner, String experienceId);
record Snapshot(Accounts.Actor owner, String experienceId, String publicId, JsonNode publication) {}
```

`published` 按当前启停状态、所有者资格和公开访问模式取快照，`owned` 限于当前所有者。原有非公开发布不会自动变为公开。公开访客通过 `POST /api/mobile/experiences/{publicId}/guest` 获取自己的访问权限。

## 工作台预览

| POST 路径 | 已登录工作台请求 | 响应 |
|---|---|---|
| `/api/studio/experiences/{id}/preview-access` | `Idempotency-Key` 和 `{expectedRevision:"1",audienceOrigin}` | `{experienceId,accessToken,expiresAt,presentation}` |
| `/api/mobile/preview-access` | `{homeId,applicationId?,audienceOrigin}` | `{accessToken,expiresAt,presentation}` |

工作台携带原登录态，按当前权限获取指定 H5 来源的预览授权。智能体验预览要求修订匹配，固定首屏和执行版本。H5 通过已校验的宿主消息接收结果，无需再请求授权。见[访问与会话约定](../../studio-platform-java/EXPERIENCE-CONSUMERS.md)。

## 明确错误

- 400：合同错误、未知字段、非法 origin、数字类型 revision、Long 溢出。
- 403：WORKSPACE_FORBIDDEN / EXPERIENCE_OWNER_UNAVAILABLE。
- 404：资源不可访问 / EXPERIENCE_NOT_FOUND / EXPERIENCE_UNPUBLISHED。
- 409：RESOURCE_VERSION_CONFLICT / IDEMPOTENCY_CONFLICT / HOME_APPLICATION_MISMATCH / HOME_NOT_PUBLISHED / AGENT_NOT_PUBLISHED / PUBLICATION_CONFIGURATION_MISMATCH。
- 503：EXPERIENCE_PUBLIC_BASE_UNCONFIGURED / EXPERIENCE_ACCESS_NOT_READY / EXPERIENCE_PREVIEW_NOT_READY。

## 验证边界

输入正反例 `fixtures/experience-applications.json` 同时由 Java ContractValidator 和真实 TypeScript/Zod 读取；响应示例由 JSON Schema 校验，Java 测试也校验真实 service 返回值。H2 测试使用受控配置与已发布回执，不是官方服务真实执行验收。此工作包不改 UI、不启动旧平台、不跑浏览器、不操作共享数据库。
