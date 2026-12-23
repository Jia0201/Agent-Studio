-- MySQL 8.0, existing dedicated execution database only. Stop the gateway first.
-- Grant SELECT/INSERT on both tables, UPDATE only on runtime_compaction_policy.
-- No initialization/backfill. A missing workspace row means enabled, revision 0.
CREATE TABLE runtime_compaction_policy (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '雪花主键',
    workspace_hash BINARY(32) NOT NULL COMMENT '租户和工作空间组合的摘要',
    enabled TINYINT NOT NULL COMMENT '是否启用执行网关的原生压缩',
    revision BIGINT NOT NULL COMMENT '工作空间内递增版本',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_compaction_workspace (workspace_hash),
    CHECK (enabled IN (0,1)),
    CHECK (revision BETWEEN 1 AND 9007199254740991)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE runtime_compaction_record (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '每次原生摘要回调一个雪花主键',
    workspace_hash BINARY(32) NOT NULL COMMENT '租户和工作空间组合的摘要',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    run_id VARCHAR(128) NOT NULL COMMENT '关联 runtime_run 读取原子提交的终态',
    engine_kind VARCHAR(16) NOT NULL COMMENT '底座标识',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_compaction_recent (workspace_hash, create_time, id),
    CHECK (engine_kind IN ('agentscope','pi','google-adk'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
