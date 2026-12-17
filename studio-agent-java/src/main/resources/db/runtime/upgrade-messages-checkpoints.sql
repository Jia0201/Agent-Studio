-- MySQL 8.0. Stop and drain all gateway writers. Back up the three existing runtime tables.
-- DDL commits independently. If any statement fails stop immediately and roll back pending DML.
-- Run with a migration principal. Grant SELECT and INSERT on both new tables, plus UPDATE on runtime_checkpoint.
-- No changes to existing rows. A previous release retained only the latest successful checkpoint.
-- Before switching check verify-messages-checkpoints.sql. All discrepancy counts must be zero.
-- Before new writes, rollback by reverting the gateway only. Do not drop these tables.
-- After new writes, keep writers stopped until the latest ciphertext is mapped back to the old column.
CREATE TABLE IF NOT EXISTS runtime_message (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '复用消息事件雪花主键，正文仅存 runtime_event',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    event_seq BIGINT NOT NULL COMMENT '消息事件在会话中的顺序号',
    message_type VARCHAR(96) NOT NULL COMMENT 'user.message 或 agent.message',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_message (session_key, event_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS runtime_checkpoint (
    id BIGINT NOT NULL PRIMARY KEY COMMENT '雪花主键，每会话仅保留当前恢复点',
    session_key BIGINT NOT NULL COMMENT '所属 runtime_session 主键',
    checkpoint_seq BIGINT NOT NULL COMMENT '成功终态事件顺序号',
    checkpoint_cipher MEDIUMBLOB NOT NULL COMMENT '绑定会话及事件顺序号的原生检查点密文',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_runtime_checkpoint (session_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

START TRANSACTION;

INSERT INTO runtime_message (id, session_key, event_seq, message_type, create_time)
SELECT e.id, e.session_key, e.event_seq, e.event_type, e.create_time
FROM runtime_event e
LEFT JOIN runtime_message m ON m.id=e.id
WHERE e.event_type IN ('user.message', 'agent.message') AND m.id IS NULL;

INSERT INTO runtime_checkpoint (id, session_key, checkpoint_seq, checkpoint_cipher, create_time)
SELECT e.id, s.id, s.checkpoint_seq, s.checkpoint_cipher, e.create_time
FROM runtime_session s
JOIN runtime_event e ON e.session_key=s.id AND e.event_seq=s.checkpoint_seq
JOIN runtime_run r ON r.session_key=s.id AND r.run_id=e.run_id AND r.terminal_seq=e.event_seq
LEFT JOIN runtime_checkpoint p ON p.session_key=s.id
WHERE s.checkpoint_seq>0 AND s.checkpoint_cipher IS NOT NULL AND e.event_type='session.run_finished'
  AND r.terminal_type='session.run_finished' AND p.id IS NULL;

COMMIT;
