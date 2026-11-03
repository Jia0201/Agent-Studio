CREATE TABLE studio_v2_agent (
 tenant_id VARCHAR(64) NOT NULL,
 workspace_id VARCHAR(64) NOT NULL,
 agent_id VARCHAR(64) NOT NULL,
 current_revision BIGINT NOT NULL,
 created_by VARCHAR(64) NOT NULL,
 PRIMARY KEY (tenant_id, workspace_id, agent_id)
);
CREATE TABLE studio_v2_agent_revision (
 tenant_id VARCHAR(64) NOT NULL,
 workspace_id VARCHAR(64) NOT NULL,
 agent_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 definition_json MEDIUMTEXT NOT NULL,
 content_sha256 VARCHAR(64) NOT NULL,
 created_at VARCHAR(40) NOT NULL,
 created_by VARCHAR(64) NOT NULL,
 PRIMARY KEY (tenant_id, workspace_id, agent_id, revision),
 FOREIGN KEY (tenant_id, workspace_id, agent_id) REFERENCES studio_v2_agent(tenant_id, workspace_id, agent_id)
);
CREATE TABLE studio_v2_request (
 tenant_id VARCHAR(64) NOT NULL,
 workspace_id VARCHAR(64) NOT NULL,
 user_id VARCHAR(64) NOT NULL,
 request_key VARCHAR(64) NOT NULL,
 request_sha256 VARCHAR(64) NOT NULL,
 response_json MEDIUMTEXT NOT NULL,
 PRIMARY KEY (tenant_id, workspace_id, user_id, request_key)
);
