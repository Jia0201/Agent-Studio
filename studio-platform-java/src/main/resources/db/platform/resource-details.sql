CREATE TABLE studio_skill_detail (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  skill_id VARCHAR(64) COMMENT '草稿对应的技能标识',
  skill_name VARCHAR(120) NOT NULL COMMENT '技能名',
  summary_text MEDIUMTEXT COMMENT '用途说明',
  skill_type VARCHAR(24) NOT NULL COMMENT '指令或脚本类型',
  publish_state VARCHAR(16) NOT NULL COMMENT '草稿或发布状态',
  base_revision BIGINT UNSIGNED COMMENT '编辑所基于的发布修订',
  published_revision BIGINT UNSIGNED COMMENT '草稿对应的已发布修订',
  content_digest VARCHAR(64) COMMENT '内容摘要',
  archive_hash VARCHAR(64) COMMENT '文件清单归档摘要',
  storage_format VARCHAR(24) COMMENT '归档存储格式，旧包为空',
  package_hash VARCHAR(64) COMMENT '脚本包摘要',
  entrypoint VARCHAR(240) COMMENT '脚本入口',
  python_target VARCHAR(240) COMMENT '目标版本',
  policy_version_id VARCHAR(240) COMMENT '执行策略版本',
  execution_mode VARCHAR(32) COMMENT '正式版执行模式',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_skill_id (skill_id),
  KEY idx_skill_type_publish_state (skill_type,publish_state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='技能草稿与发布文件包索引';

CREATE TABLE studio_skill_file (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '文件顺序',
  file_path VARCHAR(240) NOT NULL COMMENT '包内相对路径',
  content_digest VARCHAR(64) NOT NULL COMMENT '文件摘要',
  file_size INT UNSIGNED NOT NULL COMMENT '文件字节数',
  is_text TINYINT UNSIGNED NOT NULL COMMENT '是否文本文件',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id_ordinal_no (version_id,ordinal_no),
  UNIQUE KEY uk_version_id_file_path (version_id,file_path)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='技能文件索引，不含文件内容';

CREATE TABLE studio_mcp_detail (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  workspace_id VARCHAR(64) COMMENT '来源工作区资源',
  config_name VARCHAR(120) NOT NULL COMMENT '配置名',
  source_type VARCHAR(24) NOT NULL COMMENT '已有服务或接口封装',
  transport_type VARCHAR(32) COMMENT '接入协议',
  service_url VARCHAR(2048) COMMENT '不含凭据的连接地址',
  auth_type VARCHAR(16) COMMENT '认证方式',
  credential_id VARCHAR(64) COMMENT '凭据引用',
  credential_revision BIGINT UNSIGNED COMMENT '固定凭据修订',
  config_digest VARCHAR(64) COMMENT '配置摘要',
  catalog_digest VARCHAR(64) COMMENT '实际目录摘要',
  catalog_config_digest VARCHAR(64) COMMENT '发现目录时的配置摘要',
  enabled_count INT UNSIGNED NOT NULL COMMENT '已启用工具数',
  publish_state VARCHAR(16) NOT NULL COMMENT '发布状态',
  publication_no BIGINT UNSIGNED COMMENT '已发布序号',
  published_resource_id VARCHAR(64) COMMENT '已发布资源',
  published_revision BIGINT UNSIGNED COMMENT '已发布资源修订',
  check_state VARCHAR(48) COMMENT '最近检测结果',
  check_digest VARCHAR(64) COMMENT '最近检测对应的配置摘要',
  check_time_ms BIGINT UNSIGNED COMMENT '最近检测时间毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_source_type_publish_state (source_type,publish_state),
  KEY idx_workspace_id_publication_no (workspace_id,publication_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='工具配置和最近检测状态';

CREATE TABLE studio_mcp_tool (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '工具顺序',
  tool_name VARCHAR(80) NOT NULL COMMENT '工具标识',
  display_name TEXT COMMENT '显示名称',
  description_text TEXT COMMENT '工具说明',
  is_enabled TINYINT UNSIGNED NOT NULL COMMENT '是否启用',
  http_method VARCHAR(12) COMMENT '请求方法',
  request_url VARCHAR(2048) COMMENT '不含凭据的请求地址',
  timeout_ms INT UNSIGNED COMMENT '请求超时毫秒',
  auth_type VARCHAR(16) COMMENT '工具认证方式',
  credential_id VARCHAR(64) COMMENT '工具凭据引用',
  credential_revision BIGINT UNSIGNED COMMENT '工具凭据修订',
  is_input_defined TINYINT UNSIGNED NOT NULL COMMENT '配置是否包含输入定义',
  is_output_defined TINYINT UNSIGNED NOT NULL COMMENT '配置是否包含输出定义',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id_ordinal_no (version_id,ordinal_no),
  UNIQUE KEY uk_version_id_tool_name (version_id,tool_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='固定工具及 HTTP 请求定义';

CREATE TABLE studio_mcp_mapping (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  tool_name VARCHAR(80) NOT NULL COMMENT '工具标识',
  direction_type VARCHAR(16) NOT NULL COMMENT '请求或返回',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '映射顺序',
  source_pointer VARCHAR(512) NOT NULL COMMENT '来源指针',
  target_location VARCHAR(16) NOT NULL COMMENT '映射目标位置',
  target_name VARCHAR(512) NOT NULL COMMENT '目标字段名或对象指针',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id_tool_name_direction_type_ordinal_no (version_id,tool_name,direction_type,ordinal_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='工具请求及响应参数映射';

CREATE TABLE studio_mcp_operation (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  workspace_id VARCHAR(64) NOT NULL COMMENT '工具工作区资源',
  operation_id VARCHAR(64) NOT NULL COMMENT '调试记录',
  record_kind VARCHAR(40) NOT NULL COMMENT '调试或样例或出参候选',
  tool_name VARCHAR(80) NOT NULL COMMENT '工具标识',
  config_revision BIGINT UNSIGNED COMMENT '调试所用修订',
  config_digest VARCHAR(64) NOT NULL COMMENT '调试所用配置摘要',
  catalog_digest VARCHAR(64) COMMENT '调试所用目录摘要',
  operation_state VARCHAR(24) COMMENT '调试状态',
  dispatch_state VARCHAR(32) COMMENT '派发结果',
  error_code VARCHAR(160) COMMENT '错误代码',
  started_ms BIGINT UNSIGNED COMMENT '发起时间毫秒',
  completed_ms BIGINT UNSIGNED COMMENT '完成时间毫秒',
  apply_mode VARCHAR(32) COMMENT '候选出参应用方式',
  is_applicable TINYINT UNSIGNED COMMENT '是否允许应用候选出参',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_workspace_id_tool_name (workspace_id,tool_name),
  KEY idx_operation_id_record_kind (operation_id,record_kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='管理调试和样例来源，不含调试内容';

CREATE TABLE studio_mobile_home (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  home_name VARCHAR(64) NOT NULL COMMENT '首页名',
  template_key VARCHAR(64) COMMENT '内置模板键',
  application_id VARCHAR(64) COMMENT '默认智能体',
  style_code VARCHAR(32) NOT NULL COMMENT '样式标识',
  home_title VARCHAR(64) NOT NULL COMMENT '首页标题',
  summary_text VARCHAR(120) NOT NULL COMMENT '首页说明',
  input_placeholder VARCHAR(80) NOT NULL COMMENT '输入占位',
  is_history_visible TINYINT UNSIGNED NOT NULL COMMENT '是否展示历史',
  is_attachment_visible TINYINT UNSIGNED NOT NULL COMMENT '是否展示附件入口',
  is_voice_visible TINYINT UNSIGNED NOT NULL COMMENT '是否展示语音入口',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_application_id (application_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='移动对话首页版本';

CREATE TABLE studio_home_question (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '展示顺序',
  question_text VARCHAR(200) NOT NULL COMMENT '问题内容',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id_ordinal_no (version_id,ordinal_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='首页快捷问题';

CREATE TABLE studio_home_publication (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  home_id VARCHAR(64) NOT NULL COMMENT '首页资源',
  pinned_version_id VARCHAR(64) NOT NULL COMMENT '固定首页版本',
  pinned_revision BIGINT UNSIGNED NOT NULL COMMENT '固定修订',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_home_id (home_id),
  KEY idx_pinned_version_id (pinned_version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='移动首页发布指针版本';

CREATE TABLE studio_experience_app (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  app_name VARCHAR(80) NOT NULL COMMENT '草稿名称',
  home_id VARCHAR(64) NOT NULL COMMENT '草稿首页资源',
  application_id VARCHAR(64) NOT NULL COMMENT '草稿智能体',
  is_enabled TINYINT UNSIGNED NOT NULL COMMENT '当前是否开放',
  publication_no BIGINT UNSIGNED COMMENT '发布序号',
  public_id VARCHAR(64) COMMENT '公开访问标识',
  access_mode VARCHAR(24) COMMENT '用户身份方式',
  published_home_id VARCHAR(64) COMMENT '发布时首页',
  home_version_id VARCHAR(64) COMMENT '固定首页版本',
  published_application_id VARCHAR(64) COMMENT '发布时智能体',
  application_version_id VARCHAR(64) COMMENT '固定应用版本',
  config_revision BIGINT UNSIGNED COMMENT '固定配置修订',
  config_digest VARCHAR(64) COMMENT '固定配置摘要',
  release_id VARCHAR(64) COMMENT '发布标识',
  deployment_id VARCHAR(64) COMMENT '发布时的部署',
  published_ms BIGINT UNSIGNED COMMENT '正式发布毫秒',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_public_id_is_enabled (public_id,is_enabled),
  KEY idx_release_id (release_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='体验应用草稿及上次发布引用';

CREATE TABLE studio_experience_origin (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  ordinal_no INT UNSIGNED NOT NULL COMMENT '来源顺序',
  origin_value VARCHAR(512) NOT NULL COMMENT '允许来源',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id_ordinal_no (version_id,ordinal_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='体验应用允许嵌入的来源';

CREATE TABLE studio_design_document (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  version_id VARCHAR(64) NOT NULL COMMENT '所属资源的不可变版本标识',
  document_kind VARCHAR(32) NOT NULL COMMENT '文档种类',
  document_name VARCHAR(120) NOT NULL COMMENT '文档名称',
  summary_text VARCHAR(500) COMMENT '文档说明',
  card_id VARCHAR(120) COMMENT '卡片业务标识',
  card_type VARCHAR(32) COMMENT '卡片类型',
  tone_code VARCHAR(24) COMMENT '卡片配色',
  category_code VARCHAR(32) COMMENT '模板分类',
  template_goal VARCHAR(500) COMMENT '模板目标',
  published_version_id VARCHAR(64) COMMENT '发布版本标识',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_version_id (version_id),
  KEY idx_card_id (card_id),
  KEY idx_published_version_id (published_version_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='结果卡片与应用模板索引';
