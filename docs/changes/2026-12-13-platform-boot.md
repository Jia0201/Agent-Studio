# Java 平台运行与验收记录

## 实际入口

本地预览原有构建产物的 Main-Class 是 `io.agentstudio.platform.Main`。重新构建的主清单使用 Spring Boot 4.0.4 的 `org.springframework.boot.loader.launch.JarLauncher`，Start-Class 是 [PlatformApplication](../../studio-platform-java/src/main/java/io/agentstudio/platform/bootstrap/PlatformApplication.java)。预览脚本校验文件、固定副本、启动类和加载器，旧包会在加载私有配置前被拒绝。以前的 Main 入口也委托给 PlatformApplication。Maven、预览 JVM 和平台容器显式使用无图形模式，生成图片验证码不依赖桌面窗口。

Spring Boot 以 WebApplicationType.NONE 启动。容器创建数据库连接池、应用配置、业务组件、AOP、线程池策略和 HTTP 服务，ApplicationRunner 在装配成功后开放唯一端口。退出时由容器回收组件。原有 JDK HttpServer 及 HTTP、SSE 路由继续使用，未切换到 Spring MVC 或 Tomcat。官方 AgentScope Service、MCP、工作台仍有各自独立进程。

- [AOP](https://docs.spring.io/spring-boot/reference/features/aop.html) 对实际的配置保存、读取和列表方法记录成功或失败及耗时，保留返回值和异常语义，不采集入参、返回体或异常消息。
- [MyBatis-Plus](https://baomidou.com/plugins/pagination/) 使用 3.5.12 的 BaseMapper、条件构造、Page 和 MySQL 分页拦截器。Skills、MCP、体验应用目录及工具记录使用分页查询，作用域由调用方在 SQL 中限定。资源明细与原业务共享 JDBC 连接和事务。原有游标查询及部分读写仍用 JDBC。
- [缓存](../../studio-platform-java/src/main/java/io/agentstudio/platform/commons/cache/)按租户、空间、用户隔离最近运行摘要，最多 128 项。并发相同请求合并加载，正常保留 5 秒，错误摘要 2 秒，超过 256 KiB 不缓存。缓存值加密，鉴权和执行派发不复用缓存结果。未新增 Redis 集群或分布式锁。
- [线程池](../../studio-platform-java/src/main/java/io/agentstudio/platform/commons/concurrent/StudioExecutors.java)分开处理传输、短请求、长连接、模型、测试提交、测试查询、目录查询、任务轮询与流权限核验。线程和普通队列上限可分别通过 STUDIO_POOL_业务名_THREADS、STUDIO_POOL_业务名_QUEUE 注入。例如 STUDIO_POOL_HTTP_THREADS=16 和 STUDIO_POOL_HTTP_QUEUE=64。定时池随活跃任务调度，STUDIO_POOL_MODEL_POLL_LIMIT 默认 128。拒绝和失败记录对应线程池，HTTP 业务队列满时返回 503。停止时取消排队任务，不重放结果未知的请求。

## 日志与定位

[Logback 配置](../../studio-platform-java/src/main/resources/logback-spring.xml)结合 [环境文件](../../studio-platform-java/config/)。本机默认目录 .local/logs/platform，容器默认 /var/lib/studio/logs，需挂载可写持久卷。访问和业务日志独立滚动，每份文件 32 MB，按日及大小归档压缩，每类最多保留 14 天、归档共 1 GB。访问队列上限为 2048，停止时最多等待 5 秒。操作审计和登录事实另存数据库。

1. 从响应头取 X-Request-ID，匹配 access.log 的 requestId 或 id。查看路由、状态、queueMs 和 durationMs，时间单位毫秒。所有动态路径参数按白名单隐藏，查询字符串、请求头和正文不进入访问日志。
2. 同 ID 查 platform.log，区分 AOP 动作耗时、数据库取连接及读写慢日志、任务拒绝或异常位置。后台线程传递请求 ID，任务结束后恢复原上下文。V3 登录日志及账户审计可继续按 request_id 核查，缺少请求上下文时留空。
3. 使用 STUDIO_LOG_DIR、STUDIO_LOG_LEVEL、STUDIO_LOG_HISTORY_DAYS、STUDIO_LOG_FILE_SIZE、STUDIO_LOG_CAP 管理目录、等级及留存。STUDIO_SLOW_REQUEST_MS 默认 500，JDBC 慢操作阈值 300 毫秒。禁止开启 SQL 参数或完整环境转储。本次未部署跨服务日志采集、搜索、告警或长期归档平台。

## 复现与结果

在 project 根目录使用 JDK 23、Maven Wrapper 3.9.11 和已固定的 Ruff 0.14.3。多任务共用工作区时为构建指定独立的绝对路径，避免覆盖运行产物。

```sh
./mvnw -B -ntp -pl studio-platform-java -am -Dstudio.test.ruff="$PWD/.local/toolchains/skill-checks/bin/ruff" clean verify
./mvnw -B -ntp -pl studio-agent-java -am test
python3 -B studio-deploy/check_backend_layout.py --module studio-platform-java --module studio-agent-java
(cd studio-contracts && node --test test/*.test.mjs)
(cd studio-deploy && python3 -B -m unittest discover)
unzip -p studio-platform-java/target/studio-platform-java-0.1.0.jar META-INF/MANIFEST.MF
```

| 范围 | 核对结果 |
|---|---|
| Java 平台 | 434 项中通过 432 项、跳过 2 项，无失败，Boot repackage 成功。跳过为 MySQL 8.0 演练及旧 V2 登录存储过程。前者已单独执行，后者没有执行 |
| 其他自动化 | Java 合同 13 项、Node 合同 141 项、Agent 模块 19 项、部署脚本 11 项通过。平台 24 包、Agent 8 包无循环 |
| 迁移 | [MySQL 8.0.46 独立演练](2026-12-13-mysql8-exercise.md) 2 项通过。一次仅打印 SQL 的分片命令产生 2 个库、16 张表的建表语句 |
| 打包后的隔离服务 | 同一 JAR 使用合成 V3 测试库和临时身份启动。健康、验证码、受控身份 Agent 列表均为 200，匿名权限请求 401。请求 ID 可关联到 AOP 动作，未在访问、业务、控制台日志发现注入的测试密钥和查询标记。测试进程已停止 |
| 本地预览 | 启动前确认待恢复请求为零，仅恢复 Java 平台。运行记录为 PID 31609、18100、schema=V2、springBoot=4.0.4、headless=true。制品 SHA-256 为 01b564103ed173b2451dddd54f049ae68cdbd1b0e7d752fd12c52639296143af。5180 首页 200，前端代理和平台直连的匿名身份请求均为 401 |

本次隔离 V3 冷启动后单次验证码耗时 1001 毫秒，Agent 列表 58 毫秒。该样本仅用于验证日志和请求链路，未验证登录或全站性能指标。未登录真实账户，未调用真实模型或外部工具，未验收浏览器或 Docker，未迁移业务数据、切换写入方或推送 Git。

## 预览启停与回退

```sh
python3 -B studio-deploy/local_stack.py status --components platform
# 仅在已停止且本机 V2 预览配置齐全时启动。en0 仅为本次 Mac 已确认的直连网卡。
STUDIO_MYSQL_SCHEMA=v2 STUDIO_MYSQL_NETWORK_INTERFACE=en0 python3 -B studio-deploy/local_stack.py start --components platform
curl --noproxy '*' -fsS http://127.0.0.1:18100/healthz
python3 -B studio-deploy/local_stack.py stop --components platform
```

旧构建已在本机隔离目录保留。若要退回旧版本，先停平台并确认端口释放，使用原构建及其配套启动器和 V2 配置。切换 V3 后不可直接将旧程序接入新库。涉及数据回退时遵循[停写、备份和增量对账约定](../decisions/0002-platform-mysql.md)。
