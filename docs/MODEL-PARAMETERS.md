# 模型参数分层

AI Studio 将公共参数定义、个人默认、会话覆盖和运行快照分开保存。公共模型版本的 `parameterContracts` 决定某个模型、操作和适配路径可以调整哪些参数；普通用户不能修改该定义。

参数状态有三种：

- `inherit`：使用上一级配置；
- `provider-default`：最终请求明确省略该参数；
- `custom`：使用经过当前公共定义校验的值。

解析顺序为厂商默认、平台默认、个人默认、会话覆盖。合法的 `0` 和 `false` 都是自定义值，不代表未设置。每次运行会冻结 `parameters`、`omittedParameters`、`parameterSettings` 和 `parameterDefinitionVersion`。历史重试使用原快照，不重新读取当前默认。

个人默认通过 `GET /api/deployments/:id/parameter-settings?operation=chat` 读取，通过 `PUT /api/deployments/:id/parameter-defaults` 保存。写入只作用于登录用户自己的模型配置，不会写回公共模型版本。数据库迁移 `0011_minor_rick_jones.sql` 新增 `user_model_parameter_defaults` 表。

公共目录种子中尚未核实的参数必须保持 `unverified`，不能为了显示控件批量标记为支持。媒体操作只读取自身的参数定义，不继承语言模型的温度、Top-p 或 Top-k。
