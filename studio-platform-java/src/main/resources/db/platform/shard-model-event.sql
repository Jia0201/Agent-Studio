CREATE TABLE {event_table} (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  run_id VARCHAR(64) NOT NULL COMMENT '模型广场运行标识与固定路由键',
  sequence_id BIGINT UNSIGNED NOT NULL COMMENT '运行内连续事件序号',
  attempt_id VARCHAR(64) NOT NULL COMMENT '执行尝试标识',
  event_type VARCHAR(80) NOT NULL COMMENT '事件类型',
  occurred_at BIGINT UNSIGNED NOT NULL COMMENT '原始事件发生毫秒',
  event_status VARCHAR(64) COMMENT '实际返回状态',
  output_text LONGTEXT COMMENT '输出增量',
  output_offset BIGINT UNSIGNED COMMENT '已输出字符偏移',
  reason_code VARCHAR(160) COMMENT '记录的原因',
  provider_job_id VARCHAR(512) COMMENT '上游任务标识',
  is_explicit_retry TINYINT UNSIGNED COMMENT '是否显式重试',
  is_cancellation_confirmed TINYINT UNSIGNED COMMENT '上游是否确认取消',
  field_count INT UNSIGNED NOT NULL COMMENT '其他字段及子节点总数',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_run_id_sequence_id (run_id,sequence_id),
  KEY idx_run_id_attempt_id_sequence_id (run_id,attempt_id,sequence_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型广场执行事件 SHA256-V1';

CREATE TABLE {field_table} (
  id BIGINT UNSIGNED NOT NULL COMMENT '雪花主键',
  event_id BIGINT UNSIGNED NOT NULL COMMENT '同分片事件主键',
  node_no INT UNSIGNED NOT NULL COMMENT '事件内按原字段及数组顺序编号',
  parent_no INT UNSIGNED NOT NULL COMMENT '父节点序号，零为事件根',
  field_name TEXT COMMENT '对象属性名，数组元素留空',
  field_type VARCHAR(16) NOT NULL COMMENT '对象、数组、文本、数字、布尔或空值',
  text_value LONGTEXT COMMENT '文本值',
  numeric_literal TEXT COMMENT '单个数值的无损十进制表示',
  is_true TINYINT UNSIGNED COMMENT '布尔值',
  create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '本行创建时间',
  update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '本行修改时间',
  CONSTRAINT pk_id PRIMARY KEY (id),
  UNIQUE KEY uk_event_id_node_no (event_id,node_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='模型广场事件扩展字段 SHA256-V1';
