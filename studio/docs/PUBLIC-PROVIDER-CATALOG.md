# 公共厂商目录：第一批核验记录

核验日期：2026-09-12。目录版本：2026-09-12.1。

## 结论与范围

内置厂商与自定义厂商可以并存，但“十家都同时兼容 OpenAI 和 Anthropic”的前提不成立。
兼容必须限定到具体 API、模型、参数和鉴权方式，不能用一个厂商级布尔值代替。
此批收录 Qwen、DeepSeek、GLM、Xiaomi、OpenAI、Google、Anthropic、Kimi、MiniMax、豆包。
国内厂商优先中国站地址；海外三家保留全球官方入口，不能标成国内站或承诺大陆网络可用。
Token Plan 不做套餐适配，不自动注入套餐专属地址。

“主流”没有统一厂商标准。清单是基于本次官方文档的人工精选，不是销量排名，也不等于该账户已授权可用的模型。
账户权限、余额、地域、模型开通状态和真实请求成功率均未实测。

## 本次实际交付

- `packages/provider-catalog/index.ts`：共享、无密钥的首批初始化种子；不再作为生产请求的唯一运行时来源。
- `public_catalog_revisions`、`public_providers`、`public_models`、`public_model_versions`：保存已发布公共目录及只读模型能力版本。`GET /api/provider-catalog` 只从数据库读取最新已发布版本；数据库异常时明确失败，不静默回退静态数据。
- `POST /api/provider-catalog/:providerId/preview`：仅执行本地字段与导入计划检查，不保存、不访问厂商。
- `POST /api/provider-catalog/:providerId/import`：登录用户事务保存自己的连接、加密凭据、推荐模型与首版配置快照；幂等键按工作区和用户隔离，保存不调用厂商。
- `GET /api/provider-connections/:id/catalog-diff` 与 `POST /api/provider-connections/:id/supplement`：查看目录差异并只补缺失模型，不覆盖已有配置或重新启用已停用模型。
- 数据库迁移 `0008_public_provider_import.sql` 与 `0010_clear_night_nurse.sql`：增量加入导入记录、验证记录、公共目录版本表，以及个人所有者和公共模型版本引用。
- 模型配置页默认仅显示当前账户已保存的连接；十家公共厂商位于独立“公共模型厂商”弹窗。公共模型的能力、参数定义和受管路由只读，自定义模型仍经适配器能力校验。

旧 provider/deployment 不会按名称自动关联公共目录。迁移后的旧记录统一保留 `origin=legacy`，原协议、URL、模型、凭据引用及历史快照不变。

## 协议与默认模型摘要

下表是已收录路由，不代表这些路由经过真实密钥测试。各模型允许的路由以 `models[].routeIds` 为准；提供备选协议不代表全部模型可任意切换。

| 厂商 | 已收录文字接口 | 精选文字模型 | 特殊说明 |
| --- | --- | --- | --- |
| Qwen / 百炼 | OpenAI Chat、Anthropic Messages | qwen3.8-max、qwen3.7-plus、qwen3.7-flash | 可选公共中国内地地址或北京业务空间专属地址；仅后者需要百炼业务空间 ID |
| DeepSeek | OpenAI Chat、Anthropic Messages | deepseek-v4-pro、deepseek-v4-flash | 不为文字型号自动勾选视觉 |
| GLM | OpenAI Chat | glm-5.2 | 本次查到的 Anthropic 说明属于 Coding Plan，未混入普通 API |
| Xiaomi MiMo | OpenAI Chat、Anthropic Messages | mimo-v2.5-pro、mimo-v2.5 | Messages 鉴权字段与现有 Anthropic 执行器不同 |
| OpenAI | Responses；另保留 Chat 路由资料 | gpt-6-astra、gpt-5.6-sol、gpt-5.6-luna | 精选模型绑定 Responses，不能自动套 Chat 执行器 |
| Google Gemini | OpenAI Chat | gemini-3.8-flash、gemini-3.5-flash-lite | 媒体使用原生 Gemini 接口 |
| Anthropic | Anthropic Messages | claude-opus-5、claude-sonnet-5、claude-haiku-4-5-20251001 | 不添加未核实的 OpenAI 兼容入口 |
| Kimi | OpenAI Chat；备选 Messages 路由 | kimi-k3、kimi-k2.7-code、kimi-k2.6 | 精选模型暂绑定 Chat；Messages 模型适用范围待逐项验证 |
| MiniMax | OpenAI Chat、Anthropic Messages | MiniMax-M3、MiniMax-M2.7 | 文字与媒体文档域名不同，不自动替换 |
| 豆包 / 方舟 | OpenAI Chat | doubao-seed-2-0-lite-260428 | 首批清单暂不完整；媒体固定 ID 未充分核实，不猜测填写 |

