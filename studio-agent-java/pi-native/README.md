# Pi 原生执行进程

使用 [Pi 官方 SDK](https://github.com/earendil-works/pi/tree/main/packages/coding-agent) 1.12.0（MIT），感谢 Pi 维护者提供会话、工具调度和压缩机制。每个受限 Node 进程有独立的私有目录，只执行一轮，结束后退出。

在本目录使用 Node 24.18.0 安装和测试。

```sh
npm ci --ignore-scripts --no-audit --no-fund
node --test test/*.test.mjs
export STUDIO_PI_NODE="$(command -v node)"
export STUDIO_PI_SDK_DIR="$(pwd -P)"
```

将这两个绝对路径传给 Java 执行网关。不要直接以普通 Node 权限启动 `worker.mjs`。部署只需锁定依赖、`worker.mjs` 和 `session.mjs`，不要在运行目录中存放环境配置和凭据。Node 的权限开关只用于收紧进程权限，脚本和文件操作仍需通过独立沙箱。

## 一次性预热

启用 Pi 的执行网关启动时，`PiNativeWorker` 提前创建一个空闲进程。进程先限制权限、禁用网络、导入 SDK 并核对版本。使用 `--prewarm` 时，它会在读取请求前写出一行 `{"op":"ready"}`。此时进程还没有接收用户身份、会话历史、提示词或工具配置。未带该参数的调用仍沿用原单轮协议。升级网关时请一起更新此目录的脚本。

SDK 版本和持久化标识分开管理。历史会话和观测回放仍使用标识 `pi-coding-agent-1.10.0`。升级时请按锁文件重新安装 SDK，同时更新网关及 worker。

为缩短冷启动时间，进程核对本目录中的 `pi-coding-agent` 与 `pi-ai` 包名、版本和入口路径后，优先使用 Pi 1.12.0 安装包自带的 `dist/bundle/index.js`。这个文件尚未列入包的公开导出，升级 SDK 时需重新验证。只有文件缺失时才使用公开入口。路径、版本、模块加载或执行异常都会终止本轮。

网关在收到本轮首次 SDK 回调时才后台补充空闲进程，让下一份 SDK 的加载与本轮模型调用重叠。如果本轮在首次回调前退出，网关会在清理后尝试补位。若在补充完成前连续发送，下一轮仍需等待加载。并发请求遇到空缺时可以单独冷启动。网关从进程启动起异步检查就绪帧，等待上限为 30 秒，并遵守本轮截止时间与取消信号。如果空闲进程启动超时或意外退出，网关回收其私有目录，自动补充一次。若新进程也退出，则等到下一次请求再启动，避免反复重启。

已接收请求的进程不会返回空闲队列，调用失败也不会重发。网关关闭时会终止空闲和执行中的进程。清理时最多等待进程退出 2 秒，超时或中断后通过退出回调回收私有目录。

### 首次回调耗时

`pi_worker_first_callback` 每次执行只记录一次。`source=cold` 表示本次请求启动新进程，`source=standby` 表示领取了预热进程。后者可能仍在导入 SDK，可结合 `readyAtAcquire` 和 `readyWaitMs` 判断。

| 字段 | 毫秒计时范围 |
| --- | --- |
| `acquireMs` | 开始获取进程至领取完成，含排队与必要的启动操作 |
| `startupMs` | 启动进程至收到有效的就绪帧。预热可能早于本次请求，该值与其他阶段有重叠 |
| `readyWaitMs` | 领取完成至当前线程可以使用已就绪的进程 |
| `dispatchMs` | 准备发送至本轮请求写入完毕 |
| `callbackWaitMs` | 请求写入完毕至网关收到首个 SDK 回调 |
| `totalMs` | 从开始获取进程至收到首个 SDK 回调。模型推理与后续首段发布需单独观测 |

已领取的进程在首次回调前结束时，`pi_worker_no_callback` 标明就绪、取消和截止时间状态，`elapsedWithCleanupMs` 包含清理等待。以上日志仅使用固定标签、布尔值和时长，省略请求标识、消息、工具参数和路径。

## 单轮协议

- 网关发送一行 JSON，字段为 `op=turn`、`id`（32 位小写十六进制）、`runtime=pi`、`text`、`init` 和可选的 `checkpoint`。只接受网关按租户、用户、会话与修订校验过的内部状态，浏览器不能传入检查点。
- `init` 含 `systemPrompt`、`maxIters`（1 至 32）和 `tools`。每项工具只含 `name`、`description`、`parametersSchema`。不加载用户目录、内置命令工具、工作区扩展、其他凭据和模型目录，不重试失败回调。
- Pi 的 `SettingsManager` 读取可选 `piCompaction.reserveTokens`、`piCompaction.keepRecentTokens`。缺省分别为 16384 和 20000，允许显式 0。未自定义且模型窗口不大于 36384 时，按 65536 窗口上的默认比例等比缩小并向下取整。两者之和需小于上下文窗口。网关未传 `contextWindow` 时采用本进程的 65536 预算，不能据此推断厂商模型的实际容量。网关协议缺少厂商用量时，Pi 使用自己的估算方法。零值占位不可用于计费。
- `createAgentSession` 触发 `model`、`summarize` 或 `tool` 回调，网关通过同一 `id` 发送 `op=result` 和 `value`。只有网关持有真实模型凭据及工具权限。测试用受控回调代替厂商与业务系统。
- 成功后返回 `op=done`、`id`、原文 `output` 和 `checkpoint`。后者含 `engine`、`sessionId`、`jsonl` 和 `leafId`。网关负责加密持久化。旧版 Pi Java 存档不能直接恢复。
- 模型及工具回调上限为 1 MiB，检查点上限为 4 MiB 和 4096 条。压缩仅缩短模型上下文，历史树仍保留原始消息。触及硬限制或回调异常时进程失败退出，保留上个成功检查点，禁止自动重放。

## 原生 JSONL 与网关检查点

官方 [SessionManager 文件格式](https://github.com/earendil-works/pi/blob/v1.12.0/packages/coding-agent/docs/session-format.md) 是带会话头的追加式 JSONL 文件，靠条目的 `id` 和 `parentId` 表达分支。这里的标准输入输出按行传输请求和响应，只有检查点的 `jsonl` 字段保存文件内容。

每轮在独立临时目录用 `SessionManager.create` 或 `open` 操作文件，文件头的工作目录固定为虚拟路径 `/studio`。恢复时先校验会话头、条目和父子关系，再选择 `leafId` 对应的分支。旧版同引擎的 `entries` 检查点可在读取时转换，下次成功时保存为原生格式。只有网关提交成功后，这棵树才用于续聊。进程崩溃不会把不完整的一轮追加到上个检查点。

[团队和计划](../../docs/changes/2026-12-26-native-teams.md)通过 SDK 的 customTools 扩展。subagent 通过 member 回调消费本轮成员授权，网关在独立受限进程中恢复成员原生 JSONL 会话，执行后返回文本。成员历史随主会话一起提交，详见[成员续聊和互通](../../docs/changes/2026-12-27-team-conversations.md)。update_plan 的修订和清单记录在本分支工具结果中。子会话没有外部模型访问或主会话的文件权限。

支持的原生条目为 `model_change`、`thinking_level_change`、`message` 和 `compaction`。本过程采用文本及网关工具回调。没有实现任意外部 JSONL 导入、扩展私有条目、整棵树的分段归档或 Pi CLI 主机操作。压缩后树仍可增长，长期大会话需要在网关另行管理历史归档。
