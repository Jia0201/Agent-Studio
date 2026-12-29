# 2026-12-30 Skill 评测使用发布版本执行

关联[评测决策](../decisions/0006-evaluation-batches.md)与[评测访问合同](../../studio-contracts/docs/evaluation-access.md#skill-智能体实测)。本次变更只涉及评测链路，未升级共享依赖。

## 用户操作和接口

1. 在评测中心选择 Skill，导入已发布版本或把文档模板关联到一个已发布版本。填写触发问题和是否应触发，或填写任务输入和预期关键词、流程要求。单独执行脚本时使用 JSON 对象及预期关键词。
2. 选择挂载相同 Skill 版本的智能体发布版。按需选择配置一致且未挂载该 Skill 的基线。有功能用例时选择机评模型及阈值，确认目标运行次数与机评次数后提交。
3. 通过实测记录检查每轮触发、耗时、回答摘要、断言和机评依据。展开执行依据查看运行编号。触发 F1 仅计可判断的轮次，按原始计数合并分片。功能通过率差只比较双方均有明确结论的用例。无法归属的通用加载、缺失事件对或需要检查文件的用例待人工核对。报告不估算模型用量。实测结果不会自动发布智能体。

工作台的 `SkillEvalPanel` 和 `SkillDatasets` 共享实测表格。`POST /api/eval/v1/checks/jobs` 新增 `kind=skill_agent`。平台的 `EvaluationWorkflow` 核验修订、样例与执行计数，`EvaluationSkillRunner` 校验发布快照，`EvaluationSkillTrial` 使用统一执行入口。目标只接收问题，评测助手接收目标回答和评分依据。按原任务号查询回执，所有重连续订原运行。

评测服务的 `SkillAgentReports` 校验认证平台写入的批次、轮次和运行编号。结果复用实验表及类型化明细，不迁移数据库。平台与评测服务均对旧 `POST /v1/skills/runs` 返回 410，原表仅用于历史读取。旧模拟分从当前评测中排除。脚本检查仍需现有沙箱审批。

评测请求体大小统一为 4096 至 16777216 字节。若原平台单独使用更小值，部署前需对齐 `STUDIO_EVAL_MAX_REQUEST_BYTES`。模块说明同步修订构建目录、服务认证、方法来源与历史报告说明，公开记录移除本机归档标识与测试对象明细。

## 验证和范围

从仓库根执行。构建输出和测试缓存使用独立目录。下列命令列出等价的专项范围。

```sh
mkdir -p output
out="$(mktemp -d "$PWD/output/eval-skill.XXXXXXXX")"
./mvnw -o -pl studio-eval-java,studio-platform-java -am -Dstudio.build.directory="$out/build" \
  -Dtest='Evaluation*Test,ExperimentEngineTest,EvalSpringBootIntegrationTest,EvalYamlConfigurationTest,EvalTypedValuesTest,EvalMigrationTest,SkillAgentReportsTest,PlatformEvaluationPropertiesTest,EvaluationSkill*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
(cd studio-contracts && node --test test/evaluation-agent.test.mjs)
(cd studio-web && pnpm exec vitest run src/features/eval src/features/agents/__tests__/EvalWorkspace.test.tsx --maxWorkers=1)
(cd studio-web && pnpm exec tsc -p tsconfig.app.json --noEmit && pnpm exec vite build --outDir "$out/web")
```

- Java 平台 61 项、评测服务 59 项通过。使用隔离 H2、内存文件存储和本机测试网关。发布 Skill、核验摘要、挂载版本和注册复用均走平台代码。在两种隔离模式下核对 WebSocket 提交与订阅，拒绝额外更改系统提示词的基线。模型响应与事件来自受控测试端。服务测试核对旧入口、证据缺失、跨空间、重复编号与分片组装。
- 契约 17 项、工作台 90 项通过。前端测试使用隔离配置及单工作线程。TypeScript 检查和 Web 构建通过，共享 UI 分包存在大小提示。
- 使用项目凭据规则检查评测相关的 154 个文件、本次构建的 2 个评测 Web 产物和 88 个 Java 构建条目，无命中。68 个本地文档链接路径均可解析。检查范围不含全仓发行包、镜像及第三方依赖。
- 未切换共享服务、调用外部模型、运行真实脚本或进行主浏览器验收。未做千次负载或全仓依赖复核。统一部署后需用实际挂载版本分别核对触发、未触发、功能和可选对照，刷新后复查报告和对应运行编号。

## 上线与回退

配套部署评测服务、平台和工作台，使用相同版本的评测契约。若出现版本错配、重复发送或报告缺行，暂停新建实测任务，按原任务号回读在途状态。成套恢复此前验证的制品，同时在入口保持禁止旧模拟写入。保留已有报告、分片和任务回执，不清库、不盲目重放。
