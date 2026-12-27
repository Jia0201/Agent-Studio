# 个人 Debug 执行详情

仅平台核实为当前用户个人调试的 execution 会话，在内部派发时传入布尔值 debugCapture。不得从用户消息、工具参数或外部请求透传此字段。其他来源与旧记录保持原行为。

工作台 GET `/api/agent-runs/{runId}/events?sessionId={sessionId}&after=0&debugDetails=1` 沿用现有事件契约。平台核对本人、空间、会话来源及运行归属后才向内部网关请求指定运行的 debug_run。普通历史、控制面、广场和全局链路上报不包含新增正文。未采集时字段缺省。

- payload.debugDetails 中的 request、response 为规范化模型请求与公开结果的文本快照，input、output 为工具或成员的实际输入和返回文本。model 为模型名。截断时对应字段名附加 Truncated 标记。不得包含鉴权头、附件二进制、内部推理或恢复点。
- 同一运行中，member_instance_id 区分成员每次受委派的执行，request_id 配对一次模型请求及其响应。iteration 是当前成员的执行模型调用序号。execution_request_id 将成员调用及实际工具调用关联到该次执行模型请求。toolCallId 配对工具调用与结果。新运行的 step 表示本轮委派序号。历史记录中 route_request_id 关联路由选择，steps 表示原编排任务总数。
- 主智能体在自己的执行模型循环内完成规划、选人和汇总。成员仅报告真实调用。历史的独立编排、决策事件仍可展示。
- 每项最多 16,000 字符，沿用加密事件和生命周期。凭据始终遮蔽，STUDIO_OBS_DEBUG_REDACT_PII 控制附加个人信息遮蔽，默认关闭。仅对新采集内容生效。

## 历史编排事件关联示例

以下仅列出同一轮中与关联有关的字段。实际事件保留原来的标识、顺序与时间。

| 事件 | 关联字段 | 展示 |
| --- | --- | --- |
| model.call.completed | purpose=route, request_id=r1, selection=orders | 主智能体选中订单助手 |
| agent.instance.started | member_key=orders, member_instance_id=m1, route_request_id=r1 | 进入订单助手的第一次任务 |
| model.call.started | member_instance_id=m1, request_id=q1, iteration=1 | 订单助手 ReAct 1 |
| model.call.completed | member_instance_id=m1, request_id=q1 | 读取 debugDetails.request 和 debugDetails.response |
| model.call.completed | member_instance_id=m1, purpose=action, execution_request_id=q1, selection=call_1_lookup | 批准调用 lookup |
| tool.call、tool.result | member_instance_id=m1, execution_request_id=q1, toolCallId=t1 | 按 t1 配对 debugDetails.input 与 debugDetails.output |
| agent.instance.completed | member_instance_id=m1, status=succeeded | 读取成员返回的 debugDetails.output |
| model.call.started | purpose=aggregate, request_id=r2 | 在主智能体查看汇总 |

同一个 member_key 被多次选中时按 member_instance_id 分开。相同 reply_id 不足以配对工具。同名工具跨成员返回、缺失结果、重复调用标识、只有调用提议时均不得假定执行成功。没有下一条主智能体事件时，不提供下一步跳转。

只对指定的当前用户个人调试运行读取新增字段。未传 debugDetails=1、未核实会话来源或事件运行标识不一致时省略新增正文。单轮采集总计最多 262144 个 UTF-16 代码单元，超限仍记录关联信息。读取已有事件不回填正文。

## 校验与兼容

[详情 Schema](../schemas/debug-execution-details.v1.schema.json) 和[正反例](../fixtures/debug-execution-details.json)约束单个事件上的扩展字段。省略 debugCapture 表示关闭采集。内部派发仅接受布尔值，且必须有匹配的 expectedAgentId。工作台查询只允许省略 debugDetails 或传字符串 1，内部历史读取的 debug_run 为标准小写 UUID。非法参数拒绝并返回 400。权限不足时沿用现有会话权限检查，不能靠查询参数开启采集。未启用或历史版本不支持时，省略详情并保留事件概要。

模型结束事件仅允许 model 类型，工具和成员开始事件仅允许 input，结束事件仅允许 output。详情结构不符合合同或与事件类型不符时，丢弃该详情并保留事件概要。运行及成员标识歧义时，保留独立记录，不推断归属或交回结果。

[工作台校验器](../typescript/legacy/agent/debug-execution.ts)按投影后的事件名读取可选详情。模型请求和回复放在 model.call.completed，成员的任务和答复分别放在 agent.instance.started 和 agent.instance.completed，工具的调用与返回分别放在 tool.call 和 tool.result。redacted、not_captured 或运行标识不一致的事件不得渲染新增详情。工作台沿用十进制字符串序号来判断交回顺序。

模型快照使用规范化消息和工具定义，跳过传输头、未声明的请求扩展、媒体原文、内部推理及服务端续传状态。凭据过滤在正文截断前执行，覆盖已知模型密钥的明文、URL 编码、标准及 URL 安全 Base64 表达和常见签名参数。不能可靠保留的值显示为固定掩码。采集开关不会改变普通会话或链路观测的正文权限。
