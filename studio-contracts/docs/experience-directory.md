# AI 对话首页与智能体验列表

智能体验新会话的 `sessionId` 使用执行网关返回的 `exec_` 加 32 位小写十六进制字符。已有 UUID 会话继续使用原标识。历史列表、详情、发送回执、事件、附件及预览窗口消息共用该标识。体验、首页、文件与运行标识的校验规则不变。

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

## 智能体验的预览对话记录

工作台通过 `GET /api/studio/experiences/{id}/preview/sessions?page=1&pageSize=12` 读取当前体验的对话。只计入当前租户、空间和所有者的预览身份已绑定的会话，按创建时间倒序、绑定 ID 升序分页。访客及未完成绑定的记录不参与计数。

传入 `page` 或 `pageSize` 时，另一项默认值和两项范围沿用主列表。响应为 [previewPage](../schemas/experience-directory.v1.schema.json)，包含 `total`、`page`、`pageSize` 和 `items`。越过末页时保留总数。无参数的旧入口继续只返回 `items`，最多 100 条。非法页码或每页数量返回 HTTP 400 `INVALID_EXPERIENCE_PAGE`，未知字段返回 `INVALID_QUERY`，重复字段返回 `DUPLICATE_QUERY_PARAMETER`。

在该路径后追加 `/{sessionId}` 读取固定版本的对话详情。管理端 `runs[]` 的 `traceId` 与观测中心使用同一生成规则，仅在具备有效运行标识时返回。该字段用于定位，不能证明观测服务已收录。执行状态沿用 `status`，`hasActions` 表示本轮出现过工具、技能或确认等动作。有有效起止时间才返回 `durationMs`。详情不接受分页参数。消费端 H5 不增加管理字段。参见 [previewQuery、previewPage 和 previewRun 样例](../fixtures/experience-directory-v1.json)。
