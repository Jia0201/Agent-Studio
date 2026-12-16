# 智能体创建策略的数据库接入

> 这是当时的实施记录。旧库、双版本脚本和切换开关已退役。当前环境参见[正式结构切换](2026-12-15-platform-cutover.md)和[运行说明](../../studio-deploy/TEST-DATABASES.md)。

本文记录第一轮验证。后续已接通官方服务个人会话的团队委派确认，见[委派确认与独立预览](2026-12-14-agent-tool-confirmation.md)。外部写工具仍未开放。

## 数据边界与变更前置步骤

沿用平台的 MySQL 8.0 和配置版本写者。仅在经过批准的随机 studio_fixture_ 合成源库、目标库和两个事件分片上演练。现有云端平台库、官方执行服务的 PostgreSQL、真实账号和历史业务数据都不在本次写入范围内。线上部署和已有库的升级需另行授权。

1. 新建独立空目标时，按 [MySQL 8 演练](2026-12-13-mysql8-exercise.md) 在目标安装新版 v3/schema.sql，安装其他已有 DDL，并在目标安装 v3/agent-builder.sql。带首页创建记录的合成源库另安装 V006__agent_builder.sql。没有首页会话的旧库允许将其迁入空的首页表。完整迁移仍按冻结源库和事务对账流程执行。
2. 已有 v3 目标在启用新配置前，先暂停配置写入，做一致性备份并在独立环境试恢复。核对当前架构和修订计数。仅提取 v3/schema.sql 中 CREATE TABLE studio_agent_strategy 这一段，在独立副本演练。禁止在已有库重放整个 schema.sql。已有版本没有 execution 时不补造策略。若历史已有带策略的版本，使用全量并行迁移重建投影并按修订核验，不能跳过。v2 兼容路径保留现有版本快照格式，结构化策略表在 v3 生效。
3. 在副本上验证每个策略修订号唯一，配置、成员、负责人、限制、委派、绑定及摘要与回读一致。检查首页幂等重放、失败整笔回滚、越权、旧修订和发布回读。未通过时不改指针。源库和历史 ID 保留。
4. 切换前停止演练进程即为回退，保留隔离库。切换后若已产生新写入，先停写备份并核对增量，确保旧端可以安全读取后再切换。旧程序无法理解新增策略时禁止直接用旧程序运行该修订。不得在回退时自动删库、删表或重放未确认操作。

## 数据归属

配置修订是写入权威。studio_agent_config 的预算、入口和不可变字段树与 studio_agent_strategy、studio_agent_member、studio_agent_delegation、studio_agent_binding 在同一事务写入。策略按租户、空间、Agent、修订一对一，不记录实际讨论、工具调用和任务进度。这些事实属于执行引擎。首页创建对话和命令幂等由原 Builder 表管理。发布仍引用固定修订。

## 创建、保存与编译

- 首页通过 `/api/agent-builder/sessions/{id}` 保存对话、变更提案与确认状态，用户点击保存后才创建或更新应用。已有保存回执的会话继续更新原 Agent ID。成员的模型别名仅用于模型上下文，不改写草稿中的真实 ID。
- 操场通过 `POST /api/agent-applications` 创建，`PATCH /api/agent-applications/{id}/draft` 携带原修订号更新。首页和操场共享配置写者。相同幂等键返回原回执，过期修订拒绝写入。切换负责人后需重新授权，不能继承旧负责人可调度的成员。
- `studio_agent_strategy` 保存计划、重新规划、展示和共享进度、讨论、互审、改派、并发和轮次。加载配置时在同一次查询核对策略与快照，不一致时禁止运行。迭代、总超时和用量预算沿用 `studio_agent_config`，空值继承，零值保留。历史无策略版本沿用原语义。
- `studio_compiled_snapshot` 和 `studio_model_pin` 保存编译结果和模型引用。策略版本与传统编译使用不同的缓存键。执行扩展从内部鉴权接口读取固定模型指纹，入口成员才接收这份策略。退役旧版本前需同时保留历史所用的扩展和密钥解析能力。
- 新策略运行需在安装匹配的 AgentScope 2.0.5 扩展后，为 Java 平台启用 `STUDIO_EXECUTION_STRATEGIES_ENABLED=true`。多成员还需要已有的 `STUDIO_FIXED_TEAM_ENABLED=true` 及固定团队补丁。默认保持关闭，未启用时可保存，执行前明确报错。关闭开关会阻止新的策略编译，不能替代停止已接收任务或撤回已发生的副作用。
- 工具消费仍须通过原只读授权边界。关键操作的审批后续跑未接入，不能以批准创建草稿代替批准外部动作。共享的是明确的进度与被指定的前序结果，团队没有跨成员读写数据库的权限。
- 对话页仅显示当前运行、入口成员的明确成功计划回执。计划步骤数是上限。启用讨论或互审不会强制遍历成员，跨成员复核需要至少两个被授权的不同成员。

## 验证与复现

在 project 根目录使用项目锁定的构建工具。常规回归前不注入任何数据库演练变量。

```sh
(cd studio-contracts && npm test)
(cd studio-web && pnpm build)
(cd studio-deploy && python3 -m unittest test_preview_environment)
./mvnw -pl studio-platform-java -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=AgentCreationFlowTest,AgentStrategyContractTest,ModelPinContractTest,CreationExecutionTest,BuilderStoreTest,AgentBuilderTest,AgentApplicationsApiTest,AgentApplicationVersionTest,AgentPublicationsTest,CompiledTeamDefinitionTest,CompiledSnapshotsTest,PlanProgressTest,BuilderRuntimeTest test
./mvnw -pl studio-agent-java -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ExecutionMiddlewareTest,StrategyPolicyTest,ExtensionRegistryTest package
```

