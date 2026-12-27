# 智能体成员的发布工具绑定

工作台成员的可选 `customToolVersionIds` 只接收当前用户、租户和空间内已发布的 `agent-resource` 工具版本 UUID。每个成员最多 32 个，禁止重复和同名函数。模板不能携带私有绑定。`toolIds` 仍保留原有宿主工具约束。

平台把 UUID 转为 `customToolBindings` 中的资源 ID 和固定修订号。执行网关仅接收成员的 `customTools` 列表。每项包含 `memberKey`、`resourceVersionId`、`name`、`description` 和 `parametersSchema`。模型只接收函数名、用途和参数结构。既有 MCP、Skill、文件和会话自主编程授权不扩展到这些工具。

AgentScope、Pi 和 Google ADK 通过同一会话网关加载已绑定版本。网关使用 `STUDIO_PLATFORM_RESOURCE_URL` 与 `STUDIO_PLATFORM_RESOURCE_TOKEN`，只支持 `execution` 和 `required` 会话模式。沿用原有多成员运行限制。平台按已发布的配置执行 HTTP 或将 Java、Python、Node.js 派给获授权的代码沙箱。工具另发新版本后，旧智能体修订继续引用原版本，需在工作台改绑并保存才能切换。

执行网关对已核验的模型调用向 `POST /internal/agent-tools/execute` 发送[请求](../schemas/agent-tool-execution.v1.schema.json)。复用平台资源通道的服务身份和来源检查。平台按当前会话、调用主体、智能体配置版本、成员、工具名和发布版本复查授权。只能使用本人创建的智能体中本人的工具，其他成员不能仅凭对话权限执行私有工具。返回 `{"output":"…"}`，其中 output 为有界 JSON 文本。

操作以 `operationId` 去重。相同请求重复提交仅回读已完成结果，若参数不同或执行结果待核实则返回 409。已派发的未知结果不自动重试。凭据、地址及源码不下发到运行定义和模型。参见[正反例](../test/agent-tool-execution.test.mjs)。

## HTTP 路径参数

平台将 [URL 模板](tool-connections.md)中的每个路径参数加入模型可见的 `parametersSchema.required`。例如 `/orders/{orderId}/copies/{orderId}` 只需一个必填的 `orderId`。如果 `inputSchema.properties` 没有同名字段，平台补充 `{"type":"string","minLength":1}`。显式声明时沿用原字段的约束，只允许字符串、整数、数字和布尔值。路径参数名不得与 `fileField` 相同。

模型传入普通 JSON 字段即可。平台从函数入参中取出路径参数并编码到相应的路径段，其余字段按配置发送。模型无需拼接 URL，也无需重复传参。

## 按名选择本轮输入附件

发布的 [multipart 工具](tool-connections.md) 配置 `fileField` 时，平台自动在模型可见的 `parametersSchema` 中增加同名必填字符串数组。其取值遵循[配置契约](../schemas/tool-configuration.v1.schema.json)中的 `$defs/agentFileSelection`。例如文件字段名为 `documents` 时，函数入参可以是 `{"orderId":"A1","documents":["回执一.txt","回执二.txt"]}`。

平台按当前主体、会话和运行核验[本轮输入附件](sandbox-files-v1.md)，按名称取出已选择的文件，作为同名 multipart 文件字段发送。只允许选择 1 至 8 个不同文件，不接收路径、URL、Base64 内容、历史会话文件或生成文件。文件名参数从普通表单字段中分离，模型不需要传输文件字节。此调用会将选中的文件发送至该版本配置的业务接口，绑定前应确认上传权限和数据范围。
