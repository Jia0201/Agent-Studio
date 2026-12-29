# 2026-12-27 评测中心与批量执行

关联[决策 0006](../decisions/0006-evaluation-batches.md)、[访问合同](../../studio-contracts/docs/evaluation-access.md)、[执行网关](evaluation-agent-gateway.md)和[待办](evaluation-backlog.md)。

## 工作台

- `studio-web/src/layout/AgentSidebar.tsx` 和 `src/features/eval/EvalCenterWorkspace.tsx` 将评测中心分为评测、评测集、模板与评分器。旧入口参数可以继续打开 Skill 和模板。
- `/evaluations` 左侧搜索和选择智能体。右侧显示描述、评测方式、评测集、候选版本、可选基线、评测助手模型、重复和上下文选项、历史报告与复核。生成、新建、Trace 挖掘各有独立页面。移除首页 YAML/ADK 导入、导出按钮与用例预览。
- `SeedWorkflow` 按资料、种子集、扩写与人工确认推进，保存评分标准与版本。手工录入支持批量粘贴。Trace 按智能体展示用户输入和回复，勾选完整的记录后创建回归集。保留来源标识。
- `/evaluations/datasets` 由 `AgentDatasets`、`SkillDatasets`、`KnowledgeDatasets` 展示三类数据。智能体表格可查原问题、前序轮次、预期、工具要求、实际结果、基线与来源。整套搜索后按页读取报告分片。当时 Skill 分开显示离线与沙箱结果，后续改为[发布版实测](2026-12-30-skill-evaluation-live.md)。知识库显示命中名次与文档标识。
- `/evaluations/templates` 在模板页直接选择所属智能体，一键生成后转入对应的评测集。工作台使用空间与登录身份隔离查询缓存。

## 服务、配置与数据

- `studio-contracts/schemas/evaluation-agent.v1.schema.json` 增加上下文轮数、任务计数、资源检查和报告组装约定。更新协议样例、前端类型和拒绝请求测试。
- `studio-platform-java` 的 `EvaluationApi`、`EvaluationWorkflow`、`EvaluationReceipts` 管理受理、版本复核、回执与进度。`EvaluationBatch` 使用 `StudioExecutors` 的独立用例池。`EvaluationAgent` 复用受控会话，`EvaluationChecks` 与 `EvaluationSkillRunner` 检查知识检索和已授权的 Skill 脚本。
- `studio-eval-java` 的 `EvalHttpHandler`、`JudgedTrials`、`BatchReports`、`ResourceChecks`、`EvalRepository` 校验分片覆盖、顺序、重复项和所属版本。沿用已有存储，在目录中过滤分片与其他资源类型。没有手动改数据库表。
- `studio-deploy/application.yaml` 统一评测请求大小，默认 16 MiB。平台 `src/main/resources/application.yaml` 默认响应 32 MiB，用例池 4 个线程、32 个排队位置，机评每批 128 个执行结果，超出请求大小继续拆分。并发配置和任务总量相互独立。
- 智能体只记录已观测的工具名与顺序，未采集原始工具参数与返回值。脚本按标准输出匹配，流程和文件条件转待复核。知识检索核对指定片段或文档名。人工判断和业务副作用验证的后续范围见待办。

## 验证

以下为本次变更时的验证记录。`$out` 代表仓库根目录下 `output/` 中的独立临时目录，未覆盖其他模块的预览产物。

| 范围 | 命令与结果 |
|---|---|
| 平台与评测 | `./mvnw -o -pl studio-eval-java,studio-platform-java -am -Dstudio.build.directory="$out/build" -Dtest='Evaluation*Test,ExperimentEngineTest,EvalSpringBootIntegrationTest,EvalYamlConfigurationTest,StudioExecutorsTest,EvalBatch*Test' -Dsurefire.failIfNoSpecifiedTests=false test`，平台 56 项、评测 29 项通过。含 51 条合成用例、并发重叠、幂等重放、分片校验与上下文计数 |
| 评测打包 | `./mvnw -o -pl studio-eval-java -am -Dstudio.build.directory="$out/build" -Dtest='*Test' -Dsurefire.failIfNoSpecifiedTests=false package`，评测 60 项、共享契约 35 项通过。评测测试与上一行有重叠 |
| 契约与配置 | `studio-contracts` 下 `node --test test/evaluation-agent.test.mjs` 15 项通过，含万次计数和非法字段拒绝。`studio-deploy` 下 `python3 -B -m unittest test_backend_profiles` 19 项通过 |
| Web | `studio-web` 下 `pnpm exec vitest run src/features/eval src/features/agents/__tests__/EvalWorkspace.test.tsx src/features/studio/__tests__/StudioShell.test.tsx src/layout/__tests__ --maxWorkers=2`，11 个文件共 95 项通过。覆盖万条模拟数据跨批查找、跨页定位智能体、模板、工作流和资源检查。`pnpm test:boundaries` 15 项通过 |
| 交付检查 | `pnpm typecheck`、`pnpm exec vite build --outDir "$out/delivery"` 均通过，构建提示共享 UI 分包约 538 kB。`python3 -B studio-deploy/check_source_secrets.py --include-dist` 未发现凭据，独立 Web 产物的 96 个文本文件和评测包内的 66 个应用条目另行扫描，均无发现 |

复用已登录的主浏览器和已有平台。核对了 3 个二级菜单、智能体列表、版本和规则、用例表格、模板目标选择与可用按钮、Skill 数据和知识库选择。按智能体筛选 Trace 后，只有问答完整的记录可选。初始知识库接口失败，独立评测进程仍使用旧包。仅更新并重启本地评测服务一次，健康检查返回 200，主浏览器恢复知识库列表及新建页。未重启共享平台、执行网关或另开浏览器。

本轮没有提交真实评测、写入业务数据或执行沙箱脚本。未执行真实千次或万次负载，未启动多分辨率浏览器套件。共享平台在检查时使用稍早的包，涉及前序语境去重、知识库创建幂等键必填和脚本摘要字符边界的最后修改需随平台下一次统一发布加载。未部署至线上。

## 回退

先暂停新提交并按原请求号核对在途任务。回退工作台和平台时，仅撤销本次评测模块、相关配置与导航差异，保留其他并行变更。若需恢复本地评测服务，先根据部署记录核对上一版评测包的完整摘要，再执行 `python3 -B studio-deploy/local_stack.py stop --components eval`。将已核验的评测包恢复到 `studio-eval-java/target/`，执行 `python3 -B studio-deploy/local_stack.py start --components eval`。验证健康和旧版报告读取。保留新报告及回执，旧版不支持分片汇总和资源检查时暂时停用相应入口。
