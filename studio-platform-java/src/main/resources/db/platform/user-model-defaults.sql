CREATE TABLE studio_user_model_default (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
  space_id VARCHAR(64) NOT NULL COMMENT '空间标识',
  user_id VARCHAR(64) NOT NULL COMMENT '用户标识',
  deployment_id VARCHAR(36) NOT NULL COMMENT '个人选择的聊天模型部署 UUID',
  updated_at BIGINT UNSIGNED NOT NULL COMMENT '选择时间，毫秒时间戳',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_user_model_default (tenant_id,space_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='个人在当前空间选择的默认聊天模型部署';

CREATE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_user_model_default_view AS
  SELECT id AS studio_row_id, tenant_id, space_id, user_id, deployment_id, updated_at
  FROM studio_user_model_default;
