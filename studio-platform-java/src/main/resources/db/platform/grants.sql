INSERT INTO studio_iam_permission (id,permission_code,permission_type,target_key) VALUES
 (1326339588096000101,'platform.roles.review','api','GET /iam/roles/platform/review'),
 (1326339588096000102,'tenant.roles.review','api','GET /iam/roles/tenant/review'),
 (1326339588096000103,'space.roles.review','api','GET /iam/roles/space/review'),
 (1326339588096000104,'space.agent.summary.read','api','GET /agent-applications/{id}/versions?view=summary'),
 (1326339588096000105,'space.skill.summary.read','api','GET /skill-workspaces/{id}/versions?view=summary'),
 (1326339588096000106,'space.mcp.summary.read','api','GET /studio/mcp-workspaces/{id}/versions?view=summary'),
 (1326339588096000107,'space.experience.summary.read','api','GET /studio/experiences/{id}?view=summary'),
 (1326339588096000108,'agent.summary.read','resource','agent.summary.read'),
 (1326339588096000109,'skill.summary.read','resource','skill.summary.read'),
 (1326339588096000110,'mcp.summary.read','resource','mcp.summary.read'),
 (1326339588096000111,'experience.summary.read','resource','experience.summary.read');
