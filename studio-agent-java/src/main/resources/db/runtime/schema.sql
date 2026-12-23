-- MySQL 8.0. Apply only to a new, dedicated execution database with the gateway stopped.
-- No imports from the platform, official AgentScope or legacy Pi databases.
-- Grant the runtime SELECT/INSERT on all tables, UPDATE on runtime_session, runtime_run,
-- runtime_checkpoint and runtime_compaction_policy.
CREATE TABLE runtime_session (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '雪花主键',
    session_id VARCHAR(128) NOT NULL COMMENT '运行网关会话 ID',
    chat_id VARCHAR(128) NOT NULL COMMENT '平台对接的聊天 ID',
    owner_hash BINARY(32) NOT NULL COMMENT '租户、空间和用户组合的摘要',
    binding_cipher MEDIUMBLOB NOT NULL COMMENT '加密的会话、引擎版本与冻结配置',
    checkpoint_cipher MEDIUMBLOB COMMENT '旧结构检查点密文，新成功提交后置空',
    checkpoint_seq BIGINT NOT NULL DEFAULT 0 COMMENT '检查点对应成功终态的顺序号',
    last_seq BIGINT NOT NULL DEFAULT 0 COMMENT '已提交事件游标',
    active_run_id VARCHAR(128) COMMENT '未确认终态之前禁止重新执行',
    is_closed TINYINT NOT NULL DEFAULT 0 COMMENT '关闭后保留历史',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_session (session_id),
    UNIQUE KEY uk_runtime_chat (chat_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE runtime_run (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '雪花主键',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    run_id VARCHAR(128) NOT NULL COMMENT '会话内幂等标识',
    terminal_type VARCHAR(64) COMMENT '已提交的终态类型，空表示结果未确定',
    terminal_seq BIGINT COMMENT '已提交的终态事件顺序号',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_run (session_key, run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE runtime_event (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '雪花主键',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    event_seq BIGINT NOT NULL COMMENT '会话内从 1 递增',
    event_id CHAR(36) NOT NULL COMMENT '对外稳定事件标识',
    run_id VARCHAR(128) NOT NULL COMMENT '所属运行',
    event_type VARCHAR(96) NOT NULL COMMENT '事件类型',
    event_cipher MEDIUMBLOB NOT NULL COMMENT '加密的时间、来源、回复标识和事件内容',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_event (session_key, event_seq),
    KEY idx_runtime_event_run (session_key, run_id, event_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE runtime_message (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '复用消息事件雪花主键，正文仅存 runtime_event',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    event_seq BIGINT NOT NULL COMMENT '消息事件在会话中的顺序号',
    message_type VARCHAR(96) NOT NULL COMMENT 'user.message 或 agent.message',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_message (session_key, event_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE runtime_checkpoint (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '雪花主键，每会话仅保留当前恢复点',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    checkpoint_seq BIGINT NOT NULL COMMENT '成功终态事件顺序号',
    checkpoint_cipher MEDIUMBLOB NOT NULL COMMENT '绑定会话及事件顺序号的原生检查点密文',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_checkpoint (session_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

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
