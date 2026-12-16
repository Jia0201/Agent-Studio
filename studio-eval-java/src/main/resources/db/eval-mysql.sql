-- Agent Studio Evaluation Platform - MySQL 8.0 Production DDL
-- Aligned with studio-platform-java v3 conventions:
-- Snowflake BIGINT UNSIGNED PK, multi-tenant scope (tenant_id, space_id, user_id),
-- InnoDB + utf8mb4_bin, DATETIME(3) audit timestamps. Never stores raw credentials.

CREATE TABLE IF NOT EXISTS studio_eval_suite (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  suite_id VARCHAR(64) NOT NULL COMMENT '业务评测集 UUID',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '创建者标识',
  application_id VARCHAR(128) NOT NULL COMMENT '关联智能体应用标识',
  name VARCHAR(120) NOT NULL COMMENT '评测集名称',
  description VARCHAR(2000) NOT NULL DEFAULT '' COMMENT '评测集描述',
  revision INT UNSIGNED NOT NULL COMMENT '当前乐观锁修订号',
  version_id VARCHAR(64) NOT NULL COMMENT '当前不可变版本 UUID',
  body_root_id BIGINT UNSIGNED NOT NULL COMMENT '脱敏内容的不可变根节点',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  updated_at_ms BIGINT UNSIGNED NOT NULL COMMENT '更新毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_eval_suite PRIMARY KEY (id),
  UNIQUE KEY uk_eval_suite_id (tenant_id, space_id, suite_id),
  KEY idx_eval_suite_app (tenant_id, space_id, application_id, updated_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体评测集主表';

CREATE TABLE IF NOT EXISTS studio_eval_suite_version (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '不可变版本 UUID',
  suite_id VARCHAR(64) NOT NULL COMMENT '所属评测集 UUID',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  revision INT UNSIGNED NOT NULL COMMENT '修订号',
  body_root_id BIGINT UNSIGNED NOT NULL COMMENT '脱敏内容的不可变根节点',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  CONSTRAINT pk_eval_suite_version PRIMARY KEY (id),
  UNIQUE KEY uk_eval_suite_ver_id (tenant_id, space_id, version_id),
  UNIQUE KEY uk_eval_suite_ver_rev (tenant_id, space_id, suite_id, revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体评测集不可变版本表';

CREATE TABLE IF NOT EXISTS studio_eval_experiment (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  experiment_id VARCHAR(64) NOT NULL COMMENT '实验批次 UUID',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '发起人标识',
  application_id VARCHAR(128) NOT NULL COMMENT '关联智能体应用标识',
  suite_id VARCHAR(64) NOT NULL COMMENT '评测集 UUID',
  suite_version_id VARCHAR(64) NOT NULL COMMENT '评测集版本 UUID',
  candidate_version_id VARCHAR(128) NOT NULL COMMENT '候选版本标识',
  baseline_version_id VARCHAR(128) COMMENT '基线版本标识',
  trials INT UNSIGNED NOT NULL DEFAULT 1 COMMENT '每用例重复次数 k',
  status VARCHAR(32) NOT NULL COMMENT 'running/completed/failed',
  release_gate VARCHAR(32) NOT NULL DEFAULT 'pass' COMMENT 'pass/review_required',
  pass_rate DOUBLE NOT NULL DEFAULT 0 COMMENT '候选通过率',
  pass_at_k DOUBLE NOT NULL DEFAULT 0 COMMENT '能力指标 pass@k',
  pass_power_k DOUBLE NOT NULL DEFAULT 0 COMMENT '稳定性指标 pass^k',
  avg_score DOUBLE NOT NULL DEFAULT 0 COMMENT '综合加权均分',
  body_root_id BIGINT UNSIGNED NOT NULL COMMENT '脱敏内容的不可变根节点',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  completed_at_ms BIGINT UNSIGNED COMMENT '完成毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_eval_experiment PRIMARY KEY (id),
  UNIQUE KEY uk_eval_exp_id (tenant_id, space_id, experiment_id),
  KEY idx_eval_exp_app (tenant_id, space_id, application_id, created_at_ms),
  KEY idx_eval_exp_suite (tenant_id, space_id, suite_id, created_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='智能体评测实验结果表';

CREATE TABLE IF NOT EXISTS studio_eval_human_review (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  review_id VARCHAR(64) NOT NULL COMMENT '人工复核标识',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  experiment_id VARCHAR(64) NOT NULL COMMENT '所属实验 UUID',
  case_id VARCHAR(80) NOT NULL COMMENT '用例标识',
  trial_index INT UNSIGNED NOT NULL DEFAULT 0 COMMENT 'Trial 序号',
  reviewer VARCHAR(80) NOT NULL COMMENT '复核人标识',
  passed TINYINT(1) NOT NULL COMMENT '人工是否判定通过',
  score DOUBLE NOT NULL COMMENT '人工打分 0-1',
  comment VARCHAR(2000) NOT NULL DEFAULT '' COMMENT '脱敏后的复核评语',
  model_passed TINYINT(1) COMMENT '自动化评分器判定结果',
  agrees_with_model TINYINT(1) COMMENT '人机是否一致',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  CONSTRAINT pk_eval_human_review PRIMARY KEY (id),
  UNIQUE KEY uk_eval_review_id (tenant_id, space_id, review_id),
  KEY idx_eval_review_exp (tenant_id, space_id, experiment_id, created_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='评测人工校准记录表';

CREATE TABLE IF NOT EXISTS studio_eval_idempotency (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '发起人标识',
  scope_key VARCHAR(128) NOT NULL COMMENT '幂等作用域',
  request_key CHAR(64) NOT NULL COMMENT '客户端幂等键 SHA-256',
  request_digest CHAR(64) NOT NULL COMMENT '请求体 SHA-256 摘要',
  response_root_id BIGINT UNSIGNED NOT NULL COMMENT '脱敏内容的不可变根节点',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  CONSTRAINT pk_eval_idempotency PRIMARY KEY (id),
  UNIQUE KEY uk_eval_idemp (tenant_id, space_id, user_id, scope_key, request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='评测写操作幂等回执表';

CREATE TABLE IF NOT EXISTS studio_eval_skill_suite (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  suite_id VARCHAR(64) NOT NULL COMMENT 'Skills 评测集 UUID',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '创建者标识',
  skill_id VARCHAR(128) COMMENT '关联平台 Skill ID',
  skill_name VARCHAR(120) NOT NULL COMMENT 'Skill 名称',
  name VARCHAR(120) NOT NULL COMMENT '评测集名称',
  revision INT UNSIGNED NOT NULL COMMENT '修订号',
  body_root_id BIGINT UNSIGNED NOT NULL COMMENT '脱敏内容的不可变根节点',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  updated_at_ms BIGINT UNSIGNED NOT NULL COMMENT '更新毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_eval_skill_suite PRIMARY KEY (id),
  UNIQUE KEY uk_eval_skill_suite_id (tenant_id, space_id, suite_id),
  KEY idx_eval_skill_suite_skill (tenant_id, space_id, skill_id, updated_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='Skills 专项评测集表';

CREATE TABLE IF NOT EXISTS studio_eval_skill_run (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  run_id VARCHAR(64) NOT NULL COMMENT 'Skills 评测运行 UUID',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '发起人标识',
  suite_id VARCHAR(64) COMMENT '所属 Skills 评测集 UUID',
  skill_id VARCHAR(128) COMMENT '关联平台 Skill ID',
  skill_name VARCHAR(120) NOT NULL COMMENT 'Skill 名称',
  release_gate VARCHAR(32) NOT NULL COMMENT 'pass/review_required',
  overall_score DOUBLE NOT NULL COMMENT '综合得分',
  trace_id VARCHAR(64) NOT NULL COMMENT '关联可观测 Trace ID',
  body_root_id BIGINT UNSIGNED NOT NULL COMMENT '脱敏内容的不可变根节点',
  created_at_ms BIGINT UNSIGNED NOT NULL COMMENT '创建毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  CONSTRAINT pk_eval_skill_run PRIMARY KEY (id),
  UNIQUE KEY uk_eval_skill_run_id (tenant_id, space_id, run_id),
  KEY idx_eval_skill_run_suite (tenant_id, space_id, suite_id, created_at_ms)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='Skills 专项评测执行记录表';

-- An immutable typed tree per revision. A suite, its version and replay receipt share one root.
CREATE TABLE IF NOT EXISTS studio_eval_value_node (
  id BIGINT UNSIGNED NOT NULL PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  root_id BIGINT UNSIGNED NOT NULL,
  parent_id BIGINT UNSIGNED NOT NULL,
  position_no INT NOT NULL,
  field_name LONGTEXT,
  value_type VARCHAR(12) NOT NULL,
  child_count INT NOT NULL,
  integer_value BIGINT,
  text_value LONGTEXT,
  previous_root_id BIGINT UNSIGNED,
  create_time DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT uk_eval_value_position UNIQUE (tenant_id, space_id, root_id, position_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='评测不可变分类型字段和有序子项';
