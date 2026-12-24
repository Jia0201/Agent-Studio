CREATE TABLE mcp_cutover (
    id BIGINT NOT NULL PRIMARY KEY,
    schema_version INT NOT NULL UNIQUE,
    source_sha256 CHAR(64) NOT NULL,
    binding_count BIGINT NOT NULL,
    receipt_count BIGINT NOT NULL,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE mcp_binding (
    id BIGINT NOT NULL PRIMARY KEY,
    binding_kind VARCHAR(16) NOT NULL,
    binding_key CHAR(64) NOT NULL,
    tenant_id VARCHAR(128) NOT NULL,
    workspace_id VARCHAR(128) NOT NULL,
    subject_id VARCHAR(128) NOT NULL,
    resource_id VARCHAR(128) NOT NULL,
    revision VARCHAR(32) NOT NULL,
    endpoint VARCHAR(2048) NOT NULL,
    catalog_hash CHAR(64) NOT NULL,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_binding (binding_kind, binding_key),
    KEY idx_scope (tenant_id,workspace_id,subject_id,resource_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE mcp_receipt (
    id BIGINT NOT NULL PRIMARY KEY,
    journal_key VARCHAR(64) NOT NULL,
    operation_key CHAR(64) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    operation_state VARCHAR(16) NOT NULL,
    started_at VARCHAR(64),
    completed_at VARCHAR(64),
    tenant_id VARCHAR(128),
    workspace_id VARCHAR(128),
    subject_id VARCHAR(128),
    operation_id VARCHAR(128),
    tool_name VARCHAR(256),
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_operation (journal_key, operation_key),
    KEY idx_journal (journal_key,id),
    KEY idx_receipt_scope (tenant_id,workspace_id,subject_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE mcp_value (
    id BIGINT NOT NULL PRIMARY KEY,
    owner_kind VARCHAR(16) NOT NULL,
    owner_id BIGINT NOT NULL,
    parent_id BIGINT NOT NULL,
    position_no INT NOT NULL,
    field_name TEXT,
    field_type VARCHAR(16) NOT NULL,
    field_value MEDIUMTEXT,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_position (owner_kind,owner_id,parent_id,position_no),
    KEY idx_owner_id (owner_kind,owner_id,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
