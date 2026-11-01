# AI Studio V1 安全审查

首次审查：2026-09-09；配额增量复核：2026-09-12。审查方式：只读代码追踪、现有自动化证据核对、实际私密值扫描与无网络合成输入检查；本审查未执行真实收费厂商调用，也未修改桶策略、服务器用户或生命周期。

## 结论

在本次审查范围内，未确认新的严重或高风险越权、内网 SSRF 或明文应用密钥泄漏。仍有下列中风险问题和上线前条件，不能把测试通过理解为“绝无漏洞”。整体状态为**有条件通过开发／测试环境审查，不等于批准生产上线**。

使用了 `/Users/ahs/.agents/skills/security-best-practices` Skill，并完整阅读 React 与通用浏览器安全引用。该 Skill 没有 Fastify 专用引用；后端结论依据当前实现的数据流、权限边界及本项目测试证据，不套用 Express 专有行为。

## 待处理发现

### SEC-01｜原中风险，代码复核已关闭：资产恢复与失败回调的并发状态覆盖

- 位置：[assets.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/assets.ts:32)、第 79、91–109、114–116 行。
- 首次发现：`reconcile()` 的长时间对象校验后无条件写入状态。主代理已补上原状态及 `deletedAt IS NULL` 的 CAS，复核确认直接覆盖删除状态的原路径已修复。
- 二次修复：`archiveFailed()` 仅允许未删除的 pending 转 archive_failed；上传失败仅允许未删除的 uploading 转失败；删除领取拒绝已有 deleting，成功／失败都仅更新未删除的 deleting。此前失败回调可覆盖 deleting 再放行并发上传的路径已被封住。
- 影响：同一账号并发恢复／删除时可能造成不可用资产或伪 ready；`record()` 仍检查账号、工作空间及未删除标志，因此**不是已证明的跨账号访问**。
- 删除成功写库报错的专项复核：若 UPDATE 已提交，状态为 deleted 且 deletedAt 非空，随后的 catch 谓词不匹配，不能改回 delete_failed；若 UPDATE 未提交而仍为 deleting，转 delete_failed 保留恢复入口是合理的。若数据库持续不可用，保留 deleting 的恢复限制另见 SEC-04。
- 验证状态：已确认原始覆盖路径在当前代码被封住；这是代码复核关闭，不是声明所有并发故障测试已通过。新增 reconcile CAS 测试位于 `tests/integration/storage.test.ts`，最终执行证据由全量回归补齐；本轮没有向共享服务注入额外状态故障。

### SEC-02｜原中风险，已修复复核：常用签名 URL 脱敏覆盖不完整

- 位置：[security.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/security.ts:15)、[model-executor/index.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/model-executor/index.ts:95)、[engine.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/worker/engine.ts:55)。
- 原始证据：字符串规则曾不覆盖常见短参数 `sig`。无网络合成检查 `redact({url:'https://example.invalid/file?sig=TEST_SIGNATURE_ONLY&se=2030-01-01'})` 曾返回 `syntheticSignatureRetained=true`；该值完全是测试标记，不是真实签名。
- 影响：若厂商视频结果 JSON 附带此类短期签名 URL，完整结果会进入数据库、调试信息与运行导出文件。访问仍受运行归属校验，但导出可能持久携带有效期内可用的媒体访问凭证。实际私密值扫描只检查已知本机秘密，不能发现所有新生成的上游签名。
- 修复：主代理已补 `sig`、`Signature`、`X-Goog-Signature`、`X-Goog-Credential` 查询参数及 `sig` 对象字段，保留已有 AWS 签名规则。
- 复核：本轮执行 6 个断言（上述常用签名查询、AWS 查询、对象字段），均未保留合成标记，普通 `safe=1` 查询保留；命令退出码 0，输出 `status=PASS,cases=6`。原始合成复现现已不能成立；最终全量回归见总报告。
- 残留边界：这不是任意厂商、编码变体与未来签名格式均已覆盖的保证；建议逐协议维护签名 URL 测试，长期采用专门媒体 URL 结构。未出现已知真实签名泄漏证据，未测试真实收费厂商。

### SEC-03｜部分关闭：正式资产配额已完成代码复核，缓存与并发限制仍为中风险

