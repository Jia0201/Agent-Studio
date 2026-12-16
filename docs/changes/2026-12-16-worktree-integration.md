# 外部 Agent 草稿、Anthropic 与数据库访问

基于主工程 `ac6d4b0` 和 `wip/agent-protocols` 工作树的 57 项未提交文件差异。23 项在主工程已有对应实现，5 项仅服务旧版登录表和存储过程。其余按当前接口、关系表和 AgentScope 2.0.5 的执行方式适配。保留原工作树供核对。

## 用户可见变化

- 从 Agent 操场的“外部接入”保存连接草稿后，可以刷新、搜索、继续编辑。业务目标、地址和原配置一起保留。服务端检查所属租户、空间及用户。重复请求复用回执，修订冲突时页面保留输入。历史版本可通过[工作台接口](../../studio-contracts/README.md)读取。
- 连接草稿只做本地格式校验。保存不会访问用户填写的服务，连接、凭据、能力保持未验证，执行关闭。草稿和幂等回执复用现有资源、版本及业务请求的关系存储。无需建表或安装旧存储过程。
- 创建助手及 AgentScope 的固定模型支持 [Anthropic Messages](../../studio-contracts/docs/agent-builder.md#创建助手和-agentscope-的模型协议)。继续使用平台固定的模型、凭据版本和地址。工具调用必须收到完整事件并通过授权检查，断流不自动重发。Pi 和 ADK 保持原限制。

## 平台行为

- 复用限流与登录检查的连接。限流计数先提交，密码校验期间释放连接，签发会话前重新检查账户。保留验证码一次性使用、失败审计和旧会话撤销。清理过期验证码由发放动作触发，空闲时无轮询。
- 请求日志记录 JDBC 连接等待、持有、执行及事务指标，不采集语句和参数。连接持有时间包含执行时间，两者不能相加。模型任务启动恢复默认开启，配置见[平台说明](../../studio-platform-java/README.md#模型恢复与请求诊断)。
- 模型对话的首个排队事件由带尝试标识和初始序号条件的更新占用序号，再在同一事务写分表。拒绝重复、已归档或过期尝试。后续事件沿用原有写入方式。

## 验证

在项目根目录，使用仓库规定的 JDK 23、Maven Wrapper、Node 和 pnpm，以及已安装的锁定依赖。以下命令使用合成数据，不设置外部集成环境变量。

```sh
./mvnw -pl studio-platform-java,studio-agent-java -am verify
pnpm --dir studio-contracts test
pnpm --dir studio-web test
pnpm --dir studio-web build
(cd studio-deploy && python3 -B -m unittest test_backend_profiles test_preview_environment test_source_secrets)
python3 -B studio-deploy/check_business_storage.py
python3 -B studio-deploy/check_source_secrets.py --include-dist
git diff --check
```

跨服务团队策略测试可用平台测试生成的合成输入单独复核。文件留在本机。

```sh
mkdir -p output/port-check
policy="$PWD/output/port-check/team-policy.json"
STUDIO_FIXTURE_POLICY_OUTPUT="$policy" ./mvnw -pl studio-platform-java -am \
  '-Dtest=CompiledSnapshotsTest#teamPolicySurvivesRelationalRoundTripWithoutSerializingTheTeamAsText' \
  -Dsurefire.failIfNoSpecifiedTests=false test
STUDIO_FIXTURE_STRATEGY_INPUT="$policy" ./mvnw -pl studio-agent-java -am verify
```

- Java 合同 21 项通过。平台 725 项通过，10 项条件测试跳过，涉及审批、MySQL 迁移、资产、图片分析、OCR 和知识引擎。执行服务常规运行 103 项通过，团队策略测试未提供输入时跳过，补入合成输入后 104 项全部通过。
- Node 合同 309 项、工作台边界 12 项、工作台单元与组件 465 项、部署配置和敏感信息规则 25 项通过。工作台类型检查与生产构建通过，仍有大分块提示。
- 用隔离 H2、合成账户、Java 工作台及生产前端包进行浏览器验证。登录、首次保存 201、刷新、带修订号修改 200、历史接口读取修订 2 和 1 均成功。页面截图与请求摘要仅在本机 `output/port-check/dialog-live/`。验证码发放借连接从 2 次降到 1 次，错误验证码登录从 4 次降到 1 次，正常登录使用 2 次。未测线上延迟。
- AgentScope 使用本机受控 Messages 服务，完成调用只读测试工具、回传工具结果和收到最终答复。未连接真实模型厂商、真实业务 MCP 或远程 MySQL，未部署。
- 独立包依赖检查仍报告平台及执行服务已有的循环依赖。用 `jdeps` 比较编译结果，平台只增加持久化包对日志包的依赖，没有形成新循环，执行服务包之间的依赖未变。

## 回退

如已部署，先停用外部草稿编辑和新建 Anthropic 绑定，待在途运行结束，再配套恢复上一个工作台、平台与执行服务制品及原环境设置。保留已保存的草稿、版本和历史记录。旧执行服务不消费新增协议的绑定，禁止静默换模型或重放未知结果。
