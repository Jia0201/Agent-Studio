CREATE TABLE studio_value_node (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  root_id BIGINT UNSIGNED NOT NULL COMMENT '不可变值集合标识，根行与本行标识相同',
  parent_id BIGINT UNSIGNED NOT NULL COMMENT '所属对象或数组，根为零',
  position_no INT UNSIGNED NOT NULL COMMENT '先序位置，保留对象和数组顺序',
  field_name TEXT COMMENT '对象字段名，数组元素为空',
  field_path VARCHAR(128) COMMENT '可检索的业务路径，不记录动态键',
  value_type VARCHAR(10) NOT NULL COMMENT 'object array string number boolean null',
  value_text LONGTEXT COMMENT '单个标量的原值，数字保持原精度',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '写入时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_root_position (root_id,position_no),
  KEY idx_root_path (root_id,field_path),
  KEY idx_parent_id (parent_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='动态参数、协议回执与版本内容有序字段';

CREATE TABLE studio_agent_parameter (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '租户',
  space_id VARCHAR(64) NOT NULL COMMENT '空间',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体',
  revision BIGINT UNSIGNED NOT NULL COMMENT '配置修订',
  member_key VARCHAR(64) NOT NULL COMMENT '成员',
  parameter_key VARCHAR(128) NOT NULL COMMENT '参数名称',
  setting_mode VARCHAR(40) COMMENT '覆盖模式',
  value_node_id BIGINT UNSIGNED NOT NULL COMMENT '固定参数值根',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '写入时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_agent_member_parameter (tenant_id,space_id,agent_id,revision,member_key,parameter_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='成员模型参数覆盖';
