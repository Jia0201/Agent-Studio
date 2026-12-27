# 卡片设计助手

工作台在同一登录会话内访问 `/api/studio/a2ui/cards/generate`。每次调用只带一个 `Idempotency-Key`，沿用平台请求键格式。请求的用户、租户、空间和助手身份由服务端确定。响应禁止缓存（`no-store`）。

| 方法 | 输入 | 结果 |
|---|---|---|
| POST | [生成请求](../schemas/a2ui-card-generation.v1.schema.json)和平台写请求头 | 返回候选 `a2uiJsonl` 和 `allowedComponents`，或仅供沟通的 `reply`。两种结果都可附带 `agentSteps`，不自动保存 |
| GET | 原请求键，无请求体 | 只读已存在的回执。成功时数据与原响应一致，无回执返回 404 `A2UI_GENERATION_NOT_FOUND`，未确认返回 409 `BUILDER_DELIVERY_RESULT_UNKNOWN`，已知失败返回原错误 |

[请求正反例](../fixtures/a2ui-card-generation.json)覆盖首次生成、修改和非法参数。首次只需可用的 `deploymentId` 和场景 `scenario`。可带脱敏的 `sampleData`，上限 32 KiB。修改时发送当前候选 `currentJsonl` 和可选指令 `instruction`。一次修改是独立请求，带新的请求键。相同键与不同内容返回 409 `IDEMPOTENCY_CONFLICT`。结果未知时只读核对，未查到回执不代表模型一定没有执行。

`conversationId` 是可选 UUID，在同一个卡片编辑器内由首次发送生成。追问、答复、修改和恢复旧版后继续编辑沿用同一 ID，各轮的 `Idempotency-Key` 独立。重新打开编辑器、切换卡片、用户、空间或改用其他模型发起设计会生成新的 ID。不能指定底座会话 ID。业务对话 ID 仅用于服务端绑定，不进入模型输入、草稿或发布内容。

## 执行网关

首次生成和继续调整均通过平台 Agent 执行网关使用内置卡片设计助手。传入 `conversationId` 时，统一运行时在当前用户和空间下为此对话创建并绑定私有会话，后续轮次复用同一底座会话。保留成功的内部回执使用 `session_retained`。兼容未传对话 ID 的单次请求，按原请求键去重，执行后清理并记录 `sandbox_closed`。两者互斥，均不作为工具事件返回。支持网关的 `execution` 和 `required` 两种隔离级别。请求不能指定运行地址或切换到直连模式。

平台执行服务按[执行网关事件推送协议](gateway-event-socket.md)提交并订阅本轮事件，连接中断只恢复订阅。回执的 `agentSteps` 沿用[创建助手步骤](../schemas/agent-builder.v1.schema.json)的 `agentStep` 定义，卡片工具限 `load_skill_through_path`。仅展示本轮实际发生的模型和工具步骤。原始事件、工具参数和结果正文不返回，旧回执缺少该字段时不推断步骤。

设计助手自主判断是否需要先讨论或追问。[对话结果](../fixtures/a2ui-card-dialogue.json)只允许 1 至 500 字的纯文本 `reply`，模型不能同时指定卡片或执行步骤。编辑器保留原稿、样例和参考图，不增加卡片版本。下一轮沿用当前设计和待澄清的对话，历史消息仅作上下文，不可授权操作。保存及发布时不带对话或步骤。

未配置网关、配置为 `off`、缺少 WebSocket 事件端口或网关在派发前不可用时，返回 HTTP 503 `BUILDER_RUNTIME_UNAVAILABLE`。要求独立会话沙箱但无法满足时返回 HTTP 503 `BUILDER_SESSION_SANDBOX_UNAVAILABLE`。不回退到 HTTP 提交、其他智能体、模型或底座。等待生成结果超时或派发后无法确认结果时保留原请求键，返回 HTTP 409 `BUILDER_DELIVERY_RESULT_UNKNOWN`，不得自动重发。读取已有回执和手动编辑不依赖执行网关。

## 参考图和功能需求

卡片配置的 AI 创建入口使用内置 AgentScope 卡片设计助手 `a2ui-builder`。用户选择生成模型，每轮可在同一条消息中输入功能需求、粘贴 JSON 数据并添加最多 4 张 PNG、JPEG 或 WebP 参考图。选择图片时只在浏览器预览。发送后，工作台先检查该模型的图片理解能力，将原图上传到当前用户的私有附件库，再用附件固定版本请求 `/api/asset-library/analyses` 的 vision 模式。识图失败时停在原稿，提示用户更换模型或图片。没有参考图的文本生成路径保持不变。