文字接口与模型依据：[百炼文字](https://help.aliyun.com/zh/model-studio/text-generation-model)、[百炼 Messages](https://help.aliyun.com/zh/model-studio/anthropic-api-messages)、[DeepSeek](https://api-docs.deepseek.com/guides/function_calling)、[DeepSeek Messages](https://api-docs.deepseek.com/guides/anthropic_api/)、[GLM](https://docs.bigmodel.cn/cn/guide/capabilities/thinking)、[MiMo](https://mimo.mi.com/docs/zh-CN/api/chat/anthropic-api)、[OpenAI 模型目录](https://developers.openai.com/api/docs/models)、[Gemini 兼容说明](https://ai.google.dev/gemini-api/docs/openai)、[Gemini 模型目录](https://ai.google.dev/gemini-api/docs/models)、[Claude 模型目录](https://platform.claude.com/docs/en/models/overview)、[Kimi 模型目录](https://platform.kimi.com/docs/models)、[MiniMax](https://platform.minimax.cn/docs/guides/text-generation)、[火山官方接入示例](https://raw.githubusercontent.com/volcengine/OpenViking/main/docs/en/guides/02-volcengine-purchase-guide.md)。

## 特殊接口：不能只换 URL

### Qwen 图像和 Wan 视频

Qwen-Image 3.0 的兼容接口、原生同步接口、原生异步接口是三个不同入口。
兼容接口的编辑仍走 JSON `images/generations`，不是 OpenAI 的 multipart `images/edits`。
同步原生路径是 `multimodal-generation/generation`，异步路径是 `image-generation/generation`，不能向同步地址加异步头就假定可用。
目录同时记录三种路由，但导入一个模型时只选其中一条执行路径，不重复创建三份默认模型。
[官方 Qwen-Image 文档](https://help.aliyun.com/zh/model-studio/qwen-image-generation-and-editing-api-reference)。

Wan 视频单独走 `video-generation/video-synthesis`，然后查询 `/api/v1/tasks/{taskId}`；Wan 2.7 的分辨率参数不能照搬早期版本。
[官方 Wan 文档](https://help.aliyun.com/zh/model-studio/text-to-video-api-reference)。

### GLM、MiniMax、豆包

GLM 图像与视频分别使用 `images/generations` 和 `videos/generations`，视频查询为 `async-result/{taskId}`。
[图像](https://docs.bigmodel.cn/api-reference/模型-api/图像生成)、[视频](https://docs.bigmodel.cn/api-reference/模型-api/视频生成异步)、[任务查询](https://docs.bigmodel.cn/api-reference/模型-api/查询异步结果)。

MiniMax 使用 `image_generation` / `video_generation`；视频完成后还需要将 `file_id` 换成文件下载地址。
当前文字文档给出 `api.minimax.cn`，媒体文档给出 `api.minimaxi.com`；目录按来源分别保留，需要真实账户确认域名迁移状态。
[文字](https://platform.minimax.cn/docs/guides/text-generation)、[图像](https://platform.minimaxi.com/docs/guides/image-generation)、[视频](https://platform.minimaxi.com/docs/guides/video-generation)。

方舟视频路径是 `/api/v3/contents/generations/tasks`。官方 SDK 中媒体模型示例使用用户 Endpoint ID 占位符，所以未把占位符当成可用模型 ID。
[官方视频 SDK](https://raw.githubusercontent.com/volcengine/volcengine-python-sdk/master/volcenginesdkarkruntime/resources/content_generation/tasks.py)、[官方图像示例](https://raw.githubusercontent.com/volcengine/volcengine-python-sdk/master/volcenginesdkexamples/volcenginesdkarkruntime/image_generations.py)。

### Google 与 OpenAI

Gemini 图像走 `generateContent`；Veo 使用长任务操作，查询对象是返回的 operation resource name，而非通用 taskId。
[图像](https://ai.google.dev/gemini-api/docs/image-generation)、[视频](https://ai.google.dev/gemini-api/docs/veo)。

OpenAI 图像生成与编辑分别记录。Sora 2 / Sora 2 Pro 未加入默认清单：官方 API 文档已标记弃用，计划在 2026-09-24 关闭。
这是不预置的明确原因，不是“OpenAI 没有视频接口”。
[图像模型](https://developers.openai.com/api/docs/models/gpt-image-2.5-sunburst)、[视频弃用说明](https://developers.openai.com/api/reference/typescript/resources/videos/methods/create)。

## 目录消费约束

1. `verification: official-docs-only` 与 `liveTested: false` 表示文档核验，不是连通性认证。
2. `implemented-unverified` 表示受控执行器与操作路由已经实现、但当前账户尚未真实调用；它允许作为“未验证”模型使用。`needs-adapter` 表示当前代码尚不能按目录正确执行，不进入工作台选择器。两者都不能显示为“已验证可用”。
3. `recommended` 用于默认导入；模型导入后为 `enabled + unverified`。保存连接不自动发起收费测试，首次正常使用成功后才产生对应验证记录。
4. `requestUrl` 是完整 HTTP 地址，不是 SDK base_url；不能再追加一次 `/v1/messages` 或 `/chat/completions`。
5. `{workspaceId}`、`{modelId}`、`{taskId}`、`{fileId}`、`{operationName}` 是目录占位符，必须在受控解析后才可使用。当前目录没有提供任意字符串替换执行器。
6. 导入时按模型合并各操作，并冻结为现有 `endpointConfig` 完整 URL；同一多能力模型只创建一个默认配置。目录 `wireFormat` 不作为任意执行逻辑，只有受控 `adapter` 注册项可以进入执行路径。
7. 所有 URL，包括任务查询、结果 URL 和重定向，都必须经过现有网络安全校验；密钥仅发送到该连接授权的主机。海外厂商不会自动改走第三方中转。
8. 公共目录不保存密钥。个人连接、凭据、模型和导入记录以登录会话中的 `userId` 校验所有权，不能仅依赖 `workspaceId`；普通成员可管理自己的连接，但不能修改平台公共目录。
9. 后续目录更新只新增/标记过期，不覆盖用户 URL、模型别名、参数或历史运行快照。弃用模型与未知模型必须分开显示。

## 尚未确认的内容

- 豆包当前各档主流文字型号及 Seedream / Seedance 固定模型 ID 的完整官方对应表；目前只放入已核实项。
- GLM 普通计费账户是否存在适合本项目的 Anthropic 接口；不能拿 Coding Plan 文档代替。
- 各账户的模型开通、地域资格、额度；海外官方 API 在实际部署网络中的可用性。
- 十家厂商当前账户的真实调用结果；本轮没有取得逐厂商调用次数及费用授权，因此保持“未验证”。

上述缺口必须保持可见，不以“支持十家厂商”掩盖尚未完成的逐模型接入。
