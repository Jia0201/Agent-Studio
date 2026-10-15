# 字段说明

| 字段 | 类型 | 必填 | 含义 |
| --- | --- | --- | --- |
| order_id | string | 是 | 已授权的订单标识 |
| status | string | 是 | 来源返回的原始状态，不自行推断 |
| source | string | 是 | 数据来源 |
| updated_at | string / null | 否 | 来源提供的更新时间 |
| mock | boolean | 否 | 是否为模拟数据 |

缺失字段应返回错误；不得根据时间、描述或金额自行生成状态。
