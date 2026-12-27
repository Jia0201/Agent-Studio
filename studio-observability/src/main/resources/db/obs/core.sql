CREATE TABLE obs_trace_key (
    {base},
    trace_id VARCHAR(128) NOT NULL,
    UNIQUE KEY uk_trace (tenant_id,workspace_id,trace_id)
) {engine} COMMENT='链路写入串行化键';

CREATE TABLE obs_trace (
    {base},
    trace_id VARCHAR(128) NOT NULL,
    root_span_name VARCHAR(512) NOT NULL,
    service_name VARCHAR(255) NOT NULL,
    agent_id VARCHAR(128),
    agent_name VARCHAR(255),
    session_id VARCHAR(128),
    run_id VARCHAR(128),
    primary_model VARCHAR(255),
    primary_provider VARCHAR(255),
    status VARCHAR(16) NOT NULL,
    start_time_ms BIGINT NOT NULL,
    end_time_ms BIGINT NOT NULL,
    duration_ms DOUBLE NOT NULL,
    span_count INT NOT NULL,
    llm_call_count INT NOT NULL,
    tool_call_count INT NOT NULL,
    handoff_count INT NOT NULL,
    error_count INT NOT NULL,
    input_tokens BIGINT NOT NULL,
    output_tokens BIGINT NOT NULL,
    cache_read_tokens BIGINT NOT NULL,
    reasoning_tokens BIGINT NOT NULL,
    total_tokens BIGINT NOT NULL,
    cost_usd DOUBLE NOT NULL,
    input_preview MEDIUMTEXT,
    output_preview MEDIUMTEXT,
    anomaly_count INT NOT NULL,
    evaluation_count INT NOT NULL,
    avg_evaluation_score DOUBLE,
    UNIQUE KEY uk_trace (tenant_id,workspace_id,trace_id),
    KEY idx_time (tenant_id,workspace_id,start_time_ms,trace_id),
    KEY idx_agent_time (tenant_id,workspace_id,agent_id,start_time_ms,trace_id),
    KEY idx_duration (tenant_id,workspace_id,duration_ms),
    KEY idx_run (tenant_id,workspace_id,run_id,start_time_ms,trace_id),
    KEY idx_service (tenant_id,workspace_id,service_name,start_time_ms)
) {engine} COMMENT='链路列表投影';

CREATE TABLE obs_trace_tool (
    {base},
    trace_id VARCHAR(128) NOT NULL,
    tool_name VARCHAR(512) NOT NULL,
    ordinal_no INT UNSIGNED NOT NULL,
    UNIQUE KEY uk_tool_order (tenant_id,workspace_id,trace_id,ordinal_no)
) {engine} COMMENT='链路工具检索';

CREATE TABLE obs_span_stat (
    {base},
    trace_id VARCHAR(128) NOT NULL,
    span_id VARCHAR(128) NOT NULL,
    kind VARCHAR(32) NOT NULL,
    model VARCHAR(255),
    provider VARCHAR(255),
    tool_name VARCHAR(512),
    name VARCHAR(512) NOT NULL,
    input_tokens BIGINT NOT NULL,
    output_tokens BIGINT NOT NULL,
    cache_read_tokens BIGINT NOT NULL,
    reasoning_tokens BIGINT NOT NULL,
    total_tokens BIGINT NOT NULL,
    cost_usd DOUBLE NOT NULL,
    duration_ms DOUBLE NOT NULL,
    status VARCHAR(16) NOT NULL,
    run_id VARCHAR(128),
    start_time_ms BIGINT NOT NULL,
    UNIQUE KEY uk_span (tenant_id,workspace_id,trace_id,span_id),
    KEY idx_run (tenant_id,workspace_id,run_id,start_time_ms,trace_id),
    KEY idx_kind (tenant_id,workspace_id,kind)
) {engine} COMMENT='执行检索及统计投影';

CREATE TABLE obs_evaluation (
    {base},
    record_id VARCHAR(128) NOT NULL,
    trace_id VARCHAR(128) NOT NULL,
    span_id VARCHAR(128),
    run_id VARCHAR(128),
    response_id VARCHAR(128),
    name VARCHAR(512) NOT NULL,
    score_value DOUBLE,
    score_label TEXT,
    passed TINYINT,
    explanation MEDIUMTEXT,
    evaluator_type VARCHAR(32) NOT NULL,
    experiment_id VARCHAR(128),
    created_at_ms BIGINT NOT NULL,
    UNIQUE KEY uk_result (tenant_id,workspace_id,record_id),
    KEY idx_trace (tenant_id,workspace_id,trace_id,created_at_ms),
    KEY idx_experiment (tenant_id,workspace_id,experiment_id,created_at_ms),
    KEY idx_time (tenant_id,workspace_id,created_at_ms)
) {engine} COMMENT='采集到的评分反馈';

CREATE TABLE obs_anomaly (
    {base},
    record_id VARCHAR(128) NOT NULL,
    trace_id VARCHAR(128) NOT NULL,
    span_id VARCHAR(128),
    kind VARCHAR(64) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    title VARCHAR(512) NOT NULL,
    description TEXT NOT NULL,
    detected_at_ms BIGINT NOT NULL,
    UNIQUE KEY uk_anomaly (tenant_id,workspace_id,record_id),
    KEY idx_trace (tenant_id,workspace_id,trace_id,detected_at_ms),
    KEY idx_severity (tenant_id,workspace_id,severity,detected_at_ms),
    KEY idx_time (tenant_id,workspace_id,detected_at_ms)
) {engine} COMMENT='异常索引';
