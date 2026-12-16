# 评测、观测持久化与工作台白屏修复

## 当前预览的核对结果

2026-12-15，原本机两个 JVM 直接加载了带 H2 的测试包。只读统计旧进程中所有业务表，观测 110 张（含 100 张明细分表）和评测 8 张均为零行。这是检查时点的计数。停旧进程之前必须再次核对所有空间。对照现有 MySQL 8.0.46 实例的元数据，未发现两个专库。平台的模型事件表不能用于判断观测是否已经落库。

## 变更范围

- 观测与评测的开发、测试预览、生产包均使用 MySQL，H2 仅供隔离测试。普通启动校验引擎、目标库和表结构，缺配置或缺表直接停止。评测就绪检查还会读取评测集表的元数据。
- `local_stack.py` 默认纳入两项服务。部署前检查驱动、服务入口、同批服务的账号与节点号。缺少专库配置时，仍可显式指定其他组件。脚本不创建库或账号。
- 工作台白屏的控制台异常指向旧 Vite 预构建的 A2UI 模块缺少 `DEFAULT_A2UI_WORKSPACE_SETTINGS`。本地合同包更新不改变版本号，工作台改由 Vite 直接处理该 ESM 包。原浏览器标签刷新后显示了登录表单。

## 构建与切换

从项目根目录执行。已运行的实例应使用 `-Dstudio.build.directory=<隔离目录绝对路径>` 构建，停旧服务后再更新对应的 target。

```sh
./mvnw -f studio-observability/pom.xml clean verify
./mvnw -f studio-eval-java/pom.xml clean verify
python3 -B -m unittest discover -s studio-deploy -p 'test_*.py'
(cd studio-web && pnpm build)
```

1. 在已确认的 MySQL 8.0 测试实例检查库名和授权。仅对新空库执行下列初始化。已存在的数据库先备份、试恢复并核对版本，不在原库覆盖初始化。平台实体库和事件库不变。
2. 分别提供仅能初始化本库的测试身份。私有文件使用 0600，注入所需变量，仓库不保存实际值。观测使用 `STUDIO_OBS_DB_URL`、`STUDIO_OBS_DB_USER`、`STUDIO_OBS_DB_PASSWORD` 和 `STUDIO_OBS_NODE_ID`，评测使用 `STUDIO_EVAL_DB_URL`、`STUDIO_EVAL_DB_USER`、`STUDIO_EVAL_DB_PASSWORD` 和 `STUDIO_SNOWFLAKE_NODE`。各分配不同的节点号。预览 JDBC URL 指向各自的专库，开启 TLS。优先使用 `sslMode=VERIFY_IDENTITY`。仅测试可使用 `REQUIRED`，它不能验证服务器身份。
3. 在独立干净的环境中执行初始化。仅授权建表时执行一次。命令检查空库，建表后验证并退出。MySQL DDL 会隐式提交，中断时停止，核对部分建成的表，禁止自动重试或清空现场。

```sh
python3 studio-deploy/run_backend.py observability --profile test --env-file "$OBS_INIT_FILE" -- java -jar studio-observability/target/studio-observability-0.1.0.jar --init-schema
python3 studio-deploy/run_backend.py eval --profile test --env-file "$EVAL_INIT_FILE" -- java -jar studio-eval-java/target/studio-eval-java-0.1.0.jar --init-schema
```

4. 撤销初始化权限。将各自仅限本库 DML 的运行身份写入本机私有配置 `.local/v2-runtime/preview-observability.env` 与 `.local/v2-runtime/preview-eval.env`。文件键同上。保持授权、脱敏和身份隔离。禁止复制平台管理员凭据。
5. 隔离端口验证两个服务的 `/readyz`、MySQL 活跃连接归属和表清单。观测库 `studio_obs_test` 应有 100 张 `obs_detail_00` 至 `obs_detail_99`、6 张核心表和 4 张告警表。评测库 `studio_eval_test` 应有 8 张业务表。用受控样例写入，重启后按原标识查回，确认异空间不可见。评测通过观测 HTTP 接口回溯。
6. 停止旧实例前暂停写入并再次核对全范围行数，若有新增记录，保留旧进程并先完成导出、迁移和核验。确认无待保留数据才关停。运行下列命令后，通过工作台代理与服务端同时核实。

```sh
python3 -B studio-deploy/local_stack.py start --components observability,eval
python3 -B studio-deploy/local_stack.py status --components observability,eval
```

## 回退

切换前失败时保留原进程，记录现场。切换后若发现问题，暂停写入，停用两个服务，保留专库、账号配置与新增记录，使用上一份已通过 MySQL 验证的制品。没有可用的持久化版本时维持两项服务停用。不要回到 H2 接收真实写入。工作台、平台、MCP、H5 和官方服务可独立运行。
