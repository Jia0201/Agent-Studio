CREATE TABLE IF NOT EXISTS obs_alert_rule (
    id BIGINT UNSIGNED NOT NULL COMMENT '规则雪花主键',
    tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
    workspace_id VARCHAR(64) NOT NULL COMMENT '空间标识',
    kind VARCHAR(32) NOT NULL COMMENT '异常种类',
    version INT UNSIGNED NOT NULL COMMENT '规则修订号',
    is_enabled TINYINT UNSIGNED NOT NULL COMMENT '当前是否启用',
    min_severity VARCHAR(16) NOT NULL COMMENT '最低触发等级',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_alert_rule_scope_kind (tenant_id, workspace_id, kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='空间告警规则';

CREATE TABLE IF NOT EXISTS obs_alert (
    id BIGINT UNSIGNED NOT NULL COMMENT '告警雪花主键',
    tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
    workspace_id VARCHAR(64) NOT NULL COMMENT '空间标识',
    rule_id BIGINT UNSIGNED NOT NULL COMMENT '触发规则标识',
    rule_version INT UNSIGNED NOT NULL COMMENT '触发时的规则修订号',
    anomaly_id VARCHAR(128) NOT NULL COMMENT '原始异常标识',
    trace_id VARCHAR(128) NOT NULL COMMENT '来源链路标识',
    kind VARCHAR(32) NOT NULL COMMENT '异常种类',
    severity VARCHAR(16) NOT NULL COMMENT '触发时的异常等级',
    detected_at_ms BIGINT NOT NULL COMMENT '异常发现时间戳毫秒',
    status VARCHAR(16) NOT NULL COMMENT '处理状态',
    version INT UNSIGNED NOT NULL COMMENT '处理修订号',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_alert_anomaly (tenant_id, workspace_id, anomaly_id),
    KEY idx_alert_scope (tenant_id, workspace_id, id),
    KEY idx_alert_status (tenant_id, workspace_id, status, id),
    KEY idx_alert_kind (tenant_id, workspace_id, kind, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='异常触发告警及处理状态';

CREATE TABLE IF NOT EXISTS obs_alert_notification (
    id BIGINT UNSIGNED NOT NULL COMMENT '通知雪花主键',
    tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
    workspace_id VARCHAR(64) NOT NULL COMMENT '空间标识',
    alert_id BIGINT UNSIGNED NOT NULL COMMENT '关联告警标识',
    channel VARCHAR(16) NOT NULL COMMENT '站内收件箱',
    occurred_at_ms BIGINT NOT NULL COMMENT '通知创建时间戳毫秒',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_alert_notification (tenant_id, workspace_id, alert_id),
    KEY idx_alert_notification_scope (tenant_id, workspace_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='空间管理员站内告警通知';

CREATE TABLE IF NOT EXISTS obs_alert_audit (
    id BIGINT UNSIGNED NOT NULL COMMENT '审计雪花主键',
    tenant_id VARCHAR(64) NOT NULL COMMENT '租户标识',
    workspace_id VARCHAR(64) NOT NULL COMMENT '空间标识',
    entity_type VARCHAR(16) NOT NULL COMMENT '规则或告警',
    target_id BIGINT UNSIGNED NOT NULL COMMENT '目标对象标识',
    version INT UNSIGNED NOT NULL COMMENT '变更后修订号',
    actor_id VARCHAR(64) NOT NULL COMMENT '操作者或采集主体标识',
    action VARCHAR(24) NOT NULL COMMENT '规则保存或告警处理动作',
    kind VARCHAR(32) NOT NULL COMMENT '异常种类',
    min_severity VARCHAR(16) DEFAULT NULL COMMENT '规则最低等级快照',
    is_enabled TINYINT UNSIGNED DEFAULT NULL COMMENT '规则启用状态快照',
    status VARCHAR(16) DEFAULT NULL COMMENT '变更后告警状态',
    occurred_at_ms BIGINT NOT NULL COMMENT '操作时间戳毫秒',
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_alert_audit_revision (tenant_id, workspace_id, entity_type, target_id, version),
    KEY idx_alert_audit_scope (tenant_id, workspace_id, id),
    KEY idx_alert_audit_kind (tenant_id, workspace_id, kind, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='规则及告警处理修订历史';
