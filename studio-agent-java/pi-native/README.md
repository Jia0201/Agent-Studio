# Pi 原生执行进程

使用 [Pi 官方 SDK](https://github.com/earendil-works/pi/tree/main/packages/coding-agent) 1.10.0（MIT），感谢 Pi 维护者提供会话、工具调度和压缩机制。此目录只承担 Java 网关和 Pi 之间的进程通信。每次调用由 `PiNativeWorker` 创建空的私有目录，在权限受限的 Node 进程中执行一轮，结束后退出。

在本目录使用 Node 24.18.0 安装和测试。

```sh
npm ci --ignore-scripts --no-audit --no-fund
node --test test/*.test.mjs
export STUDIO_PI_NODE="$(command -v node)"
export STUDIO_PI_SDK_DIR="$(pwd -P)"
```

将这两个绝对路径传给 Java 执行网关。不要直接以普通 Node 权限启动 `worker.mjs`。部署只需锁定依赖、`worker.mjs` 和 `session.mjs`，不要在运行目录中存放环境配置和凭据。Node 的权限开关只用于收紧进程权限，脚本和文件操作仍需通过独立沙箱。

## 单轮协议

- 网关发送一行 JSON，字段为 `op=turn`、`id`（32 位小写十六进制）、`runtime=pi`、`text`、`init` 和可选的 `checkpoint`。只接受网关按租户、用户、会话与修订校验过的内部状态，浏览器不能传入检查点。
- `init` 含 `systemPrompt`、`maxIters`（1 至 32）和 `tools`。每项工具只含 `name`、`description`、`parametersSchema`。不加载用户目录、内置命令工具、工作区扩展、其他凭据和模型目录，不重试失败回调。
- Pi 的 `SettingsManager` 读取可选 `piCompaction.reserveTokens`、`piCompaction.keepRecentTokens`。缺省分别为 16384 和 20000，允许显式 0。两者之和需小于上下文窗口。网关未传 `contextWindow` 时采用本进程的 65536 预算，不能据此推断厂商模型的实际容量。网关协议缺少厂商用量时，Pi 使用自己的估算方法。零值占位不可用于计费。
- `createAgentSession` 触发 `model`、`summarize` 或 `tool` 回调，网关通过同一 `id` 发送 `op=result` 和 `value`。只有网关持有真实模型凭据及工具权限。测试用受控回调代替厂商与业务系统。
- 成功后返回 `op=done`、`id`、原文 `output` 和 `checkpoint`。后者包含版本、原生会话 ID、Pi 的历史树条目与当前叶节点。下一轮通过 `SessionManager` 恢复分支。网关负责加密持久化，进程不读写会话文件，不能从旧版 Pi Java 存档直接恢复。
- 模型及工具回调上限为 1 MiB，检查点上限为 4 MiB 和 4096 条。压缩仅缩短模型上下文，历史树仍保留原始消息。触及硬限制或回调异常时进程失败退出，保留上个成功检查点，禁止自动重放。

## 与 Pi 本地 JSONL 文件的区别

官方 [SessionManager 文件格式](https://github.com/earendil-works/pi/blob/main/packages/coding-agent/docs/session-format.md) 是带会话头的追加式 JSONL 文件，靠条目的 `id` 和 `parentId` 表达分支。这里的标准输入输出也按行传输 JSON，但每行是一次内部请求或响应，不能直接作为会话文件导入。

Pi 的 `SessionManager.inMemory` 只在当前进程中重建工作树。它接收原始条目和固定的会话 ID，随后调用 `branch(leafId)` 定位当前分支。保存时只取 `getEntries()` 输出的条目、`getSessionId()` 与 `getLeafId()`，外加 `engine=pi-coding-agent-1.10.0`，不复制文件头中的本机目录或文件名。一次成功回执传递整棵树，只有网关成功提交到持久库后才能保证下一轮恢复。进程崩溃不会把不完整的一轮追加到上个检查点。

支持的原生条目为 `model_change`、`thinking_level_change`、`message` 和 `compaction`。本过程采用文本及网关工具回调。没有实现任意外部 JSONL 导入、扩展私有条目、整棵树的分段归档或 Pi CLI 主机操作。压缩后树仍可增长，长期大会话需要在网关另行管理历史归档。