- 位置：[assets.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/assets.ts:73)、[env.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/env.ts:21)、上传与 reconcile 转 ready 路径。
- 已实现：默认 10 GiB、可配置 `ASSET_ACCOUNT_MAX_BYTES`；完整缓存后、MinIO 写入前锁账号 users 行，汇总同账号未删除的 ready 与 uploading，排除当前记录后加本次实际 size。允许时保留 uploading 占用额度；超额时在同一事务保存完整 size/hash 并转归档／上传失败，提交后才抛错，因此不会丢失已验证的完整恢复缓存。
- 恢复路径已修复：reconcile 读回并校验对象后，在同一账号锁事务内汇总“其他 ready／uploading + 当前恢复资产 size”，超额抛出而不转 ready；排除当前避免 stale uploading 重复计数。原先恢复绕过配额与超额回滚缓存元数据两个缺陷已完成代码复核关闭。`retryCached()` 仍校验完整 size/hash 并沿用原 assetId，释放容量后可只恢复归档；Worker execute 与视频 poll 均把配额／存储拒绝区分为生成成功、归档失败。视频 poll 此分支写入 succeeded 后返回，不继续自动查单、下载或生成，后续由独立资产归档重试恢复。
- 仍开放：失败缓存总量、并发上传数量、缓存保留上限与账号上传频率限制未实现。缓存为 0600、目录为 0700，成功后删除，但这些权限不能防止已登录账号或持续存储故障耗尽临时磁盘。
- 建议：继续增加并发限额、受控缓存容量阈值和清理清单。共享桶策略、生命周期及批量删除仍需授权。配额只覆盖当前 ready／uploading 记录，不声称限制失败孤儿对象、软删除尚未落地的对象或所有历史桶占用。
- 验证状态：2026-09-12 只读代码复核；证据见 [配额复核记录](/Users/ahs/project/Agents/AI-Studio/studio/output/security/asset-quota-review-20260912.json)。未进行磁盘耗尽或大量对象写入试验，配额并发和恢复的动态 PASS 仍需最终回归证据。

### SEC-04｜原中风险，代码复核已关闭：进程崩溃留下 deleting 的恢复入口

- 位置：[assets.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/assets.ts:95)、`finishDelete()` 与 `delete()`。
- 原始影响：进程在写入 deleting 后、完成／失败状态写回前退出，重试删除与核对均返回 409，缺少自助恢复。
- 修复复核：删除领取更新 updatedAt；10 分钟内的 deleting 不允许恢复，过期后 reconcile 对数据库保存的同一 objectKey 调用 `finishDelete()` 继续幂等删除，终态仍有 CAS／未删除条件。删除失败由 delete_failed 正常重新领取。未绑定 objectKey 的远程归档意图也会先进入删除恢复分支，不再被对象位置检查阻挡。
- 并发边界：过期 deleting 的两个恢复请求可能重复执行同 Key DeleteObject，但不能产生新对象或领取上传；一个完成后另一个 CAS 不匹配，catch 也不能将 deleted 降级。这里保证的是删除对象操作幂等和终态保护，不宣称只发生一次 S3 请求。
- 验证状态：原缺失恢复入口已由代码修复复核；真实中断／过期恢复测试执行证据仍由最终回归补齐，不以常规删除成功测试代替。

## 已核对的安全控制与证据

| 边界 | 当前实现 | 证据与限制 |
|---|---|---|
| 密码与会话 | Argon2id；Cookie `HttpOnly`、`SameSite=Strict`；令牌仅保存 HMAC；30 分钟闲置和 24 小时绝对期限；生产 Cookie Secure | [auth.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/auth.ts:14)，集成 AUTH-02/03/05/06 已通过 |
| CSRF 与管理员权限 | 非安全方法要求固定 Origin 和自定义头；凭据／厂商／模型管理后端检查管理员 | [auth.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/auth.ts:33)，[server.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/server.ts:39) |
| 运行与资产隔离 | 运行预处理同时校验账号和工作空间；资产再校验持久业务会话归属，浏览器不能提交任意 objectKey | [server.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/server.ts:31)，[assets.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/assets.ts:22)；集成 STO-03/04/05/13 已通过 |
| SSRF | HTTPS 公网地址检查、拒绝内网／保留地址、DNS 解析结果固定；资产重定向每跳重查，带鉴权调用不跟随重定向 | [network.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/model-executor/network.ts:9)；契约 ASSET-02 与集成 STO-11 已通过。唯一 HTTP Mock 例外限定 `127.0.0.1:4319`，生产禁止 Mock |
| 密钥存储与流脱敏 | AES-256-GCM 随机 IV；API 仅返回掩码；流分片延迟尾部防止跨分片密钥先泄漏 | [security.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/security.ts:9)，第 26 行；单元 KEY-02/DEBUG-03 跨分片用例已通过；签名 URL 残留见 SEC-02 |
| 重复收费边界 | SQL 幂等键、账号复核、Attempt 领取和租约；未知提交不自动重发；视频保留上游 ID 后仅查单；资产归档独立重试 | [service.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/service.ts:29)，[engine.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/worker/engine.ts:30)；集成 CHAT-04、VID-02、JOB-02/03、ASSET-03 已通过。人工视频关联仍依赖管理员核验厂商归属证据，不能声称 SDK 已证明归属 |
| MinIO 恢复与数据真实性 | 先完整受控缓存、SHA-256、实际 MIME 检测；对象实际大小／类型核对后才 ready；失败不回退本地正式存储 | [assets.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/assets.ts:45)；集成 STO-01/07/09/10/12/14 已通过。初次上传不执行完整音视频解码／恶意内容扫描；文件魔数不是恶意内容检测保证 |
| 读取撤销与 Range | 后端逐次认证代理，不签发永久或短期直读地址；支持单段 Range | [server.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/server.ts:70)，[storage.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/storage.ts:28)；STO-06/08 已通过。已开始的媒体响应不因退出即时中断；新请求会拒绝。SSE 重新核验周期最多约 10 秒 |
| 浏览器执行边界 | React 文本插值，无发现 `dangerouslySetInnerHTML`／`eval`／Web Storage 会话令牌；正式页面 CSP 限同源脚本与媒体；图片只允许 PNG/JPEG/WebP | [server.ts](/Users/ahs/project/Agents/AI-Studio/studio/apps/api/server.ts:28)，[workbench.tsx](/Users/ahs/project/Agents/AI-Studio/studio/apps/web/src/workbench.tsx:35)；本项为代码检查，不替代浏览器与部署响应头回归 |

