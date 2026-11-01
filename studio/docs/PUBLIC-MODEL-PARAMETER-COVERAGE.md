# 公共模型参数覆盖与迁移报告

报告日期：2026-09-13  
目录修复版本：`2026-09-13.4`  
范围：数据库中首批 10 家公共厂商、34 个公共模型、其目录声明的全部操作。

测试库最终盘点：40 个模型操作契约、204 条参数定义；其中已支持 93 条、明确不支持 30 条、待核实 81 条，空契约 0 个，待迁移部署 0 个。这里的条数按“模型＋操作＋参数”计数，不等于已完成真实厂商联调。

## 状态口径

- **已补齐**：已有官方依据，参数类型、范围、默认省略策略及必要模式限制已进入版本化数据库契约。
- **部分补齐**：已确认参数可用，但仍存在待核实参数或尚未实现的操作适配器。
- **待核实**：当前官方依据不足以确认到该模型、操作和接口组合；系统不会展示可编辑控件，也不会发送该参数。
- **明确不支持**：官方资料明确说明该模型或当前模式不接受或不生效；后端拒绝提交。
- **本地契约**：只验证数据库契约、校验和请求序列化，不代表真实账号具有调用权限。

## 全量覆盖矩阵

| 厂商 | 公共模型 | 操作／接口 | 参数补齐情况 | 模式限制 | 旧配置迁移 | 请求验证 |
|---|---|---|---|---|---|---|
| Qwen／百炼 | `qwen3.8-max` | chat／OpenAI、Messages | 已补齐：系统提示词、温度、Top-p、Top-k、最大输出、思考开关；思考强度待核实 | 温度 `[0,2)`、Top-p `(0,1]` | 自动绑定新版本；保留合法个人值 | 本地契约；未做本轮真实调用 |
| Qwen／百炼 | `qwen3.7-plus` | chat／OpenAI | 同上 | 同上 | 同上 | 本地契约；未做本轮真实调用 |
| Qwen／百炼 | `qwen3.7-flash` | chat／OpenAI | 同上 | 同上 | 同上 | 本地契约；未做本轮真实调用 |
| Qwen／百炼 | `qwen-image-3.0-pro` | image、image-edit／兼容及原生 | 尺寸、数量、质量均按具体接口标记待核实，未套用文字采样参数 | 同步／异步路由不同 | 可版本迁移；不改资产与历史 | 百炼异步结果解析已有契约；参数未做真实联调 |
| Qwen／百炼 | `qwen-image-3.0` | image、image-edit／兼容及原生 | 同上 | 同上 | 同上 | 同上 |
| Qwen／百炼 | `wan2.7-t2v` | video／DashScope 原生异步 | 时长、尺寸待完成 `duration/resolution/ratio` 专用映射 | 不使用文字采样参数 | 可版本迁移 | 异步任务契约；未做参数真实联调 |
| DeepSeek | `deepseek-v4-pro` | chat／OpenAI、Messages | 已补齐：系统提示词、温度、Top-p、最大输出、思考开关、思考强度；Top-k 明确不支持 | 思考开启时温度和 Top-p 禁用并由后端拒绝 | 测试库既有配置已无损迁移 | 本地契约；未做本轮真实调用 |
| DeepSeek | `deepseek-v4-flash` | chat／OpenAI、Messages | 同上 | 同上 | 同上 | 同上 |
| GLM／智谱 | `glm-5.2` | chat／OpenAI | 部分补齐：系统提示词、温度、Top-p、最大输出；Top-k、思考模式／强度待核实 | 未核实项不开放 | 可版本迁移 | 本地契约；未做真实调用 |
| GLM／智谱 | `glm-image` | image／原生 | 尺寸、数量、质量待按模型接口核实 | 不使用文字采样参数 | 可版本迁移 | 适配器待实现 |
| GLM／智谱 | `cogview-4-250304` | image／原生 | 同上 | 同上 | 同上 | 适配器待实现 |
| GLM／智谱 | `cogvideox-3` | video／原生异步 | 时长、尺寸待按视频协议核实 | 不使用文字采样参数 | 可版本迁移 | 适配器待实现 |
| Xiaomi／MiMo | `mimo-v2.5-pro` | chat／OpenAI、Messages | 已补齐：系统提示词、温度、Top-p、最大输出、思考开关；Top-k、思考强度待核实 | 思考开启时温度／Top-p 禁用；温度 `[0,1.5]`、Top-p `[0.01,1]` | 可版本迁移 | 思考方言本地契约；未做真实调用 |
| Xiaomi／MiMo | `mimo-v2.5` | chat／OpenAI、Messages | 同上 | 同上 | 同上 | 同上 |
| OpenAI | `gpt-6-astra` | chat／Responses | 系统提示词、最大输出、思考强度已定义；温度、Top-p、Top-k、二元思考开关明确不支持 | 使用 `reasoning.effort`，不发送采样参数 | 可版本迁移 | Responses 执行器待实现，未进入可选模型 |
| OpenAI | `gpt-5.6-sol` | chat／Responses | 同上 | 同上 | 同上 | 同上 |
| OpenAI | `gpt-5.6-luna` | chat／Responses | 同上 | 同上 | 同上 | 同上 |
| OpenAI | `gpt-image-2.5-sunburst` | image、image-edit／OpenAI | 已补齐尺寸、数量、质量定义 | 不使用文字采样参数 | 可版本迁移 | 本地契约；未做真实调用 |
| Google／Gemini | `gemini-3.8-flash` | chat／OpenAI 兼容 | 部分补齐：系统提示词、温度、Top-p、最大输出；Top-k、思考控制待逐模型 metadata 核实 | Top-k 是否可用由模型元数据决定 | 可版本迁移 | 本地契约；未做真实调用 |
| Google／Gemini | `gemini-3.5-flash-lite` | chat／OpenAI 兼容 | 同上 | 同上 | 同上 | 同上 |
| Google／Gemini | `gemini-3.1-flash-image` | image、image-edit／GenerateContent | 尺寸、数量、质量待按原生接口核实 | 不使用文字采样参数 | 可版本迁移 | 适配器待实现 |
| Google／Gemini | `gemini-3-pro-image` | image、image-edit／GenerateContent | 同上 | 同上 | 同上 | 适配器待实现 |
| Google／Gemini | `veo-3.1-generate-preview` | video／长任务 | 时长、尺寸待核实 | 预览模型；任务名不是普通 taskId | 可版本迁移 | 适配器待实现 |
| Anthropic／Claude | `claude-opus-5` | chat／Messages | 已补齐系统提示词、最大输出；温度、Top-p、Top-k 明确不支持；思考控制待核实 | 新模型非默认采样参数会被拒绝 | 可版本迁移 | 本地契约；未做真实调用 |
| Anthropic／Claude | `claude-sonnet-5` | chat／Messages | 同上 | 同上 | 同上 | 同上 |
| Anthropic／Claude | `claude-haiku-4-5-20251001` | chat／Messages | 已补齐系统提示词、温度、Top-p、Top-k、最大输出；思考控制待核实 | 采样范围按该旧型号单独维护 | 可版本迁移 | 本地契约；未做真实调用 |
| Kimi／月之暗面 | `kimi-k3` | chat／OpenAI | 系统提示词、最大输出、思考强度已补齐；温度、Top-p 为固定值且不可调；Top-k 待核实；二元思考开关不支持 | 始终思考；思考强度仅 `low/high/max` | 可版本迁移 | 本地契约；未做真实调用 |
| Kimi／月之暗面 | `kimi-k2.7-code` | chat／OpenAI | 系统提示词、最大输出已补齐；温度、Top-p 固定；Top-k 待核实；思考开关及强度不可调 | 始终开启保留式思考 | 可版本迁移 | 本地契约；未做真实调用 |
| Kimi／月之暗面 | `kimi-k2.6` | chat／OpenAI | 系统提示词、最大输出、思考开关已补齐；温度、Top-p 固定；Top-k 待核实；思考强度不支持 | 支持启用／禁用思考；采样固定值不由用户调整 | 可版本迁移 | 思考方言本地契约；未做真实调用 |
| MiniMax | `MiniMax-M3` | chat／OpenAI、Messages | 部分补齐：系统提示词、温度 `(0,1]`、Top-p `(0,1]`、最大输出；Top-k、思考控制待核实 | 使用厂商默认时字段完全省略 | 可版本迁移 | 本地契约；未做真实调用 |
| MiniMax | `MiniMax-M2.7` | chat／OpenAI、Messages | 同上 | 同上 | 同上 | 同上 |
| MiniMax | `image-01` | image、image-edit／原生 | 尺寸、数量、质量待按原生协议核实 | 不使用文字采样参数 | 可版本迁移 | 适配器待实现 |
| MiniMax | `MiniMax-Hailuo-2.3` | video／原生异步 | 时长、尺寸待按任务接口核实 | 成功任务的 `file_id` 仍需换取文件地址 | 可版本迁移 | 适配器待实现 |
| 豆包／火山方舟 | `doubao-seed-2-0-lite-260428` | chat／当前目录 Chat 路由 | 系统提示词已定义；温度、Top-p、Top-k、最大输出、思考控制均待按当前型号和实际 Responses／Chat 路由复核 | 未核实项不开放，不引用旧版通用范围冒充当前模型能力 | 可版本迁移 | 路由与参数均未做真实联调 |

