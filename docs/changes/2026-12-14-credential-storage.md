# 平台凭据、业务存储与离线迁移

> 这是当时的实施记录。旧库、双版本脚本和切换开关已退役。当前环境参见[正式结构切换](2026-12-15-platform-cutover.md)和[运行说明](../../studio-deploy/TEST-DATABASES.md)。

本次目标是移除源码中的真实基础设施地址、禁止保存完整或部分模型及 MCP 密钥明文、为旧 JSON 编译产物提供关系库迁移。所有转换先在合成数据验证。未批准实际迁移，禁止对现有业务环境直接执行以下操作。

## 数据处理与回退次序

1. 盘点旧平台 V2 主库、模型固定版本目录、编译文件、对象存储版本及已有 V3 副本。停写并快照，源库和文件只读，备份加密隔离，单独保管原加密主密钥。先在独立环境验证完整恢复，不能用新随机密钥覆盖原密钥。清点所有账号、授权、已发布和在途版本、幂等回执、事件序号、MCP 授权及撤销记录。
2. 依照 [MySQL 8.0 操作手册](2026-12-13-mysql8-exercise.md) 在新空库建立匹配版本的关系表、兼容视图和事件表。使用有时限的独立迁移账号。源端只读，目标仅写新数据。新版 V3 已有值节点、业务明细、模型固定版本和编译快照表，不另建平行业务权威。旧凭据列若缺少有效密文、发现明文或无法判定归属则停止切换，交由所有者重新签发或补齐材料。旧显示掩码只允许脱敏到固定符号，重新计算受影响的目标摘要并验证，原始数据不动。
3. 在停止新写入的目标库导入旧模型和编译文件。先核对配置归属、历史版本、文件摘要、固定模型来源与工具授权，不支持的格式、来源不明或冲突时拒绝。再次运行只对照已有相同版本。技能归档、观测、评测和 MCP 分别遵循各自的备份和迁移流程。官方 AgentScope 内部持久化、静态协议 Schema、依赖清单与只读部署配置不作为平台业务记录迁移。
4. 核对每张表的记录数、字段还原、历史配置摘要、每个模型指纹、编译结果、密文可解密性、失效凭据和租户空间边界。关闭旧文件回读后复验。只允许一个运行写者。所有核对通过后需另行批准才能切换连接、启动应用或处理原文件。
5. 失败先核实提交状态，再隔离失败目标，旧库继续保留。未在新库产生业务写入前可切回原版本和原连接。产生新写入后先停写、快照、对账和处理增量，再回切。早期版本不能读取新加密格式，禁止单独降级二进制。不要将旧令牌重新启用或将归档文件放回公开目录。

## 各服务的写入边界

| 范围 | 当前代码 | 历史处理 |
|---|---|---|
| Java 平台 | V3 保存账号、角色、Agent 及成员、模型、发布版本、Skills、MCP 关系、体验配置和业务回执。业务主表和明细按领域建模，可变结构以带类型、顺序和归属的值行保存。 | V2 的 JSON 列只作为迁移来源及非生产兼容路径保留。执行 [V3 迁移](2026-12-13-mysql8-exercise.md)，同时检查[策略修订](2026-12-14-agent-strategy-storage.md)。 |
| 模型、编译和技能 | 模型指纹、配置修订和编译键绑定历史版本。团队与记忆文档在存储时拆开，读取时恢复协议格式。MinIO 保存不可变文件内容。 | 旧文件导入使用 LegacySnapshots。V3 旧编译内容用 LegacySnapshotUpgrade 处理。参见 [Skill 归档](2026-12-14-skill-archive.md)。 |
| MCP | MCP 服务独占绑定、管理及运行回执。保留原派发键、授权范围和结果未知。 | 按 [MCP 迁移](../../studio-mcp/README.md) 预检冻结的 JSON 目录。新库按已审核摘要启动。 |
| Agent | Pi 分支历史由 Pi 写入自己的 MySQL 表。官方 AgentScope Service 的私有表及内部检查点不改。 | [Pi 迁移](../../studio-agent-java/README.md) 需要 JSONL 备份和已审核会话归属。旧 Python 检查点不能跨底座恢复。 |
| 评测 | [Java 评测](2026-12-14-eval-storage.md) 的 6 个整包字段改为类型化记录引用，独立 MySQL 库。 | 按用户确认，旧 Python 评测 SQLite 归负责评测改造的会话衔接。旧工具已不在当前工作树。核对空间归属、用例、实验、评分和幂等记录，不得使用 Java 评测库迁移命令处理此来源。 |
| 观测 | 100 张采集明细和 10 张辅助表归独立观测库。Java 持久化的字段保护与个人信息显示开关分离。 | 按用户确认，旧观测 SQLite 归负责 Java 观测改造的会话衔接。当前源码中没有原 Python 迁移模块，旧命令不可直接执行。交接时要核验每个旧库的租户和空间、traceId、事件序号、明细总量、告警状态及回退副本，禁止重放通知。 |
| Web、H5 和部署 | 开发代理的身份注入须显式启用。测试初始化工具不再把新数据库密码写入连接元数据。 | 页面主题、侧栏、列表视图偏好及协议、Schema、构建清单和部署配置仍可使用 JSON。浏览器不得持有服务主密钥。 |

