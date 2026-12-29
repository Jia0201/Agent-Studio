# 发布版代码工具与试运行

平台按已认证主体检查工作空间、工具版本、输入和幂等回执。执行端复用 `POST /internal/sandbox/approved-executions`、既有服务身份、`X-Studio-Program: 1` 和 `skill-sandbox/0.1.0`。用户和模型不能选择镜像、网络策略、执行命令或文件地址。

| 字段 | 约束 |
| --- | --- |
| `entrypoint` | 只接受 Java 的 `Main.java`、Python 的 `main.py` 或 Node 的 `main.cjs`。单文件源码由平台加上固定入口，按最终文件计算包摘要 |
| `input` | [输入定义](../schemas/code-tool-input.v1.schema.json)与[样例](../fixtures/code-tool-input.json)。平台只传业务参数，在代码工具中即使空参数也要携带 `toolArguments` |
| `network` | 固定为 `deny`，请求配额为 0。禁止工作区快照、附件和产物回收 |
| `resourceVersionId`、`operationId` | 由平台写入真实版本及操作 UUID。每次派发使用独立的沙箱任务标识 |

沙箱代理将业务参数作为只读的 `/skill/.studio-tool-input.json` 放入本次任务目录。代码、命令行及环境变量中不拼接参数。容器启动前校验 `studio.program` 镜像标签与语言一致，且只有本次任务目录以只读方式挂载到 `/skill`。现有自主编程使用空 `input`，不生成该文件。Skill 的一般执行请求也不受影响。

用户提供单文件入口，Python 使用 `def main(input)`，Node 使用 `function main(input)` 或异步函数，Java 使用无包名的 `class Main` 和静态 `main(com.fasterxml.jackson.databind.JsonNode input)`。源文件及参数各限 16 KiB。返回一个 JSON 对象，不另外写标准输出。平台检查严格 JSON、重复键和敏感字段，执行最多 30 秒，输出最多 32 KiB，同时受部署策略更小限额约束。

节点确认脚本失败时返回 `TOOL_CODE_FAILED`，确认成功但返回值不符合要求时返回 `TOOL_OUTPUT_INVALID`。通信失败、超时和无法确认的执行状态返回 `TOOL_RESULT_UNKNOWN`，不自动重放。沙箱不可用或未授权该语言时返回 `TOOL_SANDBOX_UNAVAILABLE`，不会切换到宿主执行。

先升级沙箱代理，再启用平台代码工具。三种语言均使用现有审核后的镜像摘要。回退时先停止新派发，核对未决回执，随后回退平台和代理。

节点拒绝未启动请求时遵循[容量回执](skill-sandbox-execute-v1.md#容量与输出)。不可把网络错误当作可重试的容量拒绝。