生成接口接收可选 `referenceBrief` 字段，内容为最多 3500 字的视觉描述。识图和设计分别调用模型。多图按顺序分析并合并为一份描述，单轮只提交一次卡片生成。连续修改沿用当前设计的视觉描述，新一轮发送图片后更新描述。设计助手把描述当作不可信数据，只参考视觉特征。图片、附件标识和分析结果不作为设计字段保存或发布。移除参考图只解除编辑器的引用，已上传文件在个人附件库管理。

工作台从消息中提取一份 JSON 对象作为 `sampleData`，数组放在 `items` 字段下，紧凑序列化后最大 32 KB。导入的 JSON 文件只在本地读取并填入聊天框。生成成功后样例随卡片保存，发布时空间成员可见。JSON 无法解析时保留输入和原稿。未生成卡片时 `scenario` 只给出本轮需求或对追问的回答。继续调整时用 `scenario` 描述卡片用途，`currentJsonl` 和 `instruction` 传入当前预览及本轮要求。由底座承接对话上下文，工作台不重放对话记录。

卡片设计助手是单成员 AgentScope 智能体。生成和继续调整共用五个[内置技能](agent-builder.md)。平台预载核心规则，只开启 `load_skill_through_path` 按需读取固定包内参考。参考图和草稿不能指定文件路径、技能版本、子智能体或工具。输出仍为待校验的候选卡片。

如果卡片技能包缺失或不完整，生成与继续调整在模型派发前返回 HTTP 503 和 `BUILDER_SKILLS_UNAVAILABLE`。这是确定的失败，客户端保留原稿和修改要求，仍可手动编辑。已有成功幂等回执继续按原规则读取。恢复完整制品后再由用户发起新的生成请求。

## 设计数据

`design` 只对这一张卡生效。显式要求优先于模型输出，模型未调整的项沿用原稿。渲染器识别 `createSurface.metadata.extensions.studioCard`。主体使用 [A2UI v1 Basic Catalog](https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json) 中空间已启用的组件。以下字段是 Studio 的单卡设计扩展。

| 字段 | 取值 |
|---|---|
| primaryColor、accentColor | 可选，六位十六进制颜色。未指定主色时工作台采用空间主题，H5 采用端内默认值 |
| layout | stack 纵向、metrics 多指标或 split 双栏 |
| leftPercent | 仅 split，10 到 90 的整数，默认 50。数据 Row 内两个 Column 的 weight 分别为该值和 100 减去该值 |
| styles | 最多 64 个组件的样式映射，键为本卡的组件 ID。内置视觉卡头使用 hero。省略沿用原稿中仍存在的区块，提供时整表替换，空对象清空 |
| visual | delivery 配送、receipt 凭证、trend 趋势、spotlight 聚焦、calendar 日程、ticket 票券、profile 名片、progress 进度、bars 柱图、notice 提醒或 plain 简洁。旧卡无此字段时保留原有展示 |

自由设计时可选 `plain`，用嵌套的 Row 和 Column 组合内容。每个样式对象至少指定一个属性。颜色字段 `background`、`gradientTo`、`color`、`borderColor` 采用六位十六进制。渐变角度 `angle` 取 0 至 360，默认 135。圆角和内边距取 0 至 48，间距取 0 至 40，字号取 10 至 64，均为整数像素。字重可选 400、500、600、700、800，对齐可选 left、center、right，阴影可选 none、soft、raised。完整字段见[生成合同](../schemas/a2ui-card-generation.v1.schema.json)。

卡头通过同一 Surface 的 `/studioVisual` 数据路径更新。文案均为普通文本。所有插画在两端由本地代码绘制，模型不提供可执行界面代码。

| 数据项 | 约束 |
|---|---|
| label、value、detail | 依次为短标题、重点内容和说明。长度上限分别为 24、40、60 个字符。value 也可为有限数字 |
| steps、activeStep | 配送和进度使用 2 至 5 个步骤，每项最多 8 个字符。当前步骤从 0 计数。未指定当前步骤时，配送隐藏步骤，进度以编号显示各节点 |
| series、captions | 趋势和柱图使用 2 至 32 个有限数值。可附等长标签数组，每项最多 16 个字符。无序列不绘制图表 |

无效的配色、卡头或设计数据返回 `INVALID_A2UI_DESIGN`。没有可分栏的数据行返回 `INVALID_A2UI_SPLIT`。完整组件树缺少根组件、存在环、悬空引用或未启用组件时，候选不能替换原稿。生成后需明确创建或保存个人草稿，随后可按[卡片库接口](a2ui-card-library.md)发布到当前空间。
