# 卡片设计助手

工作台在同一登录会话内访问 `/api/studio/a2ui/cards/generate`。每次调用只带一个 `Idempotency-Key`，沿用平台请求键格式。请求的用户、租户、空间和助手身份由服务端确定。响应禁止缓存（`no-store`）。

| 方法 | 输入 | 结果 |
|---|---|---|
| POST | [生成请求](../schemas/a2ui-card-generation.v1.schema.json)和平台写请求头 | 返回候选 `a2uiJsonl` 和 `allowedComponents`。不回传原始模型回复，不自动保存 |
| GET | 原请求键，无请求体 | 只读已存在的回执。成功时数据与原响应一致，无回执返回 404 `A2UI_GENERATION_NOT_FOUND`，未确认返回 409 `BUILDER_DELIVERY_RESULT_UNKNOWN`，已知失败返回原错误 |

[请求正反例](../fixtures/a2ui-card-generation.json)覆盖首次生成、修改和非法参数。首次只需可用的 `deploymentId` 和场景 `scenario`。可带脱敏的 `sampleData`，上限 32 KiB。修改时发送当前候选 `currentJsonl` 和可选指令 `instruction`。一次修改是独立请求，带新的请求键。相同键与不同内容返回 409 `IDEMPOTENCY_CONFLICT`。结果未知时只读核对，未查到回执不代表模型一定没有执行。

## 设计数据

`design` 只对这一张卡生效。显式要求优先于模型输出，模型未调整的项沿用原稿。渲染器识别 `createSurface.metadata.extensions.studioCard`。主体使用 [A2UI v1 Basic Catalog](https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json) 中空间已启用的组件。以下字段是 Studio 的单卡设计扩展。

| 字段 | 取值 |
|---|---|
| primaryColor、accentColor | 可选，六位十六进制颜色。未指定主色时工作台采用空间主题，H5 采用端内默认值 |
| layout | stack 纵向、metrics 多指标或 split 双栏 |
| leftPercent | 仅 split，可取 30、40、50、60、70，默认 50。对应数据 Row 内两个 Column 的 weight |
| visual | delivery 配送、receipt 凭证、trend 趋势、spotlight 聚焦、calendar 日程、ticket 票券、profile 名片、progress 进度、bars 柱图、notice 提醒或 plain 简洁。旧卡无此字段时保留原有展示 |

卡头通过同一 Surface 的 `/studioVisual` 数据路径更新。文案均为普通文本。所有插画在两端由本地代码绘制，模型不提供可执行界面代码。

| 数据项 | 约束 |
|---|---|
| label、value、detail | 依次为短标题、重点内容和说明。长度上限分别为 24、40、60 个字符。value 也可为有限数字 |
| steps、activeStep | 配送和进度使用 2 至 5 个步骤，每项最多 8 个字符。当前步骤从 0 计数。未指定当前步骤时，配送隐藏步骤，进度以编号显示各节点 |
| series、captions | 趋势和柱图使用 2 至 32 个有限数值。可附等长标签数组，每项最多 16 个字符。无序列不绘制图表 |

无效的配色、卡头或设计数据返回 `INVALID_A2UI_DESIGN`。没有可分栏的数据行返回 `INVALID_A2UI_SPLIT`。完整组件树缺少根组件、存在环、悬空引用或未启用组件时，候选不能替换原稿。生成后需明确创建或保存个人草稿，随后可按[卡片库接口](a2ui-card-library.md)发布到当前空间。
