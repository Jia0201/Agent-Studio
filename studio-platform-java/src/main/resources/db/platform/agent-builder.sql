CREATE TABLE studio_builder_session (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '会话所有者',
  session_id VARCHAR(64) NOT NULL COMMENT '创建会话标识，不是已发布应用会话',
  revision BIGINT UNSIGNED NOT NULL COMMENT '已提交修订号，零表示尚未完成第一轮',
  draft_mode VARCHAR(16) COMMENT '当前会话草稿修改模式',
  agent_name VARCHAR(255) NOT NULL COMMENT '草稿名称，供最近会话投影',
  current_key VARCHAR(128) COMMENT '最新已提交草稿的操作键',
  pending_key VARCHAR(128) COMMENT '未决操作键，阻止并发写和未知结果重放',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '首次请求毫秒时间戳',
  updated_at BIGINT UNSIGNED NOT NULL COMMENT '最近一次完成提交的毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_builder_session (tenant_id,space_id,user_id,session_id),
  KEY idx_builder_recent (tenant_id,space_id,user_id,updated_at,session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='创建助手会话及最近一次完整草稿引用';

CREATE TABLE studio_builder_operation (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '请求发起人',
  request_key VARCHAR(128) NOT NULL COMMENT '该主体下唯一的请求幂等键',
  session_id VARCHAR(64) NOT NULL COMMENT '创建会话标识',
  expected_revision BIGINT UNSIGNED NOT NULL COMMENT '请求基于的会话修订',
  request_digest CHAR(64) NOT NULL COMMENT '请求 SHA-256 摘要',
  action_code VARCHAR(48) NOT NULL COMMENT '操作类型，不包含正文',
  state_code VARCHAR(16) NOT NULL COMMENT 'processing、succeeded 或 failed',
  error_status INT UNSIGNED COMMENT '失败结果 HTTP 状态',
  error_code VARCHAR(96) COMMENT '仅保存稳定错误码',
  response_root_id BIGINT UNSIGNED COMMENT '操作成功时完整会话快照的有序值根',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '请求受理毫秒时间戳',
  finished_at BIGINT UNSIGNED COMMENT '操作结束毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_builder_operation (tenant_id,space_id,user_id,request_key),
  KEY idx_builder_activity (tenant_id,space_id,user_id,created_at,request_key),
  KEY idx_builder_revision (tenant_id,space_id,user_id,session_id,expected_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='创建助手操作、幂等回执及审计';

CREATE TABLE studio_builder_preference (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '偏好所有者',
  draft_mode VARCHAR(16) NOT NULL COMMENT '新会话沿用的模式，不含审批决定',
  updated_at BIGINT UNSIGNED NOT NULL COMMENT '上次主动选择的毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_builder_preference (tenant_id,space_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='用户在本空间上次主动选择的草稿修改模式';

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_builder_session_view AS
  SELECT id AS studio_row_id, tenant_id, space_id, user_id, session_id, revision, draft_mode, agent_name, current_key, pending_key, created_at, updated_at
  FROM studio_builder_session;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_builder_operation_view AS
  SELECT id AS studio_row_id, tenant_id, space_id, user_id, request_key, session_id, expected_revision, request_digest, action_code, state_code, error_status, error_code, response_root_id AS response_json, created_at, finished_at
  FROM studio_builder_operation;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_builder_preference_view AS
  SELECT id AS studio_row_id, tenant_id, space_id, user_id, draft_mode, updated_at
  FROM studio_builder_preference;
