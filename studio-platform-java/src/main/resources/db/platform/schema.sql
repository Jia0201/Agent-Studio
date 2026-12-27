-- Apply once to a dedicated EMPTY database. Never run on the source.
CREATE TABLE studio_agent_app (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  current_revision BIGINT UNSIGNED NOT NULL COMMENT '当前修订号',
  created_by VARCHAR(64) NOT NULL COMMENT '创建者',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id (tenant_id,space_id,agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体与当前草稿指针';

CREATE TABLE studio_agent_config (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '修订号',
  agent_name VARCHAR(128) COMMENT '应用名称',
  entry_member_key VARCHAR(64) COMMENT '入口成员',
  template_key VARCHAR(64) COMMENT '模板键',
  max_iterations INT UNSIGNED COMMENT '轮数上限',
  timeout_ms INT UNSIGNED COMMENT '超时毫秒',
  max_tokens BIGINT UNSIGNED COMMENT '预算',
  definition_root_id BIGINT UNSIGNED NOT NULL COMMENT '不可变配置快照',
  content_digest VARCHAR(64) NOT NULL COMMENT '配置摘要',
  created_at VARCHAR(40) NOT NULL COMMENT '原业务创建时间',
  created_by VARCHAR(64) NOT NULL COMMENT '创建者',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id_revision (tenant_id,space_id,agent_id,revision),
  KEY idx_tenant_id_space_id_created_by_created_at (tenant_id,space_id,created_by,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='不可变智能体配置';

CREATE TABLE studio_agent_request (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  request_key VARCHAR(64) NOT NULL COMMENT '幂等键',
  request_digest VARCHAR(64) NOT NULL COMMENT '请求摘要',
  response_root_id BIGINT UNSIGNED NOT NULL COMMENT '幂等响应',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_user_id_request_key (tenant_id,space_id,user_id,request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体保存幂等回执';

CREATE TABLE studio_agent_session (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  session_id VARCHAR(64) NOT NULL COMMENT '业务会话标识',
  official_session_id VARCHAR(128) COMMENT '官方会话',
  official_agent_id VARCHAR(128) COMMENT '官方智能体',
  official_chat_id VARCHAR(128) COMMENT '官方对话',
  official_runtime_session_id VARCHAR(128) COMMENT '官方运行会话',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  configuration_revision BIGINT UNSIGNED NOT NULL COMMENT '固定配置修订号',
  runtime_engine VARCHAR(64) NOT NULL COMMENT '引擎',
  created_at VARCHAR(40) NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_session_id (tenant_id,space_id,session_id),
  KEY idx_tenant_id_space_id_user_id_created_at (tenant_id,space_id,user_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='官方会话映射';

CREATE TABLE studio_agent_delivery (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  session_id VARCHAR(64) NOT NULL COMMENT '业务会话标识',
  request_key VARCHAR(64) NOT NULL COMMENT '幂等键',
  request_digest VARCHAR(64) NOT NULL COMMENT '请求摘要',
  delivery_status VARCHAR(24) NOT NULL COMMENT '投递状态',
  receipt_root_id BIGINT UNSIGNED COMMENT '投递回执',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_user_id_session_id_request_key (tenant_id,space_id,user_id,session_id,request_key),
  KEY idx_tenant_id_space_id_session_id (tenant_id,space_id,session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='消息派发回执';

CREATE TABLE studio_iam_user (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  user_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  display_name VARCHAR(120) NOT NULL COMMENT '显示名',
  is_disabled TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '是否停用',
  is_platform_admin TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '是否平台管理员',
  avatar_root_id BIGINT UNSIGNED COMMENT '头像引用',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='账号档案';

CREATE TABLE studio_org_tenant (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_name VARCHAR(120) NOT NULL COMMENT '名称',
  is_enabled TINYINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '是否启用',
  revision BIGINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '修订号',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='租户';

CREATE TABLE studio_org_space (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  space_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_name VARCHAR(80) NOT NULL COMMENT '名称',
  is_default TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '是否默认空间',
  is_enabled TINYINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '是否启用',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_space_id (space_id),
  KEY idx_tenant_id (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='项目空间';

CREATE TABLE studio_org_tenant_member (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  member_role VARCHAR(16) NOT NULL COMMENT '内置角色',
  is_enabled TINYINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '是否启用',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_user_id (tenant_id,user_id),
  KEY idx_user_id_is_enabled (user_id,is_enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='租户成员及内置角色';

CREATE TABLE studio_org_space_member (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  member_role VARCHAR(16) NOT NULL COMMENT '内置角色',
  is_enabled TINYINT UNSIGNED NOT NULL DEFAULT 1 COMMENT '是否启用',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_space_id_user_id (space_id,user_id),
  KEY idx_user_id_is_enabled (user_id,is_enabled)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='空间成员及内置角色';

CREATE TABLE studio_auth_session (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  token_hash VARCHAR(64) NOT NULL COMMENT '会话令牌摘要',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  expires_at BIGINT UNSIGNED NOT NULL COMMENT '到期毫秒',
  last_seen BIGINT UNSIGNED NOT NULL COMMENT '最后活跃毫秒',
  is_revoked TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '是否撤销',
  device_id VARCHAR(64) COMMENT '设备标识，历史会话可为空',
  revoked_at BIGINT UNSIGNED COMMENT '撤销毫秒，未知为空',
  revoked_by VARCHAR(64) COMMENT '撤销人，未知为空',
  revoke_reason VARCHAR(32) COMMENT '撤销原因',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_token_hash (token_hash),
  KEY idx_user_id (user_id),
  KEY idx_expires_at (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='工作台会话';

CREATE TABLE studio_auth_challenge (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  challenge_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  is_consumed TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '是否已作废',
  answer_hash VARCHAR(64) NOT NULL COMMENT '答案摘要',
  binding_hash VARCHAR(64) NOT NULL COMMENT '浏览器绑定摘要',
  expires_at BIGINT UNSIGNED NOT NULL COMMENT '到期毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_challenge_id (challenge_id),
  KEY idx_expires_at (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='一次性验证码';

CREATE TABLE studio_auth_rate (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  auth_rate_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  rate_bucket BIGINT UNSIGNED NOT NULL COMMENT '分钟桶',
  hits INT UNSIGNED NOT NULL COMMENT '次数',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_auth_rate_id (auth_rate_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='认证限流桶';

CREATE TABLE studio_biz_request (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  actor_id VARCHAR(64) NOT NULL COMMENT '操作人',
  scope_id VARCHAR(64) NOT NULL COMMENT '授权范围',
  request_key VARCHAR(120) NOT NULL COMMENT '幂等键',
  digest VARCHAR(64) NOT NULL COMMENT '请求摘要',
  response_root_id BIGINT UNSIGNED NOT NULL COMMENT '幂等响应',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_actor_id_scope_id_request_key (actor_id,scope_id,request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='业务幂等回执';

CREATE TABLE studio_res_item (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  resource_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  owner_id VARCHAR(64) NOT NULL COMMENT '所有者',
  item_kind VARCHAR(32) NOT NULL COMMENT '类别',
  api_key_requests_per_second INT UNSIGNED NULL COMMENT 'API Key 每秒请求上限，非密钥资源为空',
  revision BIGINT UNSIGNED NOT NULL COMMENT '修订号',
  is_deleted TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '是否已删除',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_resource_id (resource_id),
  KEY idx_tenant_id_space_id_owner_id_item_kind (tenant_id,space_id,owner_id,item_kind),
  KEY idx_tenant_id_space_id_item_kind_is_deleted_created_at (tenant_id,space_id,item_kind,is_deleted,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='资源身份与当前修订';

CREATE TABLE studio_res_version (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  resource_version_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  resource_id VARCHAR(64) NOT NULL COMMENT '资源标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '修订号',
  body_root_id BIGINT UNSIGNED NOT NULL COMMENT '原始内容快照',
  content_hash VARCHAR(64) NOT NULL COMMENT '内容摘要',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_resource_version_id (resource_version_id),
  UNIQUE KEY uk_resource_id_revision (resource_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='不可变资源版本';

CREATE TABLE studio_iam_audit (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  account_audit_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) COMMENT '租户标识',
  space_id VARCHAR(64) COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  action_code VARCHAR(80) NOT NULL COMMENT '操作',
  target_id VARCHAR(64) NOT NULL COMMENT '目标标识',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  request_id VARCHAR(36) COMMENT '请求关联标识，历史记录未采集留空',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  KEY idx_request_id (request_id),
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_account_audit_id (account_audit_id),
  KEY idx_tenant_id_space_id_created_at (tenant_id,space_id,created_at),
  KEY idx_target_id_created_at (target_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='平台业务操作审计';

CREATE TABLE studio_model_conversation (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  model_conversation_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  title VARCHAR(120) NOT NULL COMMENT '标题',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_model_conversation_id (model_conversation_id),
  KEY idx_tenant_id_space_id_user_id (tenant_id,space_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型广场会话';

CREATE TABLE studio_model_submission (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  request_key VARCHAR(64) NOT NULL COMMENT '幂等键',
  request_root_id BIGINT UNSIGNED NOT NULL COMMENT '请求快照',
  run_ids_root_id BIGINT UNSIGNED NOT NULL COMMENT '运行标识集合',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_user_id_request_key (tenant_id,space_id,user_id,request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型请求与运行映射';

CREATE TABLE studio_model_run (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  model_run_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  conversation_id VARCHAR(64) COMMENT '会话标识',
  turn_id VARCHAR(64) NOT NULL COMMENT '轮次标识',
  model_side VARCHAR(1) NOT NULL COMMENT '对比侧',
  run_status VARCHAR(32) NOT NULL COMMENT '执行状态',
  attempt_id VARCHAR(64) NOT NULL COMMENT '执行尝试标识',
  snapshot_root_id BIGINT UNSIGNED NOT NULL COMMENT '配置快照',
  previous_attempts_root_id BIGINT UNSIGNED COMMENT '历史尝试',
  request_root_id BIGINT UNSIGNED COMMENT '请求快照',
  output_text LONGTEXT NOT NULL COMMENT '输出',
  result_root_id BIGINT UNSIGNED COMMENT '运行结果',
  usage_root_id BIGINT UNSIGNED COMMENT '用量',
  error_code VARCHAR(100) COMMENT '错误码',
  event_seq BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '事件游标',
  owner_epoch VARCHAR(64) NOT NULL COMMENT '执行权代次',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  ended_at BIGINT COMMENT '结束毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_model_run_id (model_run_id),
  KEY idx_conversation_id_created_at (conversation_id,created_at),
  KEY idx_tenant_id_space_id_user_id (tenant_id,space_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型广场运行';

CREATE TABLE studio_model_experiment (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  model_experiment_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  experiment_name VARCHAR(120) NOT NULL COMMENT '名称',
  snapshot_root_id BIGINT UNSIGNED NOT NULL COMMENT '配置快照',
  frozen_root_id BIGINT UNSIGNED NOT NULL COMMENT '固定版本快照',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_model_experiment_id (model_experiment_id),
  KEY idx_tenant_id_space_id_user_id (tenant_id,space_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型对比实验';

CREATE TABLE studio_model_asset_session (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  model_asset_session_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  item_kind VARCHAR(20) NOT NULL COMMENT '类别',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_model_asset_session_id (model_asset_session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='素材上传会话';

CREATE TABLE studio_agent_release (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  agent_publication_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  version_number BIGINT UNSIGNED NOT NULL COMMENT '发布版本号',
  configuration_revision BIGINT UNSIGNED NOT NULL COMMENT '固定配置修订号',
  configuration_hash VARCHAR(64) NOT NULL COMMENT '配置摘要',
  application_version_id VARCHAR(64) NOT NULL COMMENT '应用版本标识',
  load_receipt_root_id BIGINT UNSIGNED NOT NULL COMMENT '加载回执',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_agent_publication_id (agent_publication_id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id_version_number (tenant_id,space_id,agent_id,version_number),
  UNIQUE KEY uk_tenant_id_space_id_agent_id_configuration_revision (tenant_id,space_id,agent_id,configuration_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体发布版本';

CREATE TABLE studio_agent_deployment (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  agent_deployment_id VARCHAR(64) NOT NULL COMMENT '原业务标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '修订号',
  release_id VARCHAR(64) NOT NULL COMMENT '发布标识',
  previous_release_id VARCHAR(64) COMMENT '前一发布标识',
  updated_at BIGINT UNSIGNED NOT NULL COMMENT '业务更新时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_agent_deployment_id (agent_deployment_id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id (tenant_id,space_id,agent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体部署指针';

CREATE TABLE studio_agent_publish_request (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  request_key VARCHAR(64) NOT NULL COMMENT '幂等键',
  request_hash VARCHAR(64) NOT NULL COMMENT '请求摘要',
  response_root_id BIGINT UNSIGNED NOT NULL COMMENT '幂等响应',
  created_at BIGINT UNSIGNED NOT NULL COMMENT '原业务创建时间',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_user_id_request_key (tenant_id,space_id,user_id,request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='发布操作幂等回执';

CREATE TABLE studio_iam_identity (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  identity_type VARCHAR(24) NOT NULL COMMENT '身份类别',
  identifier VARCHAR(128) NOT NULL COMMENT '登录标识',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_identity_type_identifier (identity_type,identifier),
  UNIQUE KEY uk_user_id_identity_type (user_id,identity_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='登录身份';

CREATE TABLE studio_auth_credential (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  credential_type VARCHAR(24) NOT NULL COMMENT '凭据类别',
  password_hash VARCHAR(512) NOT NULL COMMENT '带参数的口令哈希',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_user_id_credential_type (user_id,credential_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='认证凭据';

CREATE TABLE studio_auth_device (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  device_id VARCHAR(64) NOT NULL COMMENT '设备标识',
  browser_hash VARCHAR(64) NOT NULL COMMENT '浏览器标记摘要',
  last_login BIGINT UNSIGNED NOT NULL COMMENT '最近登录毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_device_id (device_id),
  UNIQUE KEY uk_user_id_browser_hash (user_id,browser_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='登录设备';

CREATE TABLE studio_auth_lock (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  failure_count INT UNSIGNED NOT NULL COMMENT '窗口内失败次数',
  window_start BIGINT UNSIGNED NOT NULL COMMENT '窗口开始毫秒',
  locked_until BIGINT UNSIGNED NOT NULL COMMENT '锁定截止毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='账号失败锁定';

CREATE TABLE studio_auth_login_log (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  user_id VARCHAR(64) COMMENT '账号标识',
  device_id VARCHAR(64) COMMENT '设备标识',
  result_code VARCHAR(40) NOT NULL COMMENT '认证结果',
  occurred_at BIGINT UNSIGNED NOT NULL COMMENT '事件毫秒',
  request_id VARCHAR(36) COMMENT '请求关联标识，历史记录未采集留空',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  KEY idx_request_id (request_id),
  CONSTRAINT pk_id PRIMARY KEY (id),
  KEY idx_user_id_occurred_at (user_id,occurred_at),
  KEY idx_result_code_occurred_at (result_code,occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='登录事件';

CREATE TABLE studio_iam_role (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  role_id VARCHAR(64) NOT NULL COMMENT '角色标识',
  scope_type VARCHAR(16) NOT NULL COMMENT '授权层级',
  scope_id VARCHAR(64) NOT NULL COMMENT '范围标识',
  role_name VARCHAR(80) NOT NULL COMMENT '角色名称',
  created_by VARCHAR(64) NOT NULL COMMENT '创建者',
  is_deleted TINYINT UNSIGNED NOT NULL COMMENT '是否停用',
  active_name VARCHAR(80) GENERATED ALWAYS AS (IF(is_deleted=0,role_name,NULL)) STORED COMMENT '仅活动角色占用名称',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_role_id (role_id),
  UNIQUE KEY uk_scope_type_scope_id_active_name (scope_type,scope_id,active_name),
  KEY idx_scope_type_scope_id_is_deleted (scope_type,scope_id,is_deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='自定义角色';

CREATE TABLE studio_iam_permission (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  permission_code VARCHAR(64) NOT NULL COMMENT '权限编码',
  permission_type VARCHAR(16) NOT NULL COMMENT '权限类别',
  target_key VARCHAR(160) NOT NULL COMMENT '菜单键或接口操作或资源动作',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_permission_code (permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='菜单接口和资源权限目录';

CREATE TABLE studio_iam_role_permission (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  role_id VARCHAR(64) NOT NULL COMMENT '角色标识',
  permission_code VARCHAR(64) NOT NULL COMMENT '权限编码',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_role_id_permission_code (role_id,permission_code),
  KEY idx_permission_code (permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='角色授权';

CREATE TABLE studio_iam_user_role (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  role_id VARCHAR(64) NOT NULL COMMENT '角色标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  granted_by VARCHAR(64) NOT NULL COMMENT '最近授权人',
  is_revoked TINYINT UNSIGNED NOT NULL COMMENT '是否撤销',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_role_id_user_id (role_id,user_id),
  KEY idx_user_id_is_revoked (user_id,is_revoked)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='用户角色分配';

CREATE TABLE studio_iam_resource_grant (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  role_id VARCHAR(64) NOT NULL COMMENT '角色标识',
  resource_id VARCHAR(64) NOT NULL COMMENT '资源标识',
  permission_code VARCHAR(64) NOT NULL COMMENT '权限编码',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_role_id_resource_id_permission_code (role_id,resource_id,permission_code),
  KEY idx_resource_id (resource_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='角色资源授权';

CREATE TABLE studio_iam_grant_log (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  role_id VARCHAR(64) NOT NULL COMMENT '角色标识',
  actor_id VARCHAR(64) NOT NULL COMMENT '操作者',
  subject_id VARCHAR(64) COMMENT '授权对象',
  action_code VARCHAR(32) NOT NULL COMMENT '操作编码',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  KEY idx_role_id_create_time (role_id,create_time),
  KEY idx_subject_id_create_time (subject_id,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='授权变更历史';

CREATE TABLE studio_agent_strategy (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '配置修订号',
  execution_mode VARCHAR(16) NOT NULL COMMENT '执行方式 react 或 plan',
  collaboration_mode VARCHAR(16) NOT NULL COMMENT '协作方式 single、supervisor 或 teams',
  is_replan_enabled TINYINT UNSIGNED NOT NULL COMMENT '计划模式允许重新规划',
  is_progress_visible TINYINT UNSIGNED NOT NULL COMMENT '向用户展示进度',
  max_steps SMALLINT UNSIGNED COMMENT '计划步骤上限，空值表示继承',
  max_replans SMALLINT UNSIGNED COMMENT '调整计划上限，零表示禁止重规划',
  is_progress_shared TINYINT UNSIGNED NOT NULL COMMENT '团队共享进度',
  is_discussion_enabled TINYINT UNSIGNED NOT NULL COMMENT '成员可讨论',
  is_review_enabled TINYINT UNSIGNED NOT NULL COMMENT '成员可互审',
  is_reassignment_enabled TINYINT UNSIGNED NOT NULL COMMENT '负责人可改派任务',
  max_parallelism SMALLINT UNSIGNED COMMENT '并行任务上限',
  max_rounds SMALLINT UNSIGNED COMMENT '讨论轮数上限',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_space_agent_revision (tenant_id,space_id,agent_id,revision),
  CONSTRAINT ck_strategy_mode CHECK (execution_mode IN ('react','plan') AND collaboration_mode IN ('single','supervisor','teams')),
  CONSTRAINT ck_strategy_bounds CHECK ((max_steps IS NULL OR max_steps BETWEEN 1 AND 100)
    AND (max_replans IS NULL OR max_replans <= 20)
    AND (max_parallelism IS NULL OR max_parallelism BETWEEN 1 AND 8)
    AND (max_rounds IS NULL OR max_rounds BETWEEN 1 AND 10))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体版本的执行与协作策略';

CREATE TABLE studio_agent_member (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '配置修订号',
  member_key VARCHAR(64) NOT NULL COMMENT '成员键',
  member_name VARCHAR(128) NOT NULL COMMENT '成员名',
  member_role VARCHAR(80) COMMENT '成员职责',
  system_prompt MEDIUMTEXT NOT NULL COMMENT '成员指令',
  is_entry TINYINT UNSIGNED NOT NULL COMMENT '是否入口',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id_revision_member_key (tenant_id,space_id,agent_id,revision,member_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='版本成员';

CREATE TABLE studio_agent_delegation (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '配置修订号',
  member_key VARCHAR(64) NOT NULL COMMENT '成员键',
  target_key VARCHAR(64) NOT NULL COMMENT '允许委派的目标',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id_revision_member_key_target_key (tenant_id,space_id,agent_id,revision,member_key,target_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='版本成员允许委派关系';

CREATE TABLE studio_agent_binding (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '配置修订号',
  member_key VARCHAR(64) NOT NULL COMMENT '成员键',
  binding_type VARCHAR(24) NOT NULL COMMENT '模型或供应商或凭据或技能或工具或记忆',
  resource_id VARCHAR(64) NOT NULL COMMENT '绑定对象',
  resource_revision VARCHAR(20) NOT NULL COMMENT '外部资源原始修订号',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '在同类中的位置',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_agent_id_revision_member_key_binding_type_ (tenant_id,space_id,agent_id,revision,member_key,binding_type,ordinal_no),
  KEY idx_resource_id_resource_revision (resource_id,resource_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='成员固定资源';

CREATE TABLE studio_agent_deploy_log (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  deployment_id VARCHAR(64) NOT NULL COMMENT '部署标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '指针修订号',
  previous_release_id VARCHAR(64) COMMENT '原发布标识',
  release_id VARCHAR(64) NOT NULL COMMENT '目标发布标识',
  action_code VARCHAR(24) NOT NULL COMMENT '发布回退或历史基线',
  occurred_at BIGINT UNSIGNED NOT NULL COMMENT '原业务毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_deployment_id_revision (deployment_id,revision),
  KEY idx_tenant_id_space_id_agent_id_occurred_at (tenant_id,space_id,agent_id,occurred_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='部署指针历史';

CREATE TABLE studio_res_dependency (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '源版本标识',
  relation_code VARCHAR(40) NOT NULL COMMENT '关联类别',
  target_id VARCHAR(128) NOT NULL COMMENT '目标业务标识',
  target_revision VARCHAR(20) COMMENT '只有实际固定版本时记录',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id_relation_code_target_id (version_id,relation_code,target_id),
  KEY idx_target_id_relation_code (target_id,relation_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='资源版本引用';

CREATE TABLE studio_res_change (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  actor_id VARCHAR(64) COMMENT '原始操作未留痕时为空',
  resource_id VARCHAR(64) NOT NULL COMMENT '资源标识',
  version_id VARCHAR(64) NOT NULL COMMENT '版本标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '资源修订号',
  action_code VARCHAR(24) NOT NULL COMMENT '保存或迁移基线',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_tenant_id_space_id_resource_id_revision (tenant_id,space_id,resource_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='资源修订操作';

CREATE TABLE studio_model_turn_run (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '账号标识',
  request_key VARCHAR(64) NOT NULL COMMENT '原请求幂等键',
  run_id VARCHAR(64) NOT NULL COMMENT '模型运行标识',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '提交中的位置',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_tenant_id_space_id_user_id_request_key_ordinal_no (tenant_id,space_id,user_id,request_key,ordinal_no),
  KEY idx_run_id (run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型请求关联运行';

CREATE TABLE studio_schema_check (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  schema_code VARCHAR(32) NOT NULL COMMENT '结构版本',
  source_count BIGINT UNSIGNED NOT NULL COMMENT '已校验的源记录总数',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_schema_code (schema_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='核验完成标记';

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_app_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS workspace_id, agent_id AS agent_id, current_revision AS current_revision, created_by AS created_by
  FROM studio_agent_app;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_config_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS workspace_id, agent_id AS agent_id, revision AS revision, agent_name AS agent_name, definition_root_id AS definition_json, content_digest AS content_sha256, created_at AS created_at, created_by AS created_by
  FROM studio_agent_config;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_request_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS workspace_id, user_id AS user_id, request_key AS request_key, request_digest AS request_sha256, response_root_id AS response_json
  FROM studio_agent_request;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_session_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS workspace_id, user_id AS user_id, session_id AS session_id, official_session_id AS official_session_id, official_agent_id AS official_agent_id, official_chat_id AS official_chat_id, official_runtime_session_id AS official_runtime_session_id, agent_id AS agent_id, configuration_revision AS configuration_revision, runtime_engine AS engine, created_at AS created_at
  FROM studio_agent_session;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_delivery_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS workspace_id, user_id AS user_id, session_id AS session_id, request_key AS request_key, request_digest AS request_sha256, delivery_status AS delivery_status, receipt_root_id AS receipt_json
  FROM studio_agent_delivery;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_iam_user_view AS
  SELECT u.id AS studio_row_id, u.user_id AS id, i.identifier AS phone, p.password_hash AS password_hash, u.display_name AS display_name, u.is_disabled AS disabled, u.is_platform_admin AS platform_admin, u.avatar_root_id AS avatar_json, u.created_at AS created_at
  FROM studio_iam_user u JOIN studio_iam_identity i ON i.user_id=u.user_id AND i.identity_type='phone' JOIN studio_auth_credential p ON p.user_id=u.user_id AND p.credential_type='password';

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_org_tenant_view AS
  SELECT id AS studio_row_id, tenant_id AS id, tenant_name AS name, is_enabled AS enabled, revision AS revision, created_at AS created_at
  FROM studio_org_tenant;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_org_space_view AS
  SELECT id AS studio_row_id, space_id AS id, tenant_id AS tenant_id, space_name AS name, is_default AS is_default, is_enabled AS enabled, created_at AS created_at
  FROM studio_org_space;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_org_tenant_member_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, user_id AS user_id, member_role AS role, is_enabled AS enabled
  FROM studio_org_tenant_member;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_org_space_member_view AS
  SELECT id AS studio_row_id, space_id AS space_id, user_id AS user_id, member_role AS role, is_enabled AS enabled
  FROM studio_org_space_member;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_auth_session_view AS
  SELECT id AS studio_row_id, token_hash AS token_hash, user_id AS user_id, space_id AS space_id, expires_at AS expires_at, last_seen AS last_seen, is_revoked AS revoked
  FROM studio_auth_session;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_auth_challenge_view AS
  SELECT id AS studio_row_id, challenge_id AS id, answer_hash AS answer_hash, binding_hash AS binding_hash, expires_at AS expires_at
  FROM studio_auth_challenge;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_auth_rate_view AS
  SELECT id AS studio_row_id, auth_rate_id AS id, rate_bucket AS bucket, hits AS hits
  FROM studio_auth_rate;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_biz_request_view AS
  SELECT id AS studio_row_id, actor_id AS actor_id, scope_id AS scope_id, request_key AS request_key, digest AS digest, response_root_id AS response_json
  FROM studio_biz_request;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_res_item_view AS
  SELECT id AS studio_row_id, resource_id AS id, tenant_id AS tenant_id, space_id AS space_id, owner_id AS owner_id, item_kind AS kind, revision AS revision, is_deleted AS deleted, created_at AS created_at, api_key_requests_per_second AS api_key_requests_per_second
  FROM studio_res_item;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_res_version_view AS
  SELECT id AS studio_row_id, resource_version_id AS id, resource_id AS resource_id, revision AS revision, body_root_id AS body_json, content_hash AS content_hash, created_at AS created_at
  FROM studio_res_version;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_iam_audit_view AS
  SELECT id AS studio_row_id, account_audit_id AS id, request_id AS request_id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, action_code AS action, target_id AS target_id, created_at AS created_at
  FROM studio_iam_audit;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_model_conversation_view AS
  SELECT id AS studio_row_id, model_conversation_id AS id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, title AS title, created_at AS created_at
  FROM studio_model_conversation;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_model_submission_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, request_key AS request_key, request_root_id AS request_json, run_ids_root_id AS run_ids
  FROM studio_model_submission;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_model_run_view AS
  SELECT id AS studio_row_id, model_run_id AS id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, conversation_id AS conversation_id, turn_id AS turn_id, model_side AS side, run_status AS status, attempt_id AS attempt_id, snapshot_root_id AS snapshot_json, previous_attempts_root_id AS previous_attempts_json, request_root_id AS request_json, output_text AS output_text, result_root_id AS result_json, usage_root_id AS usage_json, error_code AS error_code, event_seq AS event_seq, owner_epoch AS owner_epoch, created_at AS created_at, ended_at AS ended_at
  FROM studio_model_run;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_model_experiment_view AS
  SELECT id AS studio_row_id, model_experiment_id AS id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, experiment_name AS name, snapshot_root_id AS snapshot_json, frozen_root_id AS frozen_json, created_at AS created_at
  FROM studio_model_experiment;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_model_asset_session_view AS
  SELECT id AS studio_row_id, model_asset_session_id AS id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, item_kind AS kind, created_at AS created_at
  FROM studio_model_asset_session;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_release_view AS
  SELECT id AS studio_row_id, agent_publication_id AS id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, agent_id AS agent_id, version_number AS version_number, configuration_revision AS configuration_revision, configuration_hash AS configuration_hash, application_version_id AS application_version_id, load_receipt_root_id AS load_receipt_json, created_at AS created_at
  FROM studio_agent_release;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_deployment_view AS
  SELECT id AS studio_row_id, agent_deployment_id AS id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, agent_id AS agent_id, revision AS revision, release_id AS release_id, previous_release_id AS previous_release_id, updated_at AS updated_at
  FROM studio_agent_deployment;

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_agent_publish_request_view AS
  SELECT id AS studio_row_id, tenant_id AS tenant_id, space_id AS space_id, user_id AS user_id, request_key AS request_key, request_hash AS request_hash, response_root_id AS response_json, created_at AS created_at
  FROM studio_agent_publish_request;

INSERT INTO studio_iam_permission (id,permission_code,permission_type,target_key) VALUES
 (1326339588096000001,'menu.home','menu','/home'),
 (1326339588096000002,'menu.experience','menu','/experience'),
 (1326339588096000003,'menu.templates','menu','/templates'),
 (1326339588096000004,'menu.mobile-home','menu','/mobile-home'),
 (1326339588096000005,'menu.cards','menu','/cards'),
 (1326339588096000006,'menu.tenants','menu','/spaces'),
 (1326339588096000007,'menu.settings','menu','/settings'),
 (1326339588096000008,'menu.playground','menu','/playground/chat'),
 (1326339588096000009,'menu.observability','menu','/observability'),
 (1326339588096000010,'menu.evaluations','menu','/evaluations'),
 (1326339588096000011,'menu.skills','menu','/skills'),
 (1326339588096000012,'menu.mcp','menu','/mcp'),
 (1326339588096000013,'menu.prompts','menu','/prompts'),
 (1326339588096000014,'menu.models','menu','/models'),
 (1326339588096000015,'menu.knowledge','menu','/knowledge'),
 (1326339588096000016,'menu.explore','menu','/explore/agents'),
 (1326339588096000017,'menu.agents','menu','/agents'),
 (1326339588096000018,'platform.tenants.read','api','GET /platform/tenants'),
 (1326339588096000019,'tenant.members.read','api','GET /tenants/{tenant}/members'),
 (1326339588096000020,'space.members.read','api','GET /tenants/{tenant}/workspaces/{space}/members'),
 (1326339588096000021,'prompt.edit','resource','prompt.edit');
