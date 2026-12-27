# 智能体验访问与会话

## 入口

| 请求 | 身份与输入 | 返回 |
|---|---|---|
| `POST /api/studio/experiences/{id}/preview-access` | 工作台登录、`Idempotency-Key`、`{expectedRevision,audienceOrigin}` | `accessToken,expiresAt,experienceId,presentation` |
| `POST /api/mobile/preview-access` | 工作台登录、可信宿主、`{homeId,applicationId?,audienceOrigin}` | `accessToken,expiresAt,presentation` |
| `POST /api/mobile/experiences/{publicId}/guest` | 可信 H5 来源、`X-Studio-Request: 1`、`{}` | 独立访客凭证、截止时间、当前展示快照 |

工作台请求直接返回预览权限与首页。H5 校验宿主窗口、精确来源、协议版本、握手随机数及体验标识后接收结果，凭证只存在内存。工作台 Cookie 不传给 H5。协议见 [H5 文档](../studio-mobile/README.md)。

## 访问与数据

- `expectedRevision` 为当前草稿修订的十进制字符串。修订变化返回 `EXPERIENCE_DRAFT_CHANGED`。一次查询核对当前登录、成员资格、草稿和已发布的首页与智能体引用。固定首页正文按版本及摘要复用。
- 智能体验预览有效期为 15 分钟。`studio_experience_preview_access` 保存范围内的幂等键摘要、来源、登录摘要、固定版本、凭证摘要及用于重试的认证密文。同一登录以同一键重试相同请求时返回原授权。请求冲突、过期或撤销后禁止重放。每次访问均校验凭证、原登录、当前成员资格与来源。
- 公开入口仅支持 `public`。每次授权创建独立访客，重新授权后无法恢复前一访客的历史。旧的非公开发布保持不可访问，需所有者明确重新发布。访客不能借用发布者的知识库权限。
- 会话绑定在 `studio_experience_binding`，按体验与消费身份过滤。新会话直接使用网关的 `exec_` 标识，回执校验通过后一次写入完整绑定。既有 UUID 会话仍可续聊。续聊和恢复沿用原会话的固定版本。新会话使用当前授权首页。普通发送复用已发布注册引用，不编译配置、不读取智能体正文、不检索知识库、不读取事件列表。缺失引用时只请求授权范围内的注册摘要。首发创建键由网关按访问身份防重，平台仅在网关确认后写入真实会话及体验绑定。每轮消息按投递幂等键通过 WebSocket 提交一次。断线续订使用网关回执提供的序号。
- 消息经平台执行网关提交。按回执订阅，断线只恢复订阅。独立 H5 接收渠道允许的 SSE 内容，约定见[回复增量合同](../studio-contracts/docs/experience-reply-delta.md)。

## 升级与验证

现有平台库先执行 [预览授权表脚本](src/main/resources/db/platform/experience-preview.sql)。已有会话绑定表无需重建。应用启动只核验结构。切换平台、工作台和 H5 后重新打开预览，验证授权、重试、发送和历史恢复。确认旧版服务全部退出后再清理旧预览表，保留会话绑定。

共享合同运行 `node --test studio-contracts/test/experience-*.test.mjs`。后端由根 Maven 运行 ExperienceConsumersTest、ExperienceStorageTest、ExperienceChannelApiTest 和 GrantedExperienceExecutionTest。
