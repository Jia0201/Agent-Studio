# studio-contracts

2026-11-02 增量：现有合同已增加体验应用/消费者、Skill 草稿文件与校验、MCP 工作区及固定团队。Node 119 项和 Java 11 个测试方法通过，Java 方法内消费共享正反例；详细边界见 `../studio-platform-java/docs/EXPERIENCE-WORKSPACE-INCREMENT-20261102.md` 与 `../studio-platform-java/docs/SKILL-REFERENCE-INCREMENT-20261102.md`。这不是在线服务或 Live 厂商验收。Java 可用 `-Dstudio.build.directory=<绝对目录>` 隔离构建输出，默认仍为 `target`。

以下保留初始 G1 范围说明，旧测试数和待办不作为当前验收结论。

Agent Studio 的独立合同项目。包含 G1 MCP binding、Agent definition JSON Schema 与兼容样例，
以及独立工作台需要的 legacy TypeScript 合同；不代表运行、身份、发布和 H5 合同已经迁移完成。

```text
schemas/     语言无关 JSON Schema（显式版本）
fixtures/    正反例与边界值，不包含真实业务数据或凭据
test/        JavaScript/Ajv 合同校验
typescript/legacy/  保留旧 API 语义的 TypeScript 合同，不包含 ORM 或业务实现
```

运行：Node >=22.12，`npm ci --ignore-scripts`，`npm test`。
依赖锁定在 `package-lock.json`。`npm pack` 可生成合同制品；不直接导入兄弟项目业务源码。
本轮 10 项 JavaScript 测试通过；Java 同样例校验工程位于 src/，完整合同发布流程尚未完成。

前端通过 `@agent-studio/contracts/legacy` 及其子路径引用兼容合同。
其中 Python 引擎标识仅描述旧 API，不能用于标记新的 Java 执行。
legacy 类型目前由旧合同提取，后续修改必须维护兼容性，不得静默改变历史事件含义。

`catalogHash` 在本阶段样例中只校验结构，运行时实际目录哈希和授权子集验证待服务实现。
`approvedReadOnlyTools` 必须由受信控制面批准，不能仅凭上游工具的 `readOnlyHint` 决定权限。
固定配置是部署投影，不引入新的业务配置写入权威。

使用上层 `project/` 的统一 Git 仓库和 `studio-v2` 分支；独立构建及合同制品边界不变，未发布包。

模型参数的唯一白名单来源为 `fixtures/agent-model-parameters.json` 的 `adapters`。修改后运行
`python3 studio-contracts/generate_model_parameter_keys.py`（仓库根目录），生成两端 Java、Python 白名单及 adapter schema；
`--check`、Node 合同测试及 Python 合同测试会检查漂移。共享 `adapterCases` 同时覆盖 schema、平台保存、Java transport 和 Python 参数边界。

Agent 定义的模型是资源引用，通用 schema 无法直接得知 adapter。平台保存时解析固定模型版本后，使用
`openaiParameters` / `openairesponsesParameters` / `anthropicParameters` 子定义。Anthropic 预算与 `max_tokens`
的数值比较由运行校验完成（标准 JSON Schema 不支持跨字段数值比较）；对应样例以 `schemaValid` 标明结构校验的边界。
