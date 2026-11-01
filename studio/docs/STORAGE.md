# MinIO 正式资产存储

本功能为 V1 增量需求。正式图片、视频、音频、缩略图、附件保存在私有 `studio` 桶；MySQL `artifacts` 保存元数据，复用既有表。`business_sessions` 是持久对话／实验归属，不能使用登录 Cookie 或认证 Session 代替。本文是实现与操作说明，不是测试通过声明。

## 环境与权限

用户已确认 S3 API 为 HTTP 32809、管理控制台为 32810，允许本轮指定 test 账号前缀真实联调。应用仅连接 S3 API，不访问控制台、不改账号、不改桶策略／生命周期。现有凭据仅在本机 0600 私密 `.env.local`／`.env.test`，不进入前端、示例或报告。生产必须使用 HTTPS，当前 HTTP 开发连接不是生产 TLS 验收。

推荐由管理员创建应用专用凭据，每个环境一个凭据。最小操作为指定前缀 `s3:PutObject`、`s3:GetObject`（含 HEAD/Range）、`s3:DeleteObject`、`s3:AbortMultipartUpload`，以及带明确前缀条件的 `s3:ListBucket`（readiness 仅查当前环境前缀、最多 1 个条目）。不需要管理用户、桶策略、公开访问、创建／删除桶、全桶清空权限。浏览器不持有任何 S3 凭据。

