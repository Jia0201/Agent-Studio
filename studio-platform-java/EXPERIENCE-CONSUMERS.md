# 体验应用消费身份

本模块使用 `ExperienceApplications` 的真实发布快照。公开标识只定位体验，不构成访问凭据。现有平台账号、预览身份、外部访客、客户系统用户互相区分。

## 路由与客户端约定

| 请求 | 身份与输入 | 返回 |
|---|---|---|
| `POST /api/mobile/experiences/{publicId}/guest` | H5 Origin + `X-Studio-Request: 1`，JSON `{}` | 独立访客消费令牌、到期时间、展示快照 |
| `POST /api/mobile/experiences/{publicId}/customer-tickets` | 客户服务器 `Authorization: Bearer <integrationKey>`，`Idempotency-Key`，JSON `externalUserId,nonce,audienceOrigin` | 60 秒一次性票据 |
| `POST /api/mobile/experience-channel/exchange` | H5 Origin + `X-Studio-Request: 1`，JSON `ticket,nonce` | 15 分钟消费令牌、展示快照 |
| `GET/POST /api/studio/experiences/{id}/integration-keys` | 平台管理登录；POST `{name}` + `Idempotency-Key` | 脱敏列表／签发结果 |
| `POST /api/studio/experiences/{id}/integration-keys/{keyId}/revoke` | 平台管理登录，JSON `{}` | 撤销结果 |
| `POST /api/studio/experiences/{id}/preview-tickets` | 平台管理登录、`Idempotency-Key`，JSON `nonce,audienceOrigin,expectedRevision` | 绑定原登录态及当前草稿的预览票据 |

所有票据和密钥放在响应 JSON 或 Authorization 中，不进入 URL。请求 JSON 最多 8 KiB，未知字段拒绝。`expectedRevision` 是必填十进制字符串，必须匹配手机工作区当前草稿；变更后返回 `EXPERIENCE_DRAFT_CHANGED`。nonce 是 16–128 位字母数字、下划线或连字符。

客户长期接入密钥仅保存在客户后端；客户后端必须先验证自身用户，再提交 externalUserId。携带浏览器 Origin 的客户出票请求被拒绝。前端传入 userId/tenantId 不构成身份认证。H5 audience 来自服务可信配置，与体验允许嵌入的宿主 origin 是不同概念；宿主限制仍须由部署 CSP 和 H5 握手落实。

匿名 guest 没有已有登录身份，因此每次授权创建独立访客，不通过客户端可猜的幂等键重取他人的令牌。匿名用户重新授权后不承诺跨设备/跨身份恢复历史。owner 密钥签发、customer 出票和 preview 出票使用认证主体范围的幂等回执；过期票据需要新请求标识。一次性 exchange 重放返回 409，不返回旧访问令牌。

## 数据归属与隔离

所有数据使用现有 MySQL `studio_v2_resource`、`studio_v2_resource_version` 与 `studio_v2_business_request`。无新增表或数据库迁移。种类分别为 integration-key、consumer-ticket、consumer-access；数据归属配置 owner，但运行主体始终是独立 consumer UUID。

客户身份 UUID 由租户、体验、integration key ID、外部用户标识确定。相同接入密钥下同一用户再次出票复用身份，不同客户用户、体验或密钥不会共享会话。轮换密钥目前创建新的接入身份范围，不能承诺自动合并旧历史。外部用户原始标识不写入凭据资源；只用于派生身份与请求摘要。

随机凭据只存哈希。需要幂等返回的密钥/票据回执使用资源密钥 AES-GCM 加密并绑定 owner、空间和请求 AAD；普通列表不返回明文、哈希、内部票据或系统提示词。凭据查找由哈希派生资源主键定位，不扫描整个资源表。

每次消费鉴权重新检查令牌到期、可信 audience、体验是否下线、owner 当前租户/空间权限、访问模式与 integration key 撤销。外部用户不检查 publisher 浏览器登录态；publisher 登出不会结束正常外部消费。预览明确复核原登录会话。

发行事务内重新检查体验版本、访问模式与启停状态；交换票据加锁并重查密钥撤销。新发布影响新会话：现有外部凭据鉴权返回当前发布快照，但身份保持不变；既有会话由消费运行层读取该会话固定的旧快照，不静默更换执行版本。预览仍固定票据草稿快照，编辑后需重新授权。具体会话归属、发送、事件、取消由消费运行适配层使用 `Consumer.runtimePrincipal()` 与独立 `snapshot.owner()` 承接，本模块不自行实现 Run 状态机。

GET 在浏览器同源不带 Origin 时，可以从已校验的凭据取绑定 audience 并核对服务白名单；POST 必须在 HTTP 边界检查实际 Origin 和 `X-Studio-Request: 1`。auth API 对非鉴权的 `/experience-channel/*` 路由返回 null，由根消费处理器继续处理，不能落到管理权限接口。

## 验证与运行边界

- 共享输入合同：`node --test studio-contracts/test/experience-consumers.test.mjs`，15 个正反例已通过。
- `ExperienceConsumerContractTest` 与 JavaScript 使用同一批 JSON；由根统一运行合同 Maven。
- `ExperienceConsumersTest` 覆盖独立访客、两个客户用户、发布者登出、key 撤销、体验下线、版本固定、Origin/nonce、过期、并发单次交换、hash/加密回执与预览权限；通过 H2 和本地 HTTP 运行，平台 Maven 由根统一执行。
- 发行限流使用既有账户限流表，按入口/IP 每分钟限制；没有后台定时查询或自动续签。

本文件不表示共享服务已重启、H5/UI 已联调或公网部署成功。旧 `/api/mobile/channel/*` 内部预览暂保留兼容。停用新消费处理器并下线体验即可停止新授权；保留资源与历史，不能清空未知执行结果后重发。
