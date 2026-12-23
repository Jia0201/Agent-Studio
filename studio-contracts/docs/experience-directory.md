# AI 对话首页与智能体验列表

两处列表从工作台会话取得租户、空间及当前用户。先按可见范围、关键词和状态筛选，再返回匹配总数和请求页。超出末页时 `items` 为空，`total` 仍为匹配总数。

| GET 路径 | 搜索范围 | `status` 可选值 | 响应 |
|---|---|---|---|
| `/api/studio/design-documents?kind=mobile_home&scope=custom` | 自定义首页的名称、首屏欢迎语、风格名称 | `all`、`draft`、`published` | [homePage](../schemas/experience-directory.v1.schema.json) |
| `/api/studio/experiences` | 体验名称 | `all`、`draft`、`published`、`offline` | [体验分页与操作能力](../schemas/experience-page.schema.json) |

两处都可追加 `search`（默认空，最长 120 字符）、`status`（默认 `all`）、`page`（1 至 100000，默认 1）、`pageSize`（1 至 100，默认 12，工作台可选 12、24、48）。页码和每页数量使用十进制正整数。[共享正反例](../fixtures/experience-directory-v1.json)使用解析后的数值。

响应中的 `items`、`total`、`page`、`pageSize` 只描述当前列表。自定义首页另返回 `templateCount`，表示同一用户当前空间内的内置模板数量，独立于关键词和状态。首页每项的 `document` 沿用[首页文档合同](../schemas/legacy-mobile-home.schema.json)。原 `GET /api/studio/design-documents?kind=mobile_home` 继续返回含模板的完整列表。

| HTTP 400 | 自定义首页 | 智能体验 |
|---|---|---|
| 非法筛选值或未知查询字段 | `INVALID_MOBILE_HOME_QUERY` | `INVALID_EXPERIENCE_QUERY` |
| 页码、每页数量非法或搜索词超限 | `INVALID_MOBILE_HOME_PAGE` | `INVALID_EXPERIENCE_PAGE` |