## 数据库迁移验证

- 新增 `public_model_upgrade_records`，记录旧／新公共模型版本、旧／新部署版本、前后配置、前后个人默认和回退状态。
- 公共目录种子为每个稳定公共模型递增版本号；同一目录修订不会覆盖已有行。
- 测试库连续验证版本化升级并最终绑定目录版本 `2026-09-13.4`：首次预览并迁移 8 个既有 DeepSeek 部署；后续集成测试新增目录导入后，后续轮次覆盖全部测试部署。所有已执行项 `droppedParameters` 均为空，未删除凭据、连接、默认值或历史运行。
- 同一升级命令第二次执行计划数为 0；证明顺序重复执行不会重复创建部署版本。
- 已执行一次单条回退，部署版本继续递增并恢复旧公共模型版本；修正审计索引后重新应用成功，随后再次执行计划数为 0。
- 用户自定义模型因 `import_source != catalog` 不进入升级计划。

## 生效链路

1. 参数定义由最新已发布数据库目录版本读取，不回退到静态前端清单。
2. 参数接口返回支持、不支持、待核实、开闭区间、来源及条件限制。
3. 调试面板只允许编辑 `supported` 参数；“厂商默认”序列化为省略字段，合法 `0` 保留。
4. 个人默认按用户、部署隔离；会话覆盖不写回公共定义。
5. 每次提交由后端按冻结的公共模型版本重新校验，并在 Run 快照记录最终值和省略参数。
6. Qwen、DeepSeek、MiMo 思考开关通过受控方言转换；不存在映射的协议会明确拒绝，而不是原样误发。

