# 模型管理分页

`GET /api/deployments` 无参数时继续返回原有数组。带查询参数时返回分页对象，例如
`GET /api/deployments?page=1&pageSize=12&search=&capability=`。

| 参数 | 规则 |
| --- | --- |
| page | 正整数，1 至 100000，默认 1 |
| pageSize | 默认 12，可选 12、24、48。旧请求仍可使用 10、20、50、100 |
| search | 最多 120 个字符，去首尾空白后按名称、模型 ID、厂商名称和生效地址进行不区分大小写的字面子串匹配。也匹配英文能力名和中文别名（向量、重排等），能力匹配忽略空格和常用分隔符。空串不过滤 |
| capability | 空串表示全部，可选 chat、image、image-edit、video、tts、embedding、rerank、decision。tts 同时匹配 asr |

只列出当前会话在当前租户、空间下的本人配置，保留不可用的模型。先筛选，再把符合条件的个人默认模型置顶，其余按创建时间、ID 升序排列。响应包含原有脱敏模型对象组成的 `items`、筛选后的总数 `total`、`page` 和 `pageSize`。超出末页时保留总数和请求页码，`items` 为空。

模型管理界面的新增和编辑接口接受可选整数 `contextWindow`，单位为 Token。目录中的对应字段为 `config.contextWindow`。未填写时不会按模型名称猜测容量。编辑时传 `null` 清除已有容量，省略则沿用同一型号和线路的配置。生效范围见[固定模型配置](internal-model-pin.md)。

未知字段、无效页码、每页数量或筛选条件返回 HTTP 400 和 `INVALID_DEPLOYMENT_LIST_QUERY`。请求结构在解析数值后按 `deployment-directory.v1.schema.json` 校验。分页响应沿用已有模型扩展字段，禁止返回密钥。
