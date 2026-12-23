# 统一 Skill 的平台库切换

仅适用于已安装的平台 MySQL 8.0。新库使用 `PlatformBaseline`，`studio_skill_detail` 已无 skill_type 和 execution_mode 分类列。本目录不参与初始化或启动迁移。按阶段单独审核并执行，禁止按文件名批量运行。DDL 隐式提交，执行前需确认授权、维护窗口、备份可恢复及目标库，执行结果不明时先复查表结构。

## 结构与兼容性

`PlatformSchema.check` 在启动时探测一次。旧列仍为 `NOT NULL` 时，兼容写入仅在明细行中填入固定值 `skill`。列可空或不存在时，读写都省略该列。新代码不根据旧标签决定执行能力。新旧记录均保留原版本 ID、文件索引、内容摘要和执行配置。

~~~sql
SELECT DATABASE(), VERSION(), @@SESSION.sql_mode;
SHOW CREATE TABLE studio_skill_detail;
SELECT COUNT(*) AS details, COUNT(DISTINCT version_id) AS versions FROM studio_skill_detail;
SELECT COUNT(*) AS missing_versions
FROM studio_skill_detail d LEFT JOIN studio_res_version v ON v.resource_version_id=d.version_id
WHERE v.resource_version_id IS NULL;
~~~

保持严格 SQL 模式。核对目标表、版本数和孤立明细数，后者应为零。确认旧列 skill_type 为 `VARCHAR(24)`、execution_mode 为可空的 `VARCHAR(32)`、旧索引为 `idx_skill_type_publish_state (skill_type,publish_state)`，如结构不同应先审查差异。

## 正向切换

1. 冻结写入并备份平台库。单独保留以下版本映射和核对清单，限制访问并加密保存，不写入仓库。若旧列已不存在，跳过两步 DDL。

   ~~~sql
   SELECT version_id,skill_type,execution_mode FROM studio_skill_detail ORDER BY version_id;
   SELECT d.version_id,v.content_hash,d.content_digest,d.archive_hash,d.package_hash
   FROM studio_skill_detail d JOIN studio_res_version v ON v.resource_version_id=d.version_id
   ORDER BY d.version_id;
   ~~~

2. 旧列为必填时执行 [01-expand.sql](01-expand.sql)。确认已可空，按上文复查数量和清单。部署兼容版本并使所有写入实例重新完成启动探测。已在旧约束下启动的实例会继续写占位值，必须先完成切换。避免未支持统一 Skill 的旧应用与新版同时写入。
3. 在隔离环境验收历史草稿、已发布版本及新草稿，确认原版本内容、文件和摘要不变。所有客户端和维护程序均已停止引用旧列，且回退窗口结束后，另行停写、重新备份和导出清单。执行 [02-contract.sql](02-contract.sql)，复查列、索引均已移除，并对比本阶段前后的明细数和版本清单。允许长期停留在第一阶段。

## 回退

应用回退选择能读取统一 Skill 的兼容版本。原版应用无法识别新文档，恢复旧列也无法改变这一点。无需回退列时保留当前结构。

- 已完成第二阶段时，停写、备份并执行 [rollback-02.sql](rollback-02.sql)。在同一维护连接中创建下述临时表。通过受控导入将本库已核验的旧标签映射按版本装入，核对行数与备份一致，以下异常计数为零后再执行 [restore-labels.sql](restore-labels.sql)。逐条比对映射及摘要清单。新版本没有旧标签，保留空值。

  ~~~sql
  CREATE TEMPORARY TABLE restore_skill_labels (
      version_id VARCHAR(64) NOT NULL PRIMARY KEY,
      skill_type VARCHAR(24) NOT NULL,
      execution_mode VARCHAR(32) NULL
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
  SELECT COUNT(*) AS invalid_rows FROM restore_skill_labels b
  LEFT JOIN studio_skill_detail d ON d.version_id=b.version_id
  WHERE d.id IS NULL OR b.skill_type NOT IN ('instruction','script','skill')
      OR (b.execution_mode IS NOT NULL AND b.execution_mode NOT IN ('instruction_only','sandbox'))
      OR (d.skill_type IS NOT NULL AND d.skill_type<>b.skill_type);
  ~~~

- 恢复到第一阶段后，或仅执行过第一阶段时，先查询 `SELECT COUNT(*) FROM studio_skill_detail WHERE skill_type IS NULL`。存在空值时保持列可空。仅在无空值、已停写且确需原约束时执行 [rollback-01.sql](rollback-01.sql)，然后重新启动兼容版以更新写入模式。任何阶段均不改写历史快照、校验值、对象归档或 Agent 绑定。
