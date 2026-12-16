# 可观测告警接口 v1

使用观测服务的 MySQL 后端，所有接口要求当前租户、空间的 admin 权限。请求不能指定租户、空间、操作人或外部通知地址。站内通知是该空间管理员共享的告警收件箱。告警保留规则修订、异常标识、关联 Trace 和级别，不复制输入输出、凭据、工具参数或异常原文。告警历史可在采集明细归档后查阅。

[请求合同](../schemas/observability-alert.v1.schema.json)与[兼容样例](../fixtures/observability-alert.json)将路径变量和请求体组合验证。调用 HTTP 时仅发送 body 对象，kind 或 alert_id 位于路径。所有雪花 ID 均以十进制字符串返回，时间为毫秒。

| 操作 | 接口 | 结果 |
|---|---|---|
| 保存规则 | PUT /v1/alerts/rules/{kind} | 同空间每种异常限一条。首次 expected_version 为 0，此后使用当前版本。返回 id、kind、version、enabled 和 min_severity |
| 规则列表 | GET /v1/alerts/rules | 返回 items，包含启用及停用规则 |
| 处理 | PUT /v1/alerts/{alert_id}/status | open → acknowledged → closed。按序确认再关闭，返回 id、status 和 version |
| 告警列表 | GET /v1/alerts | 可选 status、kind |
| 站内通知 | GET /v1/alerts/notifications | 可选 status。每条通知关联 alert_id 和最新状态 |
| 操作历史 | GET /v1/alerts/history | 可选 alert_id 或 kind，查询规则修订、触发、确认与关闭的操作人和时间 |

告警、通知与历史列表按 ID 降序，limit 默认为 50，最大 200，下一页传回 before_id。响应含 items 和 next_before_id，末页为 null。规则等级依次为 info、warning、critical，只有开启且达到最低等级的新匹配才会触发；修改规则不会补发历史或关闭已有告警。重复采集同一异常不会重复触发，也不会重开已关闭告警。系统不会向站外发送通知。

规则写入幂等键为租户、空间、kind 和目标版本。处理幂等键为租户、空间、alert_id 和目标状态。同一操作者重复提交相同内容返回原版本回执。其他操作者或内容冲突、版本过期、越级关闭返回 409。不可见告警返回 404。参数错误返回 422。网络中断后先查历史确认结果。
