package io.agentstudio.observability.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * MyBatis-Plus ORM entities mapped 1:1 to the backend observation database tables
 * (core.sql, detail.sql sharded obs_detail_00..99, alerts.sql).
 */
public final class ObsEntities {
    private ObsEntities() {}

    @TableName("obs_trace_key")
    public static class ObsTraceKeyRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String traceId;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
    }

    @TableName("obs_trace")
    public static class ObsTraceRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String traceId;
        private String rootSpanName;
        private String serviceName;
        private String agentId;
        private String agentName;
        private String sessionId;
        private String runId;
        private String primaryModel;
        private String primaryProvider;
        private String status;
        private Long startTimeMs;
        private Long endTimeMs;
        private Double durationMs;
        private Integer spanCount;
        private Integer llmCallCount;
        private Integer toolCallCount;
        private Integer handoffCount;
        private Integer errorCount;
        private Long inputTokens;
        private Long outputTokens;
        private Long cacheReadTokens;
        private Long reasoningTokens;
        private Long totalTokens;
        private Double costUsd;
        private String inputPreview;
        private String outputPreview;
        private Integer anomalyCount;
        private Integer evaluationCount;
        private Double avgEvaluationScore;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getRootSpanName() { return rootSpanName; }
        public void setRootSpanName(String rootSpanName) { this.rootSpanName = rootSpanName; }
        public String getServiceName() { return serviceName; }
        public void setServiceName(String serviceName) { this.serviceName = serviceName; }
        public String getAgentId() { return agentId; }
        public void setAgentId(String agentId) { this.agentId = agentId; }
        public String getAgentName() { return agentName; }
        public void setAgentName(String agentName) { this.agentName = agentName; }
        public String getSessionId() { return sessionId; }
        public void setSessionId(String sessionId) { this.sessionId = sessionId; }
        public String getRunId() { return runId; }
        public void setRunId(String runId) { this.runId = runId; }
        public String getPrimaryModel() { return primaryModel; }
        public void setPrimaryModel(String primaryModel) { this.primaryModel = primaryModel; }
        public String getPrimaryProvider() { return primaryProvider; }
        public void setPrimaryProvider(String primaryProvider) { this.primaryProvider = primaryProvider; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public Long getStartTimeMs() { return startTimeMs; }
        public void setStartTimeMs(Long startTimeMs) { this.startTimeMs = startTimeMs; }
        public Long getEndTimeMs() { return endTimeMs; }
        public void setEndTimeMs(Long endTimeMs) { this.endTimeMs = endTimeMs; }
        public Double getDurationMs() { return durationMs; }
        public void setDurationMs(Double durationMs) { this.durationMs = durationMs; }
        public Integer getSpanCount() { return spanCount; }
        public void setSpanCount(Integer spanCount) { this.spanCount = spanCount; }
        public Integer getLlmCallCount() { return llmCallCount; }
        public void setLlmCallCount(Integer llmCallCount) { this.llmCallCount = llmCallCount; }
        public Integer getToolCallCount() { return toolCallCount; }
        public void setToolCallCount(Integer toolCallCount) { this.toolCallCount = toolCallCount; }
        public Integer getHandoffCount() { return handoffCount; }
        public void setHandoffCount(Integer handoffCount) { this.handoffCount = handoffCount; }
        public Integer getErrorCount() { return errorCount; }
        public void setErrorCount(Integer errorCount) { this.errorCount = errorCount; }
        public Long getInputTokens() { return inputTokens; }
        public void setInputTokens(Long inputTokens) { this.inputTokens = inputTokens; }
        public Long getOutputTokens() { return outputTokens; }
        public void setOutputTokens(Long outputTokens) { this.outputTokens = outputTokens; }
        public Long getCacheReadTokens() { return cacheReadTokens; }
        public void setCacheReadTokens(Long cacheReadTokens) { this.cacheReadTokens = cacheReadTokens; }
        public Long getReasoningTokens() { return reasoningTokens; }
        public void setReasoningTokens(Long reasoningTokens) { this.reasoningTokens = reasoningTokens; }
        public Long getTotalTokens() { return totalTokens; }
        public void setTotalTokens(Long totalTokens) { this.totalTokens = totalTokens; }
        public Double getCostUsd() { return costUsd; }
        public void setCostUsd(Double costUsd) { this.costUsd = costUsd; }
        public String getInputPreview() { return inputPreview; }
        public void setInputPreview(String inputPreview) { this.inputPreview = inputPreview; }
        public String getOutputPreview() { return outputPreview; }
        public void setOutputPreview(String outputPreview) { this.outputPreview = outputPreview; }
        public Integer getAnomalyCount() { return anomalyCount; }
        public void setAnomalyCount(Integer anomalyCount) { this.anomalyCount = anomalyCount; }
        public Integer getEvaluationCount() { return evaluationCount; }
        public void setEvaluationCount(Integer evaluationCount) { this.evaluationCount = evaluationCount; }
        public Double getAvgEvaluationScore() { return avgEvaluationScore; }
        public void setAvgEvaluationScore(Double avgEvaluationScore) { this.avgEvaluationScore = avgEvaluationScore; }
    }

    @TableName("obs_trace_tool")
    public static class ObsTraceToolRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String traceId;
        private String toolName;
        private Integer ordinalNo;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getToolName() { return toolName; }
        public void setToolName(String toolName) { this.toolName = toolName; }
        public Integer getOrdinalNo() { return ordinalNo; }
        public void setOrdinalNo(Integer ordinalNo) { this.ordinalNo = ordinalNo; }
    }

    @TableName("obs_span_stat")
    public static class ObsSpanStatRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String traceId;
        private String spanId;
        private String kind;
        private String model;
        private String provider;
        private String toolName;
        private String name;
        private Long inputTokens;
        private Long outputTokens;
        private Long cacheReadTokens;
        private Long reasoningTokens;
        private Long totalTokens;
        private Double costUsd;
        private Double durationMs;
        private String status;
        private String runId;
        private Long startTimeMs;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getSpanId() { return spanId; }
        public void setSpanId(String spanId) { this.spanId = spanId; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getToolName() { return toolName; }
        public void setToolName(String toolName) { this.toolName = toolName; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public Long getInputTokens() { return inputTokens; }
        public void setInputTokens(Long inputTokens) { this.inputTokens = inputTokens; }
        public Long getOutputTokens() { return outputTokens; }
        public void setOutputTokens(Long outputTokens) { this.outputTokens = outputTokens; }
        public Long getCacheReadTokens() { return cacheReadTokens; }
        public void setCacheReadTokens(Long cacheReadTokens) { this.cacheReadTokens = cacheReadTokens; }
        public Long getReasoningTokens() { return reasoningTokens; }
        public void setReasoningTokens(Long reasoningTokens) { this.reasoningTokens = reasoningTokens; }
        public Long getTotalTokens() { return totalTokens; }
        public void setTotalTokens(Long totalTokens) { this.totalTokens = totalTokens; }
        public Double getCostUsd() { return costUsd; }
        public void setCostUsd(Double costUsd) { this.costUsd = costUsd; }
        public Double getDurationMs() { return durationMs; }
        public void setDurationMs(Double durationMs) { this.durationMs = durationMs; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getRunId() { return runId; }
        public void setRunId(String runId) { this.runId = runId; }
        public Long getStartTimeMs() { return startTimeMs; }
        public void setStartTimeMs(Long startTimeMs) { this.startTimeMs = startTimeMs; }
    }

    @TableName("obs_evaluation")
    public static class ObsEvaluationRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String recordId;
        private String traceId;
        private String spanId;
        private String runId;
        private String responseId;
        private String name;
        private Double scoreValue;
        private String scoreLabel;
        private Integer passed;
        private String explanation;
        private String evaluatorType;
        private String experimentId;
        private Long createdAtMs;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getRecordId() { return recordId; }
        public void setRecordId(String recordId) { this.recordId = recordId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getSpanId() { return spanId; }
        public void setSpanId(String spanId) { this.spanId = spanId; }
        public String getRunId() { return runId; }
        public void setRunId(String runId) { this.runId = runId; }
        public String getResponseId() { return responseId; }
        public void setResponseId(String responseId) { this.responseId = responseId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public Double getScoreValue() { return scoreValue; }
        public void setScoreValue(Double scoreValue) { this.scoreValue = scoreValue; }
        public String getScoreLabel() { return scoreLabel; }
        public void setScoreLabel(String scoreLabel) { this.scoreLabel = scoreLabel; }
        public Integer getPassed() { return passed; }
        public void setPassed(Integer passed) { this.passed = passed; }
        public String getExplanation() { return explanation; }
        public void setExplanation(String explanation) { this.explanation = explanation; }
        public String getEvaluatorType() { return evaluatorType; }
        public void setEvaluatorType(String evaluatorType) { this.evaluatorType = evaluatorType; }
        public String getExperimentId() { return experimentId; }
        public void setExperimentId(String experimentId) { this.experimentId = experimentId; }
        public Long getCreatedAtMs() { return createdAtMs; }
        public void setCreatedAtMs(Long createdAtMs) { this.createdAtMs = createdAtMs; }
    }

    @TableName("obs_anomaly")
    public static class ObsAnomalyRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String recordId;
        private String traceId;
        private String spanId;
        private String kind;
        private String severity;
        private String title;
        private String description;
        private Long detectedAtMs;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getRecordId() { return recordId; }
        public void setRecordId(String recordId) { this.recordId = recordId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getSpanId() { return spanId; }
        public void setSpanId(String spanId) { this.spanId = spanId; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title; }
        public String getDescription() { return description; }
        public void setDescription(String description) { this.description = description; }
        public Long getDetectedAtMs() { return detectedAtMs; }
        public void setDetectedAtMs(Long detectedAtMs) { this.detectedAtMs = detectedAtMs; }
    }

    @TableName(DetailSharding.LOGICAL_DETAIL_TABLE)
    public static class ObsDetailRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String rowKind;
        private String traceId;
        private String recordKey;
        private String spanId;
        private String parentSpanId;
        private String name;
        private String kind;
        private String operationName;
        private String serviceName;
        private String provider;
        private String model;
        private String agentId;
        private String agentName;
        private String sessionId;
        private String runId;
        private String toolName;
        private String status;
        private String statusMessage;
        private Long startTimeMs;
        private Long endTimeMs;
        private Double durationMs;
        private Long inputTokens;
        private Long outputTokens;
        private Long cacheReadTokens;
        private Long cacheCreationTokens;
        private Long reasoningTokens;
        private Long totalTokens;
        private Double costUsd;
        private String inputPreview;
        private String outputPreview;
        private String reasoningPreview;
        private Integer redactedFields;
        private String sourceStandard;
        private Long timestampMs;
        private String severity;
        private String body;
        private String eventName;
        private String unit;
        @TableField("`value`")
        private Double value;
        private Long ownerId;
        private Long parentId;
        private Integer ordinalNo;
        private String fieldName;
        private String fieldType;
        private String fieldValue;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getRowKind() { return rowKind; }
        public void setRowKind(String rowKind) { this.rowKind = rowKind; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getRecordKey() { return recordKey; }
        public void setRecordKey(String recordKey) { this.recordKey = recordKey; }
        public String getSpanId() { return spanId; }
        public void setSpanId(String spanId) { this.spanId = spanId; }
        public String getParentSpanId() { return parentSpanId; }
        public void setParentSpanId(String parentSpanId) { this.parentSpanId = parentSpanId; }
        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getOperationName() { return operationName; }
        public void setOperationName(String operationName) { this.operationName = operationName; }
        public String getServiceName() { return serviceName; }
        public void setServiceName(String serviceName) { this.serviceName = serviceName; }
        public String getProvider() { return provider; }
        public void setProvider(String provider) { this.provider = provider; }
        public String getModel() { return model; }
        public void setModel(String model) { this.model = model; }
        public String getAgentId() { return agentId; }
        public void setAgentId(String agentId) { this.agentId = agentId; }
        public String getAgentName() { return agentName; }
        public void setAgentName(String agentName) { this.agentName = agentName; }
        public String getSessionId() { return sessionId; }
        public void setSessionId(String sessionId) { this.sessionId = sessionId; }
        public String getRunId() { return runId; }
        public void setRunId(String runId) { this.runId = runId; }
        public String getToolName() { return toolName; }
        public void setToolName(String toolName) { this.toolName = toolName; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public String getStatusMessage() { return statusMessage; }
        public void setStatusMessage(String statusMessage) { this.statusMessage = statusMessage; }
        public Long getStartTimeMs() { return startTimeMs; }
        public void setStartTimeMs(Long startTimeMs) { this.startTimeMs = startTimeMs; }
        public Long getEndTimeMs() { return endTimeMs; }
        public void setEndTimeMs(Long endTimeMs) { this.endTimeMs = endTimeMs; }
        public Double getDurationMs() { return durationMs; }
        public void setDurationMs(Double durationMs) { this.durationMs = durationMs; }
        public Long getInputTokens() { return inputTokens; }
        public void setInputTokens(Long inputTokens) { this.inputTokens = inputTokens; }
        public Long getOutputTokens() { return outputTokens; }
        public void setOutputTokens(Long outputTokens) { this.outputTokens = outputTokens; }
        public Long getCacheReadTokens() { return cacheReadTokens; }
        public void setCacheReadTokens(Long cacheReadTokens) { this.cacheReadTokens = cacheReadTokens; }
        public Long getCacheCreationTokens() { return cacheCreationTokens; }
        public void setCacheCreationTokens(Long cacheCreationTokens) { this.cacheCreationTokens = cacheCreationTokens; }
        public Long getReasoningTokens() { return reasoningTokens; }
        public void setReasoningTokens(Long reasoningTokens) { this.reasoningTokens = reasoningTokens; }
        public Long getTotalTokens() { return totalTokens; }
        public void setTotalTokens(Long totalTokens) { this.totalTokens = totalTokens; }
        public Double getCostUsd() { return costUsd; }
        public void setCostUsd(Double costUsd) { this.costUsd = costUsd; }
        public String getInputPreview() { return inputPreview; }
        public void setInputPreview(String inputPreview) { this.inputPreview = inputPreview; }
        public String getOutputPreview() { return outputPreview; }
        public void setOutputPreview(String outputPreview) { this.outputPreview = outputPreview; }
        public String getReasoningPreview() { return reasoningPreview; }
        public void setReasoningPreview(String reasoningPreview) { this.reasoningPreview = reasoningPreview; }
        public Integer getRedactedFields() { return redactedFields; }
        public void setRedactedFields(Integer redactedFields) { this.redactedFields = redactedFields; }
        public String getSourceStandard() { return sourceStandard; }
        public void setSourceStandard(String sourceStandard) { this.sourceStandard = sourceStandard; }
        public Long getTimestampMs() { return timestampMs; }
        public void setTimestampMs(Long timestampMs) { this.timestampMs = timestampMs; }
        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }
        public String getBody() { return body; }
        public void setBody(String body) { this.body = body; }
        public String getEventName() { return eventName; }
        public void setEventName(String eventName) { this.eventName = eventName; }
        public String getUnit() { return unit; }
        public void setUnit(String unit) { this.unit = unit; }
        public Double getValue() { return value; }
        public void setValue(Double value) { this.value = value; }
        public Long getOwnerId() { return ownerId; }
        public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }
        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
        public Integer getOrdinalNo() { return ordinalNo; }
        public void setOrdinalNo(Integer ordinalNo) { this.ordinalNo = ordinalNo; }
        public String getFieldName() { return fieldName; }
        public void setFieldName(String fieldName) { this.fieldName = fieldName; }
        public String getFieldType() { return fieldType; }
        public void setFieldType(String fieldType) { this.fieldType = fieldType; }
        public String getFieldValue() { return fieldValue; }
        public void setFieldValue(String fieldValue) { this.fieldValue = fieldValue; }
    }

    @TableName("obs_alert_rule")
    public static class ObsAlertRuleRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String kind;
        private Integer version;
        private Integer isEnabled;
        private String minSeverity;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public Integer getVersion() { return version; }
        public void setVersion(Integer version) { this.version = version; }
        public Integer getIsEnabled() { return isEnabled; }
        public void setIsEnabled(Integer isEnabled) { this.isEnabled = isEnabled; }
        public String getMinSeverity() { return minSeverity; }
        public void setMinSeverity(String minSeverity) { this.minSeverity = minSeverity; }
    }

    @TableName("obs_alert")
    public static class ObsAlertRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private Long ruleId;
        private Integer ruleVersion;
        private String anomalyId;
        private String traceId;
        private String kind;
        private String severity;
        private Long detectedAtMs;
        private String status;
        private Integer version;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public Long getRuleId() { return ruleId; }
        public void setRuleId(Long ruleId) { this.ruleId = ruleId; }
        public Integer getRuleVersion() { return ruleVersion; }
        public void setRuleVersion(Integer ruleVersion) { this.ruleVersion = ruleVersion; }
        public String getAnomalyId() { return anomalyId; }
        public void setAnomalyId(String anomalyId) { this.anomalyId = anomalyId; }
        public String getTraceId() { return traceId; }
        public void setTraceId(String traceId) { this.traceId = traceId; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }
        public Long getDetectedAtMs() { return detectedAtMs; }
        public void setDetectedAtMs(Long detectedAtMs) { this.detectedAtMs = detectedAtMs; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public Integer getVersion() { return version; }
        public void setVersion(Integer version) { this.version = version; }
    }

    @TableName("obs_alert_notification")
    public static class ObsAlertNotificationRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private Long alertId;
        private String channel;
        private Long occurredAtMs;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public Long getAlertId() { return alertId; }
        public void setAlertId(Long alertId) { this.alertId = alertId; }
        public String getChannel() { return channel; }
        public void setChannel(String channel) { this.channel = channel; }
        public Long getOccurredAtMs() { return occurredAtMs; }
        public void setOccurredAtMs(Long occurredAtMs) { this.occurredAtMs = occurredAtMs; }
    }

    @TableName("obs_alert_audit")
    public static class ObsAlertAuditRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        private String tenantId;
        private String workspaceId;
        private String entityType;
        private Long targetId;
        private Integer version;
        private String actorId;
        private String action;
        private String kind;
        private String minSeverity;
        private Integer isEnabled;
        private String status;
        private Long occurredAtMs;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getEntityType() { return entityType; }
        public void setEntityType(String entityType) { this.entityType = entityType; }
        public Long getTargetId() { return targetId; }
        public void setTargetId(Long targetId) { this.targetId = targetId; }
        public Integer getVersion() { return version; }
        public void setVersion(Integer version) { this.version = version; }
        public String getActorId() { return actorId; }
        public void setActorId(String actorId) { this.actorId = actorId; }
        public String getAction() { return action; }
        public void setAction(String action) { this.action = action; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getMinSeverity() { return minSeverity; }
        public void setMinSeverity(String minSeverity) { this.minSeverity = minSeverity; }
        public Integer getIsEnabled() { return isEnabled; }
        public void setIsEnabled(Integer isEnabled) { this.isEnabled = isEnabled; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
        public Long getOccurredAtMs() { return occurredAtMs; }
        public void setOccurredAtMs(Long occurredAtMs) { this.occurredAtMs = occurredAtMs; }
    }
}
