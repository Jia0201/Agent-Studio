CREATE TABLE studio_model_pin (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '所属租户',
  space_id VARCHAR(64) NOT NULL COMMENT '所属空间',
  user_id VARCHAR(64) NOT NULL COMMENT '资源所有者',
  fingerprint CHAR(64) NOT NULL COMMENT '不可变模型配置的 SHA-256',
  model_name VARCHAR(512) NOT NULL COMMENT '实际模型标识',
  deployment_id VARCHAR(64) COMMENT '平台部署标识，环境引用为空',
  deployment_revision BIGINT UNSIGNED COMMENT '固定部署修订',
  provider_id VARCHAR(64) COMMENT '固定厂商标识',
  provider_revision BIGINT UNSIGNED COMMENT '固定厂商修订',
  credential_id VARCHAR(64) COMMENT '凭据引用，无明文密钥',
  credential_revision BIGINT UNSIGNED COMMENT '固定凭据修订',
  pin_root_id BIGINT UNSIGNED NOT NULL COMMENT '模型参数及来源的不可变字段根',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_fingerprint (fingerprint),
  KEY idx_tenant_space_user_deployment (tenant_id,space_id,user_id,deployment_id,deployment_revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='执行服务按摘要读取的模型版本';

CREATE TABLE studio_compiled_snapshot (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  tenant_id VARCHAR(64) NOT NULL COMMENT '所属租户',
  space_id VARCHAR(64) NOT NULL COMMENT '所属空间',
  user_id VARCHAR(64) NOT NULL COMMENT '配置所有者',
  agent_id VARCHAR(64) NOT NULL COMMENT '智能体标识',
  revision BIGINT UNSIGNED NOT NULL COMMENT '固定配置修订',
  configuration_digest CHAR(64) NOT NULL COMMENT '编译前的配置摘要',
  compilation_key CHAR(64) NOT NULL COMMENT '编译器、主体与配置版本的联合摘要',
  compiled_digest CHAR(64) NOT NULL COMMENT '完整编译结果的 SHA-256',
  definition_root_id BIGINT UNSIGNED NOT NULL COMMENT '执行定义的不可变字段根',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_compilation_key (compilation_key),
  KEY idx_tenant_space_user_agent_revision (tenant_id,space_id,user_id,agent_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='固定执行定义，不存储运行时状态';
