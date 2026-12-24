package io.agentstudio.mcp.storage;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/** MyBatis-Plus entities for dedicated MCP gateway tables (mcp_cutover, mcp_binding, mcp_receipt, mcp_value). */
final class McpEntities {
    private McpEntities() {}

    @TableName("mcp_cutover")
    static final class McpCutoverRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        @TableField("schema_version")
        private Integer schemaVersion;
        @TableField("source_sha256")
        private String sourceSha256;
        @TableField("binding_count")
        private Long bindingCount;
        @TableField("receipt_count")
        private Long receiptCount;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public Integer getSchemaVersion() { return schemaVersion; }
        public void setSchemaVersion(Integer schemaVersion) { this.schemaVersion = schemaVersion; }
        public String getSourceSha256() { return sourceSha256; }
        public void setSourceSha256(String sourceSha256) { this.sourceSha256 = sourceSha256; }
        public Long getBindingCount() { return bindingCount; }
        public void setBindingCount(Long bindingCount) { this.bindingCount = bindingCount; }
        public Long getReceiptCount() { return receiptCount; }
        public void setReceiptCount(Long receiptCount) { this.receiptCount = receiptCount; }
    }

    @TableName("mcp_binding")
    static final class McpBindingRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        @TableField("binding_kind")
        private String bindingKind;
        @TableField("binding_key")
        private String bindingKey;
        @TableField("tenant_id")
        private String tenantId;
        @TableField("workspace_id")
        private String workspaceId;
        @TableField("subject_id")
        private String subjectId;
        @TableField("resource_id")
        private String resourceId;
        private String revision;
        private String endpoint;
        @TableField("catalog_hash")
        private String catalogHash;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getBindingKind() { return bindingKind; }
        public void setBindingKind(String bindingKind) { this.bindingKind = bindingKind; }
        public String getBindingKey() { return bindingKey; }
        public void setBindingKey(String bindingKey) { this.bindingKey = bindingKey; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getSubjectId() { return subjectId; }
        public void setSubjectId(String subjectId) { this.subjectId = subjectId; }
        public String getResourceId() { return resourceId; }
        public void setResourceId(String resourceId) { this.resourceId = resourceId; }
        public String getRevision() { return revision; }
        public void setRevision(String revision) { this.revision = revision; }
        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String endpoint) { this.endpoint = endpoint; }
        public String getCatalogHash() { return catalogHash; }
        public void setCatalogHash(String catalogHash) { this.catalogHash = catalogHash; }
    }

    @TableName("mcp_receipt")
    static final class McpReceiptRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        @TableField("journal_key")
        private String journalKey;
        @TableField("operation_key")
        private String operationKey;
        @TableField("tenant_id")
        private String tenantId;
        @TableField("workspace_id")
        private String workspaceId;
        @TableField("subject_id")
        private String subjectId;
        private String fingerprint;
        @TableField("operation_state")
        private String operationState;
        @TableField("started_at")
        private String startedAt;
        @TableField("completed_at")
        private String completedAt;
        @TableField("operation_id")
        private String operationId;
        @TableField("tool_name")
        private String toolName;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getJournalKey() { return journalKey; }
        public void setJournalKey(String journalKey) { this.journalKey = journalKey; }
        public String getOperationKey() { return operationKey; }
        public void setOperationKey(String operationKey) { this.operationKey = operationKey; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String tenantId) { this.tenantId = tenantId; }
        public String getWorkspaceId() { return workspaceId; }
        public void setWorkspaceId(String workspaceId) { this.workspaceId = workspaceId; }
        public String getSubjectId() { return subjectId; }
        public void setSubjectId(String subjectId) { this.subjectId = subjectId; }
        public String getFingerprint() { return fingerprint; }
        public void setFingerprint(String fingerprint) { this.fingerprint = fingerprint; }
        public String getOperationState() { return operationState; }
        public void setOperationState(String operationState) { this.operationState = operationState; }
        public String getStartedAt() { return startedAt; }
        public void setStartedAt(String startedAt) { this.startedAt = startedAt; }
        public String getCompletedAt() { return completedAt; }
        public void setCompletedAt(String completedAt) { this.completedAt = completedAt; }
        public String getOperationId() { return operationId; }
        public void setOperationId(String operationId) { this.operationId = operationId; }
        public String getToolName() { return toolName; }
        public void setToolName(String toolName) { this.toolName = toolName; }
    }

    @TableName("mcp_value")
    static final class McpValueRow {
        @TableId(type = IdType.INPUT)
        private Long id;
        @TableField("owner_kind")
        private String ownerKind;
        @TableField("owner_id")
        private Long ownerId;
        @TableField("parent_id")
        private Long parentId;
        @TableField("position_no")
        private Integer positionNo;
        @TableField("field_name")
        private String fieldName;
        @TableField("field_type")
        private String fieldType;
        @TableField("field_value")
        private String fieldValue;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getOwnerKind() { return ownerKind; }
        public void setOwnerKind(String ownerKind) { this.ownerKind = ownerKind; }
        public Long getOwnerId() { return ownerId; }
        public void setOwnerId(Long ownerId) { this.ownerId = ownerId; }
        public Long getParentId() { return parentId; }
        public void setParentId(Long parentId) { this.parentId = parentId; }
        public Integer getPositionNo() { return positionNo; }
        public void setPositionNo(Integer positionNo) { this.positionNo = positionNo; }
        public String getFieldName() { return fieldName; }
        public void setFieldName(String fieldName) { this.fieldName = fieldName; }
        public String getFieldType() { return fieldType; }
        public void setFieldType(String fieldType) { this.fieldType = fieldType; }
        public String getFieldValue() { return fieldValue; }
        public void setFieldValue(String fieldValue) { this.fieldValue = fieldValue; }
    }
}
