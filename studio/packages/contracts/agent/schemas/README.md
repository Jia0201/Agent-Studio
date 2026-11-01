# Agent 执行机器合同

新增的四个 `agent-*-snapshot` / `agent-*-execution` JSON Schema 由 Zod `toJSONSchema` 机械生成；`tests/contract/agent-execution-wire.test.ts` 比较完整生成结果，变更 Zod 后未更新文件会直接失败。

- `agent-frozen-snapshot`：数据库冻结快照，不包含 API Key。
- `agent-authorized-snapshot`：仅每运行内部授权读取的传输响应，额外携带 `snapshotHash` 和动态 `members[].model.apiKey`；禁止写回数据库、日志或前端。
- `agent-register-execution`：实际 Runtime 身份与镜像摘要，不将启动请求的期望值伪装成实际值。
- `agent-finish-execution`：终态为成功、失败、用户取消或未知；不把 HTTP 202 当作完成。

来源为 `../executions.ts` 与 `../execution-wire.ts`。固定数据为 `../fixtures/agent-execution.json`，仅包含明确测试占位密钥，不是真实厂商凭据。TypeScript 与 Python 的 `tests/test_execution_wire.py` 读取同一份 fixture。

运行 `pnpm exec vitest run tests/contract/agent-execution-wire.test.ts` 和 `cd apps/agent-runtime && uv run pytest tests/test_execution_wire.py` 检查。回归保留两次正式链路暴露的字段问题：缺少 `snapshotHash`、`parameterDefinitionVersion` 错用字符串。HTTP 请求模型严格拒绝额外字段；Pydantic 序列化不会输出动态 API Key。

机器合同验证与真实队列/数据库/框架执行测试分开；此 fixture 通过不等于生产运行通过。原 G0 `agent-event`、`agent-run-start` 合同保留，不由本次生成覆盖。
