# 2026-10-15：执行服务更新与失败后继续发送

## 问题与修复

本轮针对调试/体验中“结果未知、不能继续发送”的问题，未改写历史运行状态，未重放用户请求。

原运行 `6f4aad5f-3cd8-4535-897c-638a266946ab`、`b751b76f-e351-48ca-8d8e-ab9761212bda` 使用的发布配置仍绑定旧底座构建指纹。服务重启后构建指纹变化，Python 在注册执行之前返回 409；Worker 将所有非 202 响应统一归类为交接未知，前端又把 unknown 当作永久占用会话。

修复内容：

- 新发布入口请求发现底座指纹变化时，复用原正式配置的加载、不可变执行身份生成和原子指针切换流程。配置加载失败保留旧指针，不生成 Run。公开的 v1/v2 版本号不因底座更新而变化。
- 幂等重放先返回原 Run，不进行配置迁移或重复调用；并发切换最多进行三次有界重读，不增加后台轮询。
- 只有带匹配 Run ID、执行键和 `accepted: false` 的明确 `RUNTIME_IMAGE_MISMATCH` 拒绝才记为 failed。旧 epoch、已注册执行不能被迟到的拒绝覆盖；其他 409、503 和网络错误仍按结果未知处理。
- failed/cancelled/timed_out 不再禁用下一条消息。unknown 或工具结果未知时展示说明，用户主动发送会开启新会话；旧运行和旧会话仍可查，不自动重试可能产生副作用的操作。
- HTTP 提交响应未知但尚无 Run 回执时，仍需“核对本次提交”，沿用原幂等键，不能盲目新建运行。明确的配置加载失败则保留输入并允许重新发送。
- SSE 断线提示只作用于对应的活动 Run；读取到终态后恢复发送并移除重连提示。

## 验证结果

| 检查 | 结果 |
| --- | --- |
| TypeScript 单元、合同、Web 单元测试 | 54 个文件，500/500 通过 |
| Python admission、request logging、HTTP contract、publication 测试 | 16/16 通过 |
| Agent execution 数据库集成测试 | 9/9 通过 |
| 官方服务实际重启回归（定向执行） | 1/1 通过，该文件其他 9 项未在此命令中运行 |
| 浏览器全量首轮 | 48/49 通过；首项页面脚本加载遇到 `net::ERR_NETWORK_CHANGED` |
| 本轮 7 个浏览器场景，各重复 3 次 | 21/21 通过，包括首轮失败用例 |
| TypeScript 类型检查、Lint、生产构建 | 通过 |
| Git diff 空白检查 | 通过 |

浏览器覆盖网页和手机预览、连续发送两次、会话 ID/幂等键、断流后终态、明确加载失败及未知提交。首轮失败证据保留，不将其计作首轮全绿。

## 官方服务受控链路证据

使用真实 API、BullMQ、AgentScope 2.0.8 官方服务及远程隔离测试存储；模型端点为本地受控服务，不使用 Live 厂商凭据调用。

| Run | 结果 |
| --- | --- |
| `8c3e393b-e387-47fc-8ae6-391bc4b9595a` | 更新前成功 |
| `d149e46f-b330-499a-a07f-d344ca8cde96` | 实际重启并更换底座指纹后，同一发布会话成功 |
| `bb2b6203-2905-4eeb-a3b7-1099f9ca1db3` | 旧指纹请求在执行前明确拒绝，无模型调用 |
| `64e05835-83e3-473b-9644-602505f3da1a` | 上项失败后，同一调试会话的新消息成功 |

成功运行记录了 `agentscope.app.ChatService.run`、框架版本、成员实例及调用关联。四个 Run 共三次受控模型调用；幂等重放未增加调用。没有对原用户 unknown Run 进行重放或更改。

证据文件（项目根目录相对路径；output 为本地验证产物）：

- `output/agent-core/official-service-9f7ed071-9a26-4b12-bb61-87b6c9de4992.json`
- `output/vitest/results.json`
- `output/integration/20261015-execution-regression/results.json`
- `output/integration/20261015-official-restart/results.json`
- `output/playwright/studio-ui-20261015-first-run/`：首轮报告及失败 trace
- `output/playwright/studio-ui-20260927/results.json`：21 次重复验证结果

## 本地交付状态和边界

确认当前本地队列没有活动 Run 后，已重启前端、API、Worker 和 AgentScope 服务。网页 `http://127.0.0.1:5173/` 可访问；API readiness 返回 200，底座健康检查返回 204。

本次启动日志：`output/logs/2026-10-15T06-20-26-738Z-45513/`。

未新增数据库迁移，未启动本地数据库或 Docker，未部署公网，未执行 Live 厂商测试。旧 unknown 记录保留原样；下一次用户主动发送的新消息按新逻辑处理。受控链路通过不等于真实厂商账户、配额或网络已经验证。
