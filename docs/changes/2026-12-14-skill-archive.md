# Skill 存量归档离线迁移

> 这是当时的实施记录。旧库、双版本脚本和切换开关已退役。当前环境参见[正式结构切换](2026-12-15-platform-cutover.md)和[运行说明](../../studio-deploy/TEST-DATABASES.md)。

## 适用范围

只处理已迁至 V3 目标库的有效 Skill 资源的全部历史版本，包含工作区草稿、附文件的指令版本和脚本包。软删除资源、未被版本引用的对象和无归档的纯指令不变。代码不执行脚本，不改变发布、执行授权和版本绑定。

## 迁移与回退

1. 先停止该库及桶的全部写入，备份数据库和对象存储，单独验证可恢复性。核对所选目标是完成平台迁移的 V3 库，并将 `STUDIO_ASSET_CONFIG_FILE` 指向配套的私有桶配置。工具没有跨桶复制能力。不得对在线实例执行。
2. 以平台离线入口执行 `skill-archives dry-run`。校验原始版本摘要、归档、租户与用户归属、文件路径、顺序、长度、内容摘要和已有索引。旧脚本包还会校验原有包合同和入口。已升级的版本将回读二进制对象，缺失或损坏时阻止继续。检查汇总数量和新桶空间。
3. 获得授权并确认备份有效后才执行 `skill-archives apply-frozen`。MinIO 必须支持条件写入 If-None-Match；新对象为原路径同名的 .bin，原 .json 保留。存在相同内容时复用，内容冲突立即中止。逐版本回读成功才在一个事务内补齐缺失的文件索引和更新 `studio_skill_detail.storage_format`。保留原资源 ID、版本、内容摘要、已存在的索引 ID 及原始文件。版本清单仍是当时的不可变快照。读写权限不变。
4. 再跑 `dry-run`，待迁移数应为 0。用只读账号抽查各空间草稿、旧版本、发布版及 Agent 原有引用，再解除停写。输出仅含计数，禁止记录对象内容及凭据。
5. 若失败，既有版本的已提交事务仍有效。遇到未知上传结果先核对对象和数据库状态，不自动重放。停写期间可重新预检并继续，或恢复全量备份和原程序后读取旧对象。已有新写入时先备份并对账增量，禁止直接覆盖。工具不会删除未引用对象。

## 离线命令

在仓库根目录，使用已核准的私密配置加载目标库连接、`STUDIO_MYSQL_SCHEMA=v3`、独占的 `STUDIO_SNOWFLAKE_NODE` 及 `STUDIO_ASSET_CONFIG_FILE`。以下命令只用于上述已停写并备份的隔离目标，第二条为显式写入。

```sh
java -jar studio-platform-java/target/studio-platform-java-0.1.0.jar skill-archives dry-run
java -jar studio-platform-java/target/studio-platform-java-0.1.0.jar skill-archives apply-frozen
```

`legacyVersions` 和 `alreadyRaw` 分别是本次读取时的旧格式和已升级版本数。`uploaded` 是本次新建的对象数，预检应为零。`indexedFiles` 是需补充索引的文件数。复用对象时多个版本可以指向同一内容，不能依据上传数量推断版本总数。