以下仅用于**另行批准的新演练**。每次执行 PlatformMigrationTest 的远程用例都会新建 4 个合成测试库，不得用于重试已完成的演练。用受保护的测试环境注入 STUDIO_FIXTURE_MYSQL_HOST、STUDIO_FIXTURE_MYSQL_PORT、STUDIO_FIXTURE_MYSQL_USER、STUDIO_FIXTURE_MYSQL_PASSWORD，数据库需为支持 TLS 的 MySQL 8.0。先构建 studio-web，使用已安装的 Playwright Chromium 或指定 STUDIO_BROWSER_EXECUTABLE。可选的数据面检查使用已打项目补丁的官方包，仅对本机受控模型开放临时回环端口。

```sh
export STUDIO_FIXTURE_WEB="$PWD/studio-web" STUDIO_FIXTURE_BROWSER=true
STUDIO_FIXTURE_DP_CP="$(sh studio-deploy/tests/prepare-strategy-check.sh "$PATCHED_DATAPLANE_JAR")"
test -n "$STUDIO_FIXTURE_DP_CP" || exit 1
export STUDIO_FIXTURE_DP_CP
evidence="$(mktemp -d "$PWD/output/runs/agent-create.XXXXXX")"
export STUDIO_FIXTURE_POLICY_OUTPUT="$evidence/strategy.json"
./mvnw -pl studio-platform-java -am -Dtest=PlatformMigrationTest -Dsurefire.failIfNoSpecifiedTests=false test
unset STUDIO_FIXTURE_MYSQL_HOST STUDIO_FIXTURE_MYSQL_PORT STUDIO_FIXTURE_MYSQL_USER STUDIO_FIXTURE_MYSQL_PASSWORD
STUDIO_FIXTURE_STRATEGY_INPUT="$evidence/strategy.json" ./mvnw -pl studio-agent-java -am \
  -Dtest=CompiledStrategyTest -Dsurefire.failIfNoSpecifiedTests=false test
```

启动平台使用 [独立后端入口](../../studio-deploy/BACKENDS.md)，配置文件指向已验收的目标库并启用相符的 V3 配置。切换前检查来源、版本、节点号和最新备份。本次未变更共享服务的连接或开关。

## 本次实测记录

2026-12-14，`studio-v2` 的并行开发工作树，基线 `8b5e892`。使用独立构建副本。以下结果分别取得，不把分段验证算作已部署的完整 Service 验收。

| 范围 | 实际结果 |
| --- | --- |
| MySQL | 8.0.46，连接要求 TLS。仅建四个获批的随机隔离库，实测迁移、回滚、登录、历史读取、权限和配置写入。PlatformMigrationTest 两项通过。后续复测只向该隔离目标库补充新的合成身份和配置，未重复建库或重跑迁移。 |
| 页面与接口 | Chromium 1440×900，缩放 100%。首页会话和操场都经过真实 Java HTTP 路由及 MySQL，分别保存 23 步上限；更改操场上限至 27 后保存为第 2 修订，刷新读回 27，第 1 修订仍为 23。按测试身份查到两个应用、三个对应策略版本，均共享进度。 |
| 创建与发布 | 验证重复请求、过期版本、跨租户、空间与用户隔离，非主成员担任负责人、零预算、指令 Skill 和 MCP 版本绑定。发布使用受控注册回执，后续编辑未移动已发布指针。MCP 目录使用受控解析，未向业务 MCP 发请求。 |
| 数据面 | 使用官方 Service 2.0.5 数据面包中的 ManagedTeamAssembler 和 SessionEventMapper。入口和子成员通过模型 SPI 从平台受保护的内部接口读取数据库固定版本。受控流式模型收到 5 次请求，子成员收到共享进度，负责人读取子结果并汇总。真实工具事件经 Java 平台转换为 0/1、1/1 两条进度。27 是允许步骤上限。先使用编译类验证，随后在同一合成修订使用打包扩展和指定 2.0.5 模型 JAR 复验。 |
| 其他模式 | 独立官方框架用例覆盖 ReAct、Plan、RePlan、讨论、互审、未选成员不执行、零预算及用量缺失。 |
| 回归 | Node 合同 218 项通过。Spring Boot 平台定向回归 71 项通过、1 项远程演练跳过，远程演练已单独执行。Java 合同定向 2 项通过。studio-agent-java 打包测试 34 项通过，另有策略边界 4 项通过。预览环境变量隔离 4 项通过。平台与执行扩展打包通过，前端类型检查和构建通过，12 项边界测试、258 项单元和组件测试、3 项受控接口的浏览器回归均通过。 |

自动化界面截图位于 `studio-web/output/create-review/mysql-home-1440.png`、`mysql-create-1440.png` 和 `mysql-edit-1440.png`。初次测试装配缺少工作台概览、设计文档和资源入口，曾出现 501。补齐这三项的真实查询路由后增加了平台 5xx 断言，复测通过。单独的运行框架目录没有接到这个测试代理。

首页测试从合成首轮对话开始。创建者编辑、保存、刷新走真实接口。自然语言提案另用受控输入验证。真实厂商模型、完整在线控制面与调度器、PostgreSQL 服务会话恢复、外部写操作确认后续跑、生产部署和 Docker 未验收。官方数据面测试通过管道传入编译结果，采用临时会话和内存状态，没有把合成运行写成共享历史。
