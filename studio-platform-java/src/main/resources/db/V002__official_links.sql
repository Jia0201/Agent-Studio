CREATE TABLE studio_v2_session_link (
 tenant_id VARCHAR(64) NOT NULL,
 workspace_id VARCHAR(64) NOT NULL,
 user_id VARCHAR(64) NOT NULL,
 session_id VARCHAR(64) NOT NULL,
 official_session_id VARCHAR(128),
 official_agent_id VARCHAR(128),
 official_chat_id VARCHAR(128),
 official_runtime_session_id VARCHAR(128),
 agent_id VARCHAR(64) NOT NULL,
 configuration_revision BIGINT NOT NULL,
 engine VARCHAR(64) NOT NULL,
 created_at VARCHAR(40) NOT NULL,
 PRIMARY KEY (tenant_id,workspace_id,session_id),
 FOREIGN KEY (tenant_id,workspace_id,agent_id,configuration_revision) REFERENCES studio_v2_agent_revision(tenant_id,workspace_id,agent_id,revision)
);
CREATE TABLE studio_v2_delivery (
 tenant_id VARCHAR(64) NOT NULL,
 workspace_id VARCHAR(64) NOT NULL,
 user_id VARCHAR(64) NOT NULL,
 session_id VARCHAR(64) NOT NULL,
 request_key VARCHAR(64) NOT NULL,
 request_sha256 VARCHAR(64) NOT NULL,
 delivery_status VARCHAR(24) NOT NULL,
 receipt_json MEDIUMTEXT,
 PRIMARY KEY (tenant_id,workspace_id,user_id,session_id,request_key),
 FOREIGN KEY (tenant_id,workspace_id,session_id) REFERENCES studio_v2_session_link(tenant_id,workspace_id,session_id)
);
