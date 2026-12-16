CREATE TABLE studio_org_change_log (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  operation_id VARCHAR(64) COMMENT '关联同次操作，迁移基线为空',
  tenant_id VARCHAR(64) NOT NULL COMMENT '目标租户标识',
  space_id VARCHAR(64) COMMENT '目标空间标识，租户级变更为空',
  actor_id VARCHAR(64) COMMENT '操作者标识，初始化和迁移基线为空',
  action_code VARCHAR(32) NOT NULL COMMENT '基线、初始化、创建或重命名',
  old_name VARCHAR(120) COMMENT '变更前名称，新增和基线为空',
  new_name VARCHAR(120) NOT NULL COMMENT '变更后名称',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '变更时间，基线记录迁移时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  KEY idx_operation_id (operation_id),
  KEY idx_tenant_id_space_id_create_time (tenant_id,space_id,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='租户与空间变更历史';

CREATE TABLE studio_org_member_log (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  operation_id VARCHAR(64) COMMENT '关联同次操作，迁移基线为空',
  tenant_id VARCHAR(64) NOT NULL COMMENT '目标租户标识',
  space_id VARCHAR(64) COMMENT '目标空间标识，租户成员变更为空',
  actor_id VARCHAR(64) COMMENT '操作者标识，初始化和迁移基线为空',
  user_id VARCHAR(64) NOT NULL COMMENT '被操作成员标识',
  action_code VARCHAR(32) NOT NULL COMMENT '基线、初始化、加入、修改角色或启停',
  old_role VARCHAR(16) COMMENT '原内置角色，新增和基线为空',
  new_role VARCHAR(16) NOT NULL COMMENT '新内置角色',
  is_old_enabled TINYINT UNSIGNED COMMENT '原成员是否可用，新增和基线为空',
  is_new_enabled TINYINT UNSIGNED NOT NULL COMMENT '变更后成员是否可用',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '变更时间，基线记录迁移时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  KEY idx_operation_id (operation_id),
  KEY idx_tenant_id_space_id_user_id_create_time (tenant_id,space_id,user_id,create_time),
  KEY idx_tenant_id_actor_id_create_time (tenant_id,actor_id,create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='成员内置角色与启停变更历史';
