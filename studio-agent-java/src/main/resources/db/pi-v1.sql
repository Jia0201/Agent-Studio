CREATE TABLE pi_cutover (
    id BIGINT NOT NULL PRIMARY KEY,
    schema_version INT NOT NULL UNIQUE,
    source_sha256 CHAR(64) NOT NULL,
    session_count BIGINT NOT NULL,
    entry_count BIGINT NOT NULL,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE pi_session (
    id BIGINT NOT NULL PRIMARY KEY,
    session_id VARCHAR(128) NOT NULL UNIQUE,
    tenant_id VARCHAR(128) NOT NULL,
    namespace_id VARCHAR(128) NOT NULL,
    agent_id VARCHAR(128) NOT NULL,
    leaf_id VARCHAR(128),
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_owner (tenant_id,namespace_id,agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE pi_entry (
    id BIGINT NOT NULL PRIMARY KEY,
    session_key BIGINT NOT NULL,
    entry_id VARCHAR(128) NOT NULL,
    parent_entry_id VARCHAR(128),
    message_role VARCHAR(32) NOT NULL,
    content MEDIUMTEXT,
    tool_call_id VARCHAR(256),
    tool_name VARCHAR(256),
    event_time VARCHAR(64) NOT NULL,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_entry (session_key,entry_id),
    KEY idx_order (session_key,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE pi_tool_call (
    id BIGINT NOT NULL PRIMARY KEY,
    entry_key BIGINT NOT NULL,
    position_no INT NOT NULL,
    tool_call_id VARCHAR(256) NOT NULL,
    tool_name VARCHAR(256) NOT NULL,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_call (entry_key,position_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE pi_tool_argument (
    id BIGINT NOT NULL PRIMARY KEY,
    call_key BIGINT NOT NULL,
    parent_key BIGINT NOT NULL,
    position_no INT NOT NULL,
    field_name TEXT,
    field_type VARCHAR(16) NOT NULL,
    field_value MEDIUMTEXT,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_argument (call_key,parent_key,position_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
