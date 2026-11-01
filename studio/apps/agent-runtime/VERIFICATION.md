# WP-04 AgentScope 最小验证报告

日期：2026-09-22  
合同版本：`agent-contract/0.1.0`  
Python：`3.12.14`  
AgentScope：`2.0.8`

## 结果

| 检查项 | 状态 | 证据 |
|---|---|---|
| 依赖锁与安装 | PASS | `uv lock` 解析 104 包；`uv sync --frozen --all-groups` 成功，包含 `service`/`apscheduler` |
| model → tool call → tool result → 下一轮 | PASS（Mock） | `test_model_tool_result_and_next_reasoning_round`，实际两次模型边界调用并断言 tool result |
| Skill 加载 | PASS（Mock） | `test_local_skill_is_loaded_without_execution`，实际使用 `LocalSkillLoader` 和 Toolkit 指令装载 |
| 压缩辅助调用与 usage | PASS（Mock） | `test_compression_helper_call_preserves_usage`，断言辅助调用以及 123/45 token、cache usage |
| 记忆注入边界 | PASS（Mock） | `test_memory_injection_is_limited_to_workspace_owner_and_member`，跨 owner/workspace 内容未进入 AgentScope 请求 |
| 取消/中断 | PASS（Mock） | `test_cancellation_interrupts_local_model_wait`，等待中的模型仅调用一次并结束为 `interrupted` |
| 两成员独立边界 | PASS（Mock） | `test_two_members_keep_model_prompt_and_context_boundaries`，模型、提示词、输入互不串用 |
| Runtime 健康/启动合同 | PASS（本地合同） | Bearer 鉴权、精确 schema、同请求幂等、异摘要冲突、安全 422 共 3 项 |
| 事件映射骨架 | PASS（本地合同） | 仅映射冻结事件族；Runtime 不分配 `eventSequence/receivedAt` |
| Skill 受控加载 | PASS（Fake Control Plane） | 只接受 instruction-only、无脚本的不可变资源版本 |
| MCP 同名工具隔离 | PASS（Mock） | `crm.search` / `knowledge.search` 分别绑定连接版本；裸 `search` 被拒绝 |
| 记忆候选/注入 | PASS（Fake Control Plane） | 仅 selected 版本进入上下文，未选候选不进入请求 |
| 记忆提交 CAS | PASS（Fake Control Plane） | revision=4 更新到 5；旧 revision 返回冲突且不覆盖 |
| final_request 捕获 | PASS（Mock） | omit 系统提示词；temperature=0、false 保留；失败标 `not_captured` |
| 双重重试防护 | PASS（Mock） | platform-owned 调用在 Runtime 重试入口被拒绝 |
| Python lint | PASS | `uv run ruff check src tests` |
| Python compile | PASS | `uv run python -m compileall -q src tests` |
| Python tests | PASS | `uv run pytest -q`：15 passed |
| 共用 fixture | PASS | `uv run python ../../packages/contracts/agent/validate_fixtures.py` |
| Python package build | PASS | `uv lock --check && uv build`，wheel 与 sdist 构建成功 |
| Live 模型/工具 | BLOCKED | 未取得本轮真实凭据、操作范围和预算授权 |
| 重启后持久恢复 | NOT IMPLEMENTED | 仅验证本地中断；恢复必须依赖 WP-03 的冻结快照、epoch 和操作账本对账 |
| 任意 token 级恢复 | UNSUPPORTED | 仅允许合同定义的安全边界检查点 |

测试有一条 Starlette `TestClient` 对 anyio 旧 alias 的弃用警告；不影响断言，且不通过放宽或跳过测试消除。

## 运行命令

```bash
cd apps/agent-runtime
uv sync --frozen --all-groups
uv run ruff check src tests
uv run python -m compileall -q src tests
uv run pytest -q
uv run python ../../packages/contracts/agent/validate_fixtures.py
uv lock --check
uv build
```

## 边界

- 没有真实模型/MCP调用、数据库迁移、Redis/MinIO 访问或部署。
- Runtime 不持有 MySQL、Redis、MinIO 管理凭据；本切片只读取内部 Bearer 身份。
- 准入注册表是进程内骨架，不作为业务事实源；重启后必须向 Node 控制面对账。
- 没有复制可编辑厂商目录，也没有实现自研 ReAct。
- Skill 脚本与本机 stdio MCP 明确拒绝；第二批不提供任意代码执行器。