## 本轮执行证据

- `pnpm exec tsx scripts/security-scan.ts`：退出码 0；[扫描报告](/Users/ahs/project/Agents/AI-Studio/studio/output/security/secrets-2026-09-09T13-30-37-388Z.json) 记录 PASS，180 个文件、6 份解压 Trace，两份私密环境配置权限均为 0600，无私密值命中。扫描包含源码、构建、文档和测试输出；不扫描私密原件／备份，不提供图片 OCR 或未知厂商秘密保证。
- [集成测试记录](/Users/ahs/project/Agents/AI-Studio/studio/output/integration/2026-09-09T13-28-54-348Z/results.json)：55 项通过、0 项失败；真实 MySQL、Redis、MinIO 与本地 Mock 厂商。MinIO 仅操作本轮授权测试账号前缀和明确创建对象。
- [契约第三轮记录](/Users/ahs/project/Agents/AI-Studio/studio/output/vitest/final-contract-20260909-r3.json)：36 项通过、0 项失败；不代表 LIVE 厂商验证。
- [单元第三轮记录](/Users/ahs/project/Agents/AI-Studio/studio/output/vitest/unit-run-3.json)：用于核对加密、脱敏、协议边界与命名空间测试；最终全量三轮结果以总验收报告为准。
- [已有依赖审计记录](/Users/ahs/project/Agents/AI-Studio/studio/output/verification/2026-09-08T15-48-27-918Z/audit.log)：报告 `No known vulnerabilities found`。这是该次依赖审计快照，不保证未来公告或供应链安全。

## 生产前条件与审查边界

1. 当前远端 MySQL／Redis 非 TLS 开发连接及 MinIO HTTP 是用户明确批准的开发／测试配置，不误报为未授权行为。[env.ts](/Users/ahs/project/Agents/AI-Studio/studio/packages/domain/env.ts:27) 禁止把相关明文例外带入生产；生产 TLS、代理、证书和网络准入仍需部署环境实际验证。
2. 当前 MinIO 受限联调使用用户提供账号；不擅自创建专用身份或修改全局策略。生产前应切换仅限 `studio` 桶所需环境前缀的专用应用凭据，并实际验证其权限不能访问其他环境。应用代码前缀检查不能代替服务端 IAM。
3. 现有 STO-05 自动化只验证未登录的应用 API 被拒绝，尚未证明匿名直连 S3 桶／对象被拒绝；该细项为 NOT RUN。本审查没有取得完整服务器配置，不能保证所有历史对象、策略与未来配置持续私有。
4. 真实厂商密钥、调用次数及费用授权尚缺，LIVE 验证为 BLOCKED；Mock 成功不能证明真实厂商安全行为、取消语义或收费行为。
5. 旧本地资产未自动删除或迁移；恢复、孤儿核对和清理仍按清单及授权执行。没有进行渗透扫描、生产负载攻击、凭据轮换演练或全局存储策略变更。

本文件只报告审查与证据，不授权外部发布或声明整套 V1 已验收完成。
