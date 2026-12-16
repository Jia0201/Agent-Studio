# 工作台评测与观测联调

本次为本地预览补齐两项服务的运行配置。用户在工作台登录一次，平台按当前会话检查租户和空间管理员权限。两个独立账号供服务连接 MySQL，避免将平台库或另一服务的读写权限交给它们。

## 接入与数据归属

- `studio-web` 统一经平台访问[评测与观测接口](../../studio-contracts/docs/evaluation-access.md)，取消 Vite 直连。切换身份、租户或空间后隔离查询缓存。
- `studio-platform-java` 校验会话、权限、请求来源和转发路径。评测写入结果未知时不自动重试。浏览器不持有数据库账号、签名密钥或服务令牌。
- `studio-observability` 独占观测库。按空间绑定采集身份，读取单独签名。本次预览关闭正文采集并开启个人信息脱敏。新增空间需要单独绑定采集身份。
- `studio-eval-java` 独占评测库。按当前作用域签名读取观测链路，核对响应范围后创建评测集。未配置读取签名时拒绝回溯。评测结果的 OTLP 上报未启用。
- `studio-deploy` 启动前检查私有文件、连接配置、令牌对应关系和节点号。参见[本地配置](../../studio-deploy/README.md#观测与评测)与[首次初始化和切换](2026-12-15-observation-evaluation-mysql.md)。私密文件与本机验证产物不进入 Git。

## 已执行的验证

| 范围 | 结果 |
|---|---|
| MySQL 8.0.46 测试实例 | 观测库 110 张 InnoDB 表，含 `obs_detail_00` 至 `obs_detail_99`。评测库 8 张 InnoDB 表。原平台库表未改动 |
| 服务账号 | 两个账号各自仅有本库 SELECT、INSERT、UPDATE、DELETE。初始化所用 CREATE 权限已收回。两个库均确认有对应服务的连接 |
| 受控链路 | 写入合成链路，按签名读取并生成评测集，创建返回 201。全量重启后按原标识读取两项均返回 200，关联保持一致 |
| 隔离 | 跨空间读取和用其他空间链路建评测集返回 404。经工作台未登录访问两个服务均返回 401 |
| 构建与测试 | 观测 10 项、评测 32 项、平台相关 11 项、Web 专项 23 项及边界 12 项、启动和配置相关 41 项通过。Web 与 H5 构建通过 |
| 本地运行 | 12 个组件重启并通过健康检查。平台、运行网关、MCP、观测、评测的运行副本 SHA-256 与本次构建一致。评测和观测运行包包含 MySQL 驱动，无 H2 驱动 |

测试使用限定来源地址并要求 TLS 的账号。当前测试连接 `sslMode=REQUIRED` 加密传输，未校验服务器主机名。网络出口变化时需重新核对账号来源范围。浏览器确认登录页和验证码可见，未使用用户账号验收登录后的页面。联调使用合成数据，未调用客户业务或真实模型，未验证 Docker 或生产部署。

## 构建与启动

在项目根目录使用 JDK 23 和已安装的锁定依赖。已有运行副本时，按[启动器说明](../../studio-deploy/README.md)先停止要更新的组件，避免仍使用旧包。以下启动命令适用于专库已初始化、所有组件已停止的本地环境。

```sh
./mvnw -f studio-observability/pom.xml clean verify
./mvnw -f studio-eval-java/pom.xml clean verify
./mvnw -DskipTests clean package
pnpm --dir studio-web build
pnpm --dir studio-mobile build
(cd studio-deploy && python3 -B -m unittest test_backend_profiles test_preview_environment test_local_stack test_source_secrets test_business_storage)
python3 -B studio-deploy/local_stack.py start --components runtime,platform,web,mobile,fixtures,mcp,control,data,scheduler,gateway,observability,eval
```

## 停用与回退

先停止新请求，核对在途实验和结果未知的写入。停止受影响组件，撤下平台预览中的评测转发和观测签名、采集配置，恢复此前批准的配套制品与配置。按需显式启动其余组件，保留两个专库及已有记录，不重新初始化或回退到内存数据库。
