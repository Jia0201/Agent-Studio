-- H2 (MODE=MySQL;DATABASE_TO_LOWER=TRUE) schema for isolated JUnit tests only.

CREATE TABLE IF NOT EXISTS studio_eval_suite (
  id BIGINT NOT NULL PRIMARY KEY,
  suite_id VARCHAR(64) NOT NULL,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(64) NOT NULL,
  application_id VARCHAR(128) NOT NULL,
  name VARCHAR(120) NOT NULL,
  description VARCHAR(2000) NOT NULL DEFAULT '',
  revision INT NOT NULL,
  version_id VARCHAR(64) NOT NULL,
  body_root_id BIGINT NOT NULL,
  created_at_ms BIGINT NOT NULL,
  updated_at_ms BIGINT NOT NULL,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
  update_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_suite_id ON studio_eval_suite (tenant_id, space_id, suite_id);
CREATE INDEX IF NOT EXISTS idx_eval_suite_app ON studio_eval_suite (tenant_id, space_id, application_id, updated_at_ms);

CREATE TABLE IF NOT EXISTS studio_eval_suite_version (
  id BIGINT NOT NULL PRIMARY KEY,
  version_id VARCHAR(64) NOT NULL,
  suite_id VARCHAR(64) NOT NULL,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  revision INT NOT NULL,
  body_root_id BIGINT NOT NULL,
  created_at_ms BIGINT NOT NULL,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_suite_ver_id ON studio_eval_suite_version (tenant_id, space_id, version_id);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_suite_ver_rev ON studio_eval_suite_version (tenant_id, space_id, suite_id, revision);

CREATE TABLE IF NOT EXISTS studio_eval_experiment (
  id BIGINT NOT NULL PRIMARY KEY,
  experiment_id VARCHAR(64) NOT NULL,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(64) NOT NULL,
  application_id VARCHAR(128) NOT NULL,
  suite_id VARCHAR(64) NOT NULL,
  suite_version_id VARCHAR(64) NOT NULL,
  candidate_version_id VARCHAR(128) NOT NULL,
  baseline_version_id VARCHAR(128),
  trials INT NOT NULL DEFAULT 1,
  status VARCHAR(32) NOT NULL,
  release_gate VARCHAR(32) NOT NULL DEFAULT 'pass',
  pass_rate DOUBLE NOT NULL DEFAULT 0,
  pass_at_k DOUBLE NOT NULL DEFAULT 0,
  pass_power_k DOUBLE NOT NULL DEFAULT 0,
  avg_score DOUBLE NOT NULL DEFAULT 0,
  body_root_id BIGINT NOT NULL,
  created_at_ms BIGINT NOT NULL,
  completed_at_ms BIGINT,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
  update_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_exp_id ON studio_eval_experiment (tenant_id, space_id, experiment_id);
CREATE INDEX IF NOT EXISTS idx_eval_exp_app ON studio_eval_experiment (tenant_id, space_id, application_id, created_at_ms);

CREATE TABLE IF NOT EXISTS studio_eval_human_review (
  id BIGINT NOT NULL PRIMARY KEY,
  review_id VARCHAR(64) NOT NULL,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  experiment_id VARCHAR(64) NOT NULL,
  case_id VARCHAR(80) NOT NULL,
  trial_index INT NOT NULL DEFAULT 0,
  reviewer VARCHAR(80) NOT NULL,
  passed TINYINT NOT NULL,
  score DOUBLE NOT NULL,
  comment VARCHAR(2000) NOT NULL DEFAULT '',
  model_passed TINYINT,
  agrees_with_model TINYINT,
  created_at_ms BIGINT NOT NULL,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_review_id ON studio_eval_human_review (tenant_id, space_id, review_id);
CREATE INDEX IF NOT EXISTS idx_eval_review_exp ON studio_eval_human_review (tenant_id, space_id, experiment_id, created_at_ms);

CREATE TABLE IF NOT EXISTS studio_eval_idempotency (
  id BIGINT NOT NULL PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(64) NOT NULL,
  scope_key VARCHAR(128) NOT NULL,
  request_key CHAR(64) NOT NULL,
  request_digest CHAR(64) NOT NULL,
  response_root_id BIGINT NOT NULL,
  created_at_ms BIGINT NOT NULL,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_idemp ON studio_eval_idempotency (tenant_id, space_id, user_id, scope_key, request_key);

CREATE TABLE IF NOT EXISTS studio_eval_skill_suite (
  id BIGINT NOT NULL PRIMARY KEY,
  suite_id VARCHAR(64) NOT NULL,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(64) NOT NULL,
  skill_id VARCHAR(128),
  skill_name VARCHAR(120) NOT NULL,
  name VARCHAR(120) NOT NULL,
  revision INT NOT NULL,
  body_root_id BIGINT NOT NULL,
  created_at_ms BIGINT NOT NULL,
  updated_at_ms BIGINT NOT NULL,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
  update_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_skill_suite_id ON studio_eval_skill_suite (tenant_id, space_id, suite_id);

CREATE TABLE IF NOT EXISTS studio_eval_skill_run (
  id BIGINT NOT NULL PRIMARY KEY,
  run_id VARCHAR(64) NOT NULL,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(64) NOT NULL,
  suite_id VARCHAR(64),
  skill_id VARCHAR(128),
  skill_name VARCHAR(120) NOT NULL,
  release_gate VARCHAR(32) NOT NULL,
  overall_score DOUBLE NOT NULL,
  trace_id VARCHAR(64) NOT NULL,
  body_root_id BIGINT NOT NULL,
  created_at_ms BIGINT NOT NULL,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_eval_skill_run_id ON studio_eval_skill_run (tenant_id, space_id, run_id);

-- An immutable typed tree per revision. A suite, its version and replay receipt share one root.
CREATE TABLE IF NOT EXISTS studio_eval_value_node (
  id BIGINT NOT NULL PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  space_id VARCHAR(64) NOT NULL,
  root_id BIGINT NOT NULL,
  parent_id BIGINT NOT NULL,
  position_no INT NOT NULL,
  field_name CLOB,
  value_type VARCHAR(12) NOT NULL,
  child_count INT NOT NULL,
  integer_value BIGINT,
  text_value CLOB,
  previous_root_id BIGINT,
  create_time TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3),
  CONSTRAINT uk_eval_value_position UNIQUE (tenant_id, space_id, root_id, position_no)
);
