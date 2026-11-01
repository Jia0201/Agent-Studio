# WP-02 Agent 资产领域服务合同

合同版本：`agent-asset/0.1.0`。实现入口：`packages/domain/agent-asset-service.ts`、`agent-assets.ts`、`agent-asset-content.ts`。本批使用可注入 Repository/Storage 和 Mock 验证，未连接 MySQL/MinIO，未修改旧媒体 API。

## 服务 API

| 方法 | 语义 |
|---|---|
| `reserve(access,input)` | 校验 grant、workspace/owner、purpose、MIME、预期大小和稳定幂等身份；只建立意图，不写对象 |
| `upload(access,intentId,bytes)` | 事务 claim 后做内容级校验并写对象；对象成功但 DB 记录失败返回 `PERSISTENCE_PENDING`，不伪装失败后重新生成 |
| `finalize(access,receipt)` | 用 request/content hash 幂等转 ready；重复相同 finalize 返回原资产，异内容冲突 |
| `reconcile(access,intentId)` | 读取已存在对象，重新验证类型、大小、内容和 hash，再补齐 DB ready；不触发模型/工具生产操作 |
| `read(access,intentId,range?)` | 仅当前 owner、有效 grant、ready 资产可读；对象位置由 Repository 返回，不接受客户端 objectKey |
| `delete(access,intentId)` | Repository 事务锁 intent/artifact 并检查活动引用/保留期后 claim；外部删除成功再完成 DB，失败保留可恢复状态 |

WP-03 内部接口可直接围绕以上方法封装，但必须从内部身份解析 `AgentAssetAccess`，不得把 body 中的 owner/grant 当真。错误至少映射：403 grant、404 scope 隐藏、409 幂等/状态竞争、503 `PERSISTENCE_PENDING`。

## Repository 事务义务

`claim/finalize/delete` 不是普通 CRUD：实现必须锁定 intent 与 `artifacts`，核对 workspace、owner、grant revision、状态及 request hash 后条件更新。挂引用与删除采用同一锁顺序；`claimDelete` 同事务检查所有活动 `agent_asset_links` 与 `retention_until`。对象存储调用永远在事务外。

对象写成功但 DB 失败时，intent 保持 `uploading`，由 `reconcile` 读取并校验真实对象后恢复。对象删除成功但 DB 完成失败时，删除状态保持可对账；不得用 DROP 记录或重新执行生产模型来“修复”。

## 内容安全

- JSON：严格 UTF-8，可解析，顶层为对象/数组。
- JSONL：严格 UTF-8，最多 100000 条，单行不超过 1 MiB，每行是 JSON 对象/数组。
- Markdown/文本：严格 UTF-8、拒绝 NUL；读取策略仍是安全文本/attachment，不可同源执行 HTML。
- Checkpoint：JSON 且包含 `schemaVersion` 与 `safe_boundary|diagnostic_only`，禁止 pickle/任意对象反序列化。
- Skill ZIP：禁止分卷、ZIP64、加密、软链接、绝对路径、反斜杠、`.`/`..`、重复路径和不支持压缩算法；最多 256 项、单项解压 8 MiB、总解压 64 MiB、异常压缩比拒绝；中央目录与本地头路径/方法一致；根目录必须有非空 `SKILL.md`。校验不等于安装或执行 Skill。

## 验证状态

- Mock unit/contract：PASS，覆盖完整闭环、重复 finalize、对象成功/DB 失败恢复、幂等冲突、错误 MIME、跨 owner、活动引用/保留期、删除竞争、路径穿越、软链接和压缩炸弹。
- 真实 MySQL/MinIO：NOT RUN。
- 旧图片/视频/头像回归：本批未改旧入口；完整回归由 WP-12 执行，当前 NOT RUN。
