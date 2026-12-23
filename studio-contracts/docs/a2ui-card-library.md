# 卡片库、草稿和空间发布

根路径为 `/api/studio/a2ui/cards`。用户、空间和租户仅由当前登录会话决定。管理视图只返回自己的工作稿和当前空间内其他成员已发布的卡片。跨空间、跨租户或其他成员未发布的卡片不可读取。其他成员可以复制已发布内容创建自己的草稿，不能改写原件。

| 方法 | 请求 | 返回 |
|---|---|---|
| GET 根路径 | 可选 page 从 1 开始，pageSize 为 1 至 100，默认 12，search 按名称字面子串匹配，category 按分类，status 取 draft、published、modified。省略筛选表示全部 | 分页时返回 items、page、pageSize、total。无参数兼容既有列表。按最近修改时间倒序 |
| GET 根路径 | publishedOnly=true | 智能体挂载可用的本空间发布快照列表，未重新发布的编辑不影响该列表 |
| GET /{id} | 卡片 ID | 本人工作稿或可读的已发布快照 |
| POST 根路径 | 设计文档与 Idempotency-Key | 创建本人草稿 |
| PATCH /{id} | 文档、If-Match 当前修订号及 Idempotency-Key | 保存工作稿，不替换上次发布的内容 |
| POST /{id}/publish | 无请求体，单个 If-Match 当前修订号和 Idempotency-Key | 发布这份已保存的工作稿，返回新修订。发布前版本冲突时需刷新确认 |
| DELETE /{id} | 卡片 ID | 所有者删除，后续不能再选择和引用 |

记录沿用 id、revision、versionId、document、createdAt、updatedAt，增加 canEdit、status、publishedRevision、publishedVersionId、publishedAt。draft 为未发布，published 为已发布，modified 为发布后又有新草稿。其他成员只能读取 published 及该修订对应的名称、分类、正文、版本和时间，搜索、统计与分页也遵守该范围。旧卡片在用户明确发布前不对其他成员开放。

## 合成示例

同一空间内，甲创建「华东销量」得到修订 1。此时乙按名称搜索，items 为空，total 为 0。

- 甲携带当前修订和独立请求键发布修订 1。返回修订 2，status 为 published，publishedRevision 为 2。相同请求键和相同参数重试返回原结果。
- 甲用修订 2 把标题改为「区域销量」，保存得到修订 3。甲取到 modified 和 publishedRevision 2。乙按「华东销量」搜索仍得到修订 2，canEdit 为 false。乙按「区域销量」搜索无结果。甲和乙在智能体选择器中都得到修订 2。
- 甲用新的请求键和过期的修订 2 尝试发布时，服务返回 409。乙不能发布甲的草稿。其他空间即使知道卡片 ID 也只能得到 404。
- 名称搜索最多 64 字符。请求 page=0、pageSize=101、status=private、publishedOnly=false 或未知参数时，服务返回 400 INVALID_CARD_QUERY。
