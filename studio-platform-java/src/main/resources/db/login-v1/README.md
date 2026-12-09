# MySQL 登录过程 v1

这两个过程复用 V003 的账号、限流、验证码和会话表。Java 在两次调用之间验证 Argon2id 密码。前一个事务提交限流计数并消费验证码，后一个事务锁定用户、核对当前密码哈希和空间授权，提交会话后才返回身份。

安装前记录当前应用版本和开关，检查同名过程是否存在。已有同名对象先备份 SHOW CREATE PROCEDURE 的定义并核对版本，避免覆盖。目标库首次安装时，用可以创建过程的账号，将 admit.sql 和 finish.sql 各作为一条完整的 JDBC 语句执行。mysql 客户端需先更换 DELIMITER。两个过程均为 SQL SECURITY INVOKER，运行账号需要对这两个过程的 EXECUTE 权限及原有业务表权限。

安装后核对两个定义，在隔离 MySQL 测试库运行 MysqlLoginRoutineTest。指定 JVM 属性 studio.test.mysqlLoginConfig 为测试连接 JSON 的路径。测试使用随机生成的独立账号、空间与限流键，验证会话轮换、权限变更、错误密码与验证码单次消费，结束时按本次创建的 ID 清理。

在 Java 平台进程环境中设置 STUDIO_MYSQL_LOGIN_V1=true 并重新启动后启用。开关关闭时使用原登录路径。回退时关闭开关并重启平台即可，已签发会话仍使用同一份 MySQL 记录。生产数据库变更需要单独授权。

### 工作台列表随登录返回

当客户端发送 `X-Studio-Resource-Entry: 1`，平台可在同一次成功登录中读取当前空间的 Skills、MCP 和首页模板。可选过程调用原有 `studio_v2_login_finish_v1`，随后按新会话读取第一页。首页超过 12 项时由首页接口读取完整列表。

1. 安装前保存当前应用包、开关和两个现有登录过程的 `SHOW CREATE PROCEDURE`。检查目标库里 `studio_v2_login_finish_entry_v1` 是否存在，同名对象已存在时先核对定义。
2. 用应用 JAR 运行 `java -cp <jar> io.agentstudio.platform.LoginEntryMigration` 输出 CREATE PROCEDURE。核对目标库后用 JDBC 将生成的定义作为一条语句执行。该迁移只新增一个 SQL SECURITY INVOKER 过程。
3. 为运行账户授权执行新过程。启动平台时设置 `STUDIO_MYSQL_LOGIN_V1=true` 和 `STUDIO_MYSQL_LOGIN_ENTRY_V1=true`。核对登录、未授权请求、分页、空间隔离和原列表返回；检查服务日志中的 SQL 次数。
4. 回退时关闭 `STUDIO_MYSQL_LOGIN_ENTRY_V1` 并重启平台即可恢复原登录调用。该过程可以保留在数据库中。