开发环境策略示例（只供管理员审阅，程序不自动应用；测试时替换为获准的精确 `test/accounts/<内部账号ID>/` 前缀；readiness 前缀条件需相应设置）：

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {"Effect":"Allow","Action":["s3:ListBucket"],"Resource":["arn:aws:s3:::studio"],"Condition":{"StringLike":{"s3:prefix":["dev/accounts/","dev/accounts/*"]}}},
    {"Effect":"Allow","Action":["s3:PutObject","s3:GetObject","s3:DeleteObject","s3:AbortMultipartUpload"],"Resource":["arn:aws:s3:::studio/dev/accounts/*"]}
  ]
}
```

`ListMultipartUploadParts`／`ListBucketMultipartUploads` 不是常规请求必需权限；以后做跨进程未完成分片巡检时须单独审阅、按桶／环境收窄，不能为了清理修改共享生命周期。

## 对象 Key 和元数据

```text
{environment}/accounts/{accountId}/sessions/{sessionId}/{YYYY-MM-DD}/{category}/{assetId}.{ext}
```

- environment 仅 dev、test、prod。账号、会话、资产均使用后端 UUID；账号 ID 不用手机号、邮箱、昵称或 MinIO 账号。
- storageDate 在创建资产记录时按 Asia/Shanghai 确定；createdAt/updatedAt/deletedAt 使用 UTC。跨日读取／重试沿用保存的 Key，不按今天重建。
- category 服务端枚举 images、videos、thumbnails、audio、attachments、avatars；文件名只存元数据，不进 Key；扩展名取实际检测类型。图片还经过像素上限与完整解码检查。
- objectKey 与 bucket 组合唯一。logicalKey 将同一 Attempt 的同一输出归档映射到同一资产；新 Attempt、新输出分配新资产。逻辑唯一键不使用内容哈希，因此同名文件不会互相覆盖。
- 缩略图由原图创建，沿用其账号、业务会话、日期，parentAssetId 关联原图。当前提供图片缩略图；自动视频封面生成尚待补充，不能标为已完成。
- 元数据还含 workspaceId、runId、attemptId、sizeBytes（代码列名 size）、SHA-256（sha256＋checksumAlgorithm）、etag、status、source、创建更新删除时间。ETag 不当成文件 MD5。
- “文件夹”只是 Key 前缀，不创建目录占位对象。

头像增量采用 `{environment}/accounts/{userId}/sessions/{profileSessionId}/{YYYY}/{MM}/{DD}/avatars/{assetId}.webp`：持久 profile 业务会话、256×256 WebP、最大原文件 5MB，上海创建日期固定后不变；普通资产仍沿用上面的 `YYYY-MM-DD` 路径。替换或移除头像只切换／移除资料引用，旧私有资产不自动物理删除，恢复与清理必须核对授权、归属和对象完整性。完整接口与恢复边界见 [提示词与账户增量交接](PROMPTS-ACCOUNT.md)。

## 读取与 HTTP 接口

1. `POST /api/asset-sessions` 创建持久 conversation/experiment 会话。
2. `POST /api/artifacts?sessionId=...` multipart 单文件上传；accountId 来自认证上下文。失败重传可带 retryId，仍用原 Key。
3. `GET /api/asset-sessions/:id/assets?date=...` 先验账号＋workspace＋业务会话，再查数据库，不将任意 ListObjects 暴露给前端。
4. `GET /api/artifacts/:id` 每次鉴权后根据保存的 objectKey 读取 MinIO；支持单段 `Range`、206、Content-Range、Accept-Ranges、下载模式。未登录、越权、未 ready 均拒绝。
5. `POST /api/artifacts/:id/retry` 只重试归档；`POST .../reconcile` 核对已有对象与完整校验值、恢复状态；`POST .../thumbnail` 生成缩略图；`DELETE .../:id` 受控删除。

当前选择同源后端代理，不签发 GET URL，不配置桶 CORS，不用跨协议媒体链接。退出／撤销后新的读取与 Range 请求重新鉴权；已送达浏览器的字节无法撤回，单个已经开始的响应不承诺即时中断。预签名 5 分钟／过期测试对本实现 N/A，不宣称预签名有即时撤销能力。若未来加入预签名，须正确对外 HTTPS 端点、短 TTL、禁止普通日志持久化完整 URL，并另外实现续期授权。

## 状态、恢复与受控缓存

正常流程：创建 pending 记录和固定 Key → uploading → 流式写受控临时文件 → 完整 SHA-256／类型／大小校验 → 账号容量事务校验 → 流式分片上传 MinIO → HEAD 核对 → ready。分片为 5 MiB、并发 2，失败尝试终止本次分片，不把整个视频加载进内存。默认每文件最多 256 MiB、单请求 1 文件；`ASSET_ACCOUNT_MAX_BYTES` 默认限制每个内部账号的 ready＋uploading 资产总量为 10 GiB。并发上传通过锁定内部账号记录串行核算，超限在写 MinIO 前拒绝。

临时文件在 ASSET_DIRECTORY/temporary 内按服务端资产 ID 命名，文件 0600、目录 0700；上传成功删除该临时副本。失败副本是恢复缓存，不是正式存储，也不会被媒体读取接口当成成功资产。完整缓存才保存 size/SHA-256；重试先验完整性，不能上传半截结果。用户上传失败为 upload_failed，模型生成结果归档失败为 archive_failed；MinIO 缺配置／超时为明确错误，无静默本地回退。

MySQL 与 MinIO 不存在跨系统事务。对象上传成功而 ready 更新失败时，用已保存 Key、大小、SHA-256 做受控核对；不能只信 ETag。uploading 10 分钟内不接管，防止抢占在途写入。删除先 deleting，成功再软删，失败 delete_failed 可恢复。无记录的外部孤儿对象不自动扫描／删除；运维先比对授权前缀清单，再逐对象确认。没有清桶、通配删除、全局生命周期配置。

Worker 收到临时结果 URL 后尽快归档，下载采用固定 DNS 地址连接、逐跳重定向校验、协议／内网过滤、超时和尺寸限制。URL 加密存入 remoteSource，仅用于恢复，不进入普通日志或前端；不能获得的远程结果不会成为可播放资产。生成成功与归档失败分开反馈，归档 retry 不产生新模型请求。服务在获取可检测内容之前完全失去结果来源的情况需要人工核对上游结果，不能自动再次生成。

## 旧本地资产与备份

`pnpm exec tsx scripts/asset-inventory.ts --test`／不带参数检查开发环境，生成 `output/storage/legacy-inventory-*.json`。只读清点旧记录、文件存在、SHA-256、图片解码和能够证明的归属候选；不自动迁移、删除或修复历史文件。

迁移须用户确认清单后进行：备份原记录与文件 → 确认内部账号及持久会话 → 按原创建时上海日期生成 Key → 上传并回读 SHA-256 → 更新同一条记录 → 保留原文件供回退。缺归属、损坏、缺文件条目单独阻塞，不猜归属或声称成功。回退恢复原记录的 legacy_local 标识和备份引用，不自动删除 MinIO 副本。当前旧归属缺失记录不会公开给任意账号。

**新版限制：现有 `pnpm backup` 是旧 20 表及 `artifacts` 资产格式，不能作为当前公共目录、参数、Agent、租户和沙箱的完整迁移备份证据。当前 schema 超出其覆盖范围，脚本会在连接数据库之前拒绝，不输出“备份完成”或恢复 PASS。** 另有数据库表／对象存储域清单检查防止未知表被静默忽略。详见 [备份安全边界](agent-studio/implementation/BACKUP-SAFETY.md)。

旧实现曾在 MySQL 一致性快照下读取白名单表，从 `artifacts` 的 Key 流式备份 MinIO 并核对 SHA-256；它不构成全库或全部私有对象备份，更不是跨系统原子快照。新版本迁移前需要独立完成 MySQL 全库一致性备份、MinIO 全部私有对象及密钥恢复核验；本轮没有扩写或宣称验证过新的备份框架。

## 验证边界

原 TEST-PLAN 80 项不变，新增 STO-01…STO-14；结果以时间戳报告为准。真实 MinIO 联调不等于真实模型 API 联调；后者仍需 Key、模型、调用次数和费用授权。生产 HTTPS、专用应用凭据、失败恢复缓存总量／保留期限及视频封面等未完成事项需明确列入验收报告。
