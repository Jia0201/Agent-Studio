# 本地 Mock 与协议证据

这些 fixture 只验证 AI Studio 的协议、状态与故障处理，不代表任何真实厂商联调成功。所有协议只连接 `127.0.0.1:4319`；`MOCK_PROVIDER_ENABLED` 在 production 禁止启用。

`startMockProvider(4319)` 返回 `server`、`baseUrl`、`close()`、`records`、`jobs`。调用记录含鉴权头，仅保存在测试进程内存用于 KEY-01 断言；禁止导出、截图或开放 HTTP 日志端点。测试完必须执行 `close()`。Unit、Contract 与 Integration/E2E 需串行占用 4319。

场景可通过模型 ID `mock-<场景>` 或输入 `[scenario:<场景>]` 选择。默认支持 OpenAI chat、images/generations、images/edits、audio/speech、audio/transcriptions、videos、embeddings；另支持 Anthropic messages、Gemini streamGenerateContent 与 Cohere rerank。`GET /v1/models` 用于不产生模型调用的连通性测试。

场景包括 `text`、`slow`、`fail`、`401`、`429`、`503`、`timeout`、`disconnect`、`stream-error`、`missing-usage`、`correction`、`bigint`、`tools`、`xss`、`unsupported`、`empty`、`corrupt`、`corrupt-header`、`remote-asset`、`expired-asset`、`video`、`video-unknown`、`video-failed` 与 `invalid-vector`。文本按逐字节写入覆盖 UTF-8/CRLF 边界；slow 首字延迟 400ms，后续分片 100ms。视频第二次查单完成；提交响应丢失时 `jobs` 仍保留任务，适配器不能自动再提交。

PNG 由本机 sharp 生成，2×2 RGB 像素均为 80，测试完整解码。WAV 为 8 kHz 单声道 16 bit PCM、1 秒正弦波；ASR Mock 声明的 120 秒是计量测试数据。`video.mp4` 是 `generate-video.m` 使用 macOS AVFoundation 生成的 4 秒 H.264 视频。运行测试只需要已有二进制 fixture，无需 Swift、ffmpeg、Docker 或本地模型。生成器只在维护视频 fixture 时使用。

计量映射依据：[Anthropic 缓存输入口径](https://platform.claude.com/docs/en/build-with-claude/prompt-caching)、[Gemini usageMetadata](https://ai.google.dev/api/generate-content)。Anthropic input 加上两种独立缓存输入一次；Gemini candidates 加 thoughts 作为 output，reasoning 留作子集；OpenAI 缓存/推理子集不重复累计。原始 usage 与映射版本始终保留。

复现命令：

```sh
TEST_REPORT_FILE=output/vitest/unit.json pnpm exec vitest run tests/unit
TEST_REPORT_FILE=output/vitest/contract.json pnpm exec vitest run tests/contract
```

2026-09-08 初轮 Contract 33 PASS / 1 FAIL：重定向拒绝路径重复关闭 undici Agent，产生 `The client is destroyed` 覆盖原始拒绝原因；已修为幂等关闭并原断言回归。进一步像素检查发现旧 PNG 仅文件头可识别，实际解码错误 `vipspng: libpng read error`；已换成本机生成有效文件，同时增加损坏但头可识别的负例和完整像素断言。不得把这两次失败从交付报告中省略。完整项目的数据库、权限、SSE 恢复、Worker 崩溃恢复、存储读写和浏览器测试由其他套件验证；本套件并不覆盖 80 条验收矩阵的全部条件。
