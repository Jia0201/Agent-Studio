# 模型广场临时调参

实时导入的聊天型号未命中预设时，以前会同时保存空的参数定义和能力列表。使用旧平台和百炼动态型号复现，返回的参数数目为 0。

## 使用范围

快速添加仅根据本次厂商返回的型号选择模型。新导入的聊天模型由平台按协议和系列生成参数定义。已导入且两处记录均为空的预置模型在读取时补齐，不改写原记录。保留自定义模型声明、已有参数合同及非聊天模型的能力边界。

调试只在当前会话生效。切换型号时清除该侧覆盖项，新对话清空两侧。恢复默认和清空单项都不会把占位值写入请求。历史运行快照、旧个人偏好和 Agent 配置保留。

聊天输入框移除提示词按钮。调试面板仍可在系统提示词框上方选择模板，媒体工作台原有的提示词入口保留。

## 请求约定

- 调试使用 `GET /api/deployments/{id}/parameter-settings?operation=chat&parameterBase=provider-default`。此视图不加载个人偏好和平台预设。定义的可选字段 `providerDefaultValue` 及 `providerDefaultsByThinkingMode` 供界面展示和判断参数是否可调，未公布的值显示为厂商默认。
- 新试用在 `POST /api/runs` 顶层传 `parameterBase`，取值为 `provider-default`。仅当前分支的显式参数和模板参与覆盖，合法数值 0 保留。其他取值返回 400。省略该字段的调用保留原有解析方式。调试面板不再调用保存个人默认值的接口。
- 参数会按型号和模式变化。百炼按[兼容接口说明](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions)处理采样和思考模式。DeepSeek 按[思考模式说明](https://api-docs.deepseek.com/guides/thinking_mode/)处理温度和 Top-p 的互斥条件。OpenAI 按[型号限制](https://developers.openai.com/api/docs/guides/latest-model?model=gpt-6.2-astra)及 [Responses 协议](https://developers.openai.com/api/reference/resources/responses/methods/create)处理思考强度和输出上限。另参见 [Claude 参数限制](https://platform.claude.com/docs/en/about-claude/model-deprecations)、[MiniMax 兼容接口](https://platform.minimax.io/docs/api-reference/text-openai-api)和[豆包接口](https://docs.volcengine.com/docs/ark/chat-api?lang=zh)。

## 验证

隔离构建通过平台 75 项定向测试。用本地 Java 平台、H2 和模拟厂商检查请求。已有个人温度配置时直接发送，百炼收到的采样参数为空。手动设置为 0、0.78 和 23 后正确传递了温度、Top-p 和 Top-k，恢复默认后再次省略。DeepSeek 关闭思考后可传入温度 0。另测了双模型隔离、新对话和切换型号。以上未调用真实厂商。

## 回退

恢复配套 Web 和平台包后重启这两个组件。无需数据库迁移。旧平台不会识别新的试用请求字段，应先切回旧 Web。已导入的模型与历史记录保留。
