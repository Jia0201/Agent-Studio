# 2026-12-16 统一评测服务入口

保留 [studio-eval-java](../../studio-eval-java/README.md)。[后端配置](../../studio-deploy/run_backend.py)和[本地启动器](../../studio-deploy/local_stack.py)的 `eval` 均使用这个工程，默认端口为 18117。[Dockerfile](../../studio-eval-java/Dockerfile) 在仓库根目录构建同一工程。独立构建须传 `-f studio-eval-java/pom.xml`。

本地另有一份未纳入 Git 的 `studio-eval/`。其 18 个 HTTP 路由在当前服务中都有对应入口。它使用另一套表结构和 H2 默认值，没有独立调用方。已按归档规则校验并移出工作树。此判断仅涉及当前入口和调用方，不保证两份实现的评分细节或表结构互换。

## 存储与验证

评测运行要求 MySQL 8.0 专库。缺少配置时停止启动。H2 和配套 DDL 仅用于隔离测试。此次整理未修改数据库，也未将停机前的数据导入 MySQL。切换步骤见[持久化说明](2026-12-15-observation-evaluation-mysql.md)。

- `./mvnw -f studio-eval-java/pom.xml clean verify` 通过 27 项测试，观测工程同样构建通过 10 项。两个可运行 JAR 均包含 MySQL 驱动，未包含 H2 驱动或测试 DDL。
- `python3 -B -m unittest discover -s studio-deploy -p 'test_*.py'` 通过 50 项测试，覆盖评测工程入口及各环境的数据库配置。
- 工作台 `EvalWorkspace` 和 `TelemetryObservability` 两项组件测试通过。未启动整套服务或执行线上联调。

## 回退

如需撤销本次说明、提示及测试调整，可回退本次提交。旧目录从未进入 Git，若需比对原实现，使用本机 `output/local/2026-12-16/` 中的清单校验压缩包，解压到隔离目录。不要让两套实现共用端口或数据表。