## 凭据和入口

- 之前已有加密逻辑。本轮对模型及 MCP 的新凭据使用随机 IV 的 AES-256-GCM，认证上下文绑定租户、空间、用户、类型、提供方、业务 ID、修订及版本。CredentialProtection 只兼容能通过认证的旧密文。服务使用原有主密钥，失败时阻断调用。Agent API Key 仅签发时返回完整值，保存校验值，显示固定掩码。旧掩码及回执见[修复顺序](2026-12-14-credential-masks.md)。
- SnapshotStorage 在编译快照落库前加密主 Agent 和成员 MCP 鉴权头。模型响应、流式分片、异常及工具回执执行敏感字段过滤。业务层检查租户、空间、操作权限和资源归属。生产模式限制可信对端、模型目标、内网服务令牌和数据库账号。运行时与平台、内部读取和公开访问凭据分别配置。
- 生产需显式设置 `STUDIO_ENV=production`、`STUDIO_MYSQL_SCHEMA=v3`、独占的 `STUDIO_SNOWFLAKE_NODE`、专用库账号及证书主机校验、`STUDIO_MODEL_ALLOWED_ORIGINS` 和 `STUDIO_RESOURCE_KEY_FILE`。后者只接受受限文件中的原 32 字节主密钥的 Base64 表示。登录要求安全 Cookie 和受信 HTTPS 来源。代理按实际连接 IP 允许受信入口。详见[后端启动](../../studio-deploy/BACKENDS.md)和[评测接入](../../studio-eval-java/README.md)。
- 网关和数据库应限制来源，管理端和内部服务不直接暴露公网。对曾通过聊天、旧配置或日志分发的账号凭据单独轮换，重新验证后撤销旧值。加密主密钥须先备份、重加密、校验再轮换。参考 [OWASP 密钥管理](https://cheatsheetseries.owasp.org/cheatsheets/Secrets_Management_Cheat_Sheet.html) 和 [OWASP REST 接口安全](https://cheatsheetseries.owasp.org/cheatsheets/REST_Security_Cheat_Sheet.html)。这些变更不能阻止所有外部请求或替代网关、网络和数据库侧的部署验收。

## 离线预检

以下命令在 `project/` 执行。仅对已恢复且停止写入的独立 V3 副本使用，连接由受控环境注入。新建 V3 前须完成备份、DDL 复核和源目标范围审核。`copy-frozen SOURCE TARGET` 会写入空目标，没有试运行语义。旧 V3 克隆库无需执行 V2 全量复制。

```sh
./mvnw -pl studio-platform-java -am -DskipTests package
JAR=studio-platform-java/target/studio-platform-java-0.1.0.jar
java -jar "$JAR" credential-masks dry-run
java -jar "$JAR" snapshot-headers dry-run
java -jar "$JAR" model-snapshots dry-run
java -jar "$JAR" skill-archives dry-run
```

仅执行与备份对应的命令。旧模型目录通过 `STUDIO_MODEL_PIN_DIRECTORY` 指向只读副本。缺少归属的旧环境模型另需 `STUDIO_LEGACY_PIN_OWNERS_FILE`，每行按指纹、制表符、编译键填写，UTF-8 无表头。禁止按第一个使用者猜归属。Skill 归档使用 `STUDIO_ASSET_CONFIG_FILE` 和受限的对象存储权限。

应用前先审核预检结果，每步取得授权后再将末尾参数改为 `apply-frozen`，执行完立即复查。`snapshot-headers` 会在同一事务中核对摘要、单一引用及回读结果，替换克隆库的存储根并删除该副本中已经替换的旧明文字段节点。不可在源库执行。旧回执、原文件、旧日志及历史 Git 对象不因本次改码自动消失，仍需隔离、审计和按保留策略处理。

## 验证记录

基线为 `studio-v2` 的 `8b5e892` 与本地并行工作树。下列项目分模块独立构建，使用合成账号、测试模型、回环 HTTP 和隔离存储。运行中的共享服务未切换。平台加入个人默认模型后清空独立输出目录重跑，以下只列最后一次结果，各轮不重复累计。

| 检查 | 本轮结果 | 验证边界 |
|---|---|---|
| 平台、合同 | 520、15 通过 | 含权限撤销、失效会话、跨空间、凭据与回执、编译快照迁移、分片流脱敏。未执行两个真实 MySQL 测试类。 |
| Agent、MCP | 34、28 通过 | Maven verify。含隔离库回读的团队策略、授权、凭据范围及持久化。模型为受控测试服务。 |
| Java 评测 | 24 通过 | 含 H2 迁移、Spring Boot 回环、随机密钥在响应及实际值行中不出现的断言。 |
| Java 观测 | 4 通过 | 只验证生产配置与遥测字段过滤，未执行分表或旧库迁移。 |
| 沙箱 | 89 通过，1 条 Starlette 弃用警告 | 模拟执行引擎和隔离规则单测，没有启动 Docker 或执行用户脚本。 |
| 部署与发布检查 | 20 通过 | 包含配置分离、文件名与发布前检查、归档完整性、建表和改表语句检查。 |

以上分模块共 734 项通过。末轮发布前检查读取 1,674 个文本文件，跳过 1 个二进制文件，规则命中 0 项。五组物理表定义检查命中 0 项。本机隔离构建记录位于 `.local/security-1214/` 下的 `platform-verified.log`、`agent-final.log`、`eval-verified.log`、`obs-final.log`、`sandbox-verified.log`、`last-source.log`，不纳入 Git。并行工作树还在变化，以上数据只对应各模块受测时刻。

### 本地复现

从仓库根目录在无业务凭据的测试环境执行。Maven 使用独立构建目录。测试需要本机回环、锁定的 Maven 依赖、JDK 和平台检查工具。沙箱需先按锁文件准备测试环境。第一条策略测试只写一个临时的合成策略文件，不导出真实配置。

```sh
export STUDIO_ENV=test
run_dir="$(mktemp -d)"
export STUDIO_FIXTURE_POLICY_OUTPUT="$run_dir/strategy.json"
./mvnw -pl studio-platform-java -am -Dstudio.build.directory="$run_dir/build" \
  -Dtest=CompiledSnapshotsTest -Dsurefire.failIfNoSpecifiedTests=false test
unset STUDIO_FIXTURE_POLICY_OUTPUT
STUDIO_FIXTURE_STRATEGY_INPUT="$run_dir/strategy.json" ./mvnw -pl studio-agent-java,studio-mcp \
  -Dstudio.build.directory="$run_dir/build" verify
./mvnw -pl studio-platform-java -am -Dstudio.build.directory="$run_dir/build" \
  '-Dtest=*Test,!PlatformMigrationTest,!MysqlLoginRoutineTest' \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dstudio.test.ruff="$PWD/.local/toolchains/skill-checks/bin/ruff" test
./mvnw -f studio-eval-java/pom.xml -Dstudio.build.directory="$run_dir/build" test
./mvnw -f studio-observability/pom.xml -Dstudio.build.directory="$run_dir/build" \
  -Dtest=ObservabilityProductionConfigTest,TelemetrySecretsTest test
(cd studio-sandbox && .venv/bin/python -m pytest -q tests/test_sandbox.py tests/test_session_probe.py)
(cd studio-deploy && python3 -m unittest test_source_secrets test_business_storage test_preview_environment test_backend_profiles test_local_stack test_repository_layout)
python3 studio-deploy/check_business_storage.py
python3 studio-deploy/check_source_secrets.py --include-dist
```

检查器匹配仓库当前格式的物理表定义、常见 ALTER 列变更、JSON 类型、`_json` 后缀及常见明文凭据列名。平台 71、MCP 4、Pi 5、观测 11、评测 8 均为 SQL 定义数，包含分表模板，不能用于推断某实例的实际表数。V2 兼容视图的历史字段名保留。该检查无法证明任意文本、二进制、旧文件和真实库中的内容安全。

发布前检查只输出路径、行号和规则。扫描对象为当前可提交文本以及本地已有的 Web 和 H5 dist。已核对的测试样例仅按文件路径、规则和字面值的联合摘要识别。命中私密文件名直接阻断，不读取内容。旧源码中硬编码的数据库地址已从当前工作副本移除。检查不改写 Git 历史，不检查个人私密目录、第三方服务、完整构建镜像或真实数据库。正式发布前需在最终提交和新构建的产物上重跑，并在 MySQL 8.0 的独立副本核验迁移。评测和观测的 Dockerfile 已核对根目录构建输入和独立 Maven 入口，未构建或启动容器。