## 官方依据

- Qwen 文本参数与模型资料：<https://help.aliyun.com/zh/model-studio/text-generation-model>
- DeepSeek Chat 与思考模式：<https://api-docs.deepseek.com/api/create-chat-completion/>、<https://api-docs.deepseek.com/guides/thinking_mode/>
- MiMo 参数与推理内容：<https://platform.xiaomimimo.com/docs/en-US/usage-guide/passing-back-reasoning_content>
- OpenAI 最新模型参数：<https://developers.openai.com/api/docs/guides/latest-model>
- Gemini 模型和 OpenAI 兼容：<https://ai.google.dev/gemini-api/docs/models>、<https://ai.google.dev/gemini-api/docs/openai>
- Anthropic 模型：<https://platform.claude.com/docs/en/models/overview>
- Kimi 模型参数：<https://platform.kimi.com/docs/api/models-overview>
- MiniMax 文本参数：<https://platform.minimax.io/docs/api-reference/text-post>

## 未完成与风险

- 本轮没有获得十家厂商的真实调用次数／费用授权，因此所有参数真实联调均为 **NOT RUN**。
- 标记“待核实”的参数不会出现在可编辑控件中，也不会进入上游请求；需要对应型号和接口的官方资料或受控真实联调后发布下一目录版本。
- OpenAI Responses、Google 原生媒体、GLM 媒体、MiniMax 媒体及豆包当前型号仍有适配器／路由工作，不以数据库中存在模型条目冒充已经接通。
