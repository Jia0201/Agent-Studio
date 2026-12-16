SELECT 'tenant_space' FROM studio_org_space_view s LEFT JOIN studio_org_tenant_view t ON s.tenant_id=t.id WHERE t.id IS NULL LIMIT 1;
SELECT 'tenant_member' FROM studio_org_tenant_member_view m LEFT JOIN studio_iam_user_view u ON u.id=m.user_id LEFT JOIN studio_org_tenant_view t ON t.id=m.tenant_id WHERE u.id IS NULL OR t.id IS NULL LIMIT 1;
SELECT 'space_member' FROM studio_org_space_member_view m LEFT JOIN studio_org_space_view s ON s.id=m.space_id LEFT JOIN studio_org_tenant_member_view t ON t.tenant_id=s.tenant_id AND t.user_id=m.user_id WHERE t.user_id IS NULL LIMIT 1;
SELECT 'session' FROM studio_auth_session_view l LEFT JOIN studio_iam_user_view u ON u.id=l.user_id LEFT JOIN studio_org_space_view s ON s.id=l.space_id WHERE u.id IS NULL OR s.id IS NULL LIMIT 1;
SELECT 'resource_head' FROM studio_res_item_view r LEFT JOIN studio_res_version_view v ON v.resource_id=r.id AND v.revision=r.revision WHERE v.id IS NULL LIMIT 1;
SELECT 'resource_change' FROM studio_res_version_view v LEFT JOIN studio_res_change c ON c.version_id=v.id WHERE c.id IS NULL LIMIT 1;
SELECT 'agent_head' FROM studio_agent_app_view a LEFT JOIN studio_agent_config_view v ON a.tenant_id=v.tenant_id AND a.workspace_id=v.workspace_id AND a.agent_id=v.agent_id AND a.current_revision=v.revision WHERE v.agent_id IS NULL LIMIT 1;
SELECT 'agent_config' FROM studio_agent_config_view v LEFT JOIN studio_agent_app_view a ON a.tenant_id=v.tenant_id AND a.workspace_id=v.workspace_id AND a.agent_id=v.agent_id WHERE a.agent_id IS NULL LIMIT 1;
SELECT 'agent_session' FROM studio_agent_session_view s LEFT JOIN studio_agent_config_view v ON v.agent_id=s.agent_id AND v.tenant_id=s.tenant_id AND v.workspace_id=s.workspace_id AND v.revision=s.configuration_revision WHERE v.agent_id IS NULL LIMIT 1;
SELECT 'delivery' FROM studio_agent_delivery_view d LEFT JOIN studio_agent_session_view s ON s.tenant_id=d.tenant_id AND s.workspace_id=d.workspace_id AND s.session_id=d.session_id AND d.user_id=s.user_id WHERE s.session_id IS NULL LIMIT 1;
SELECT 'publication' FROM studio_agent_release_view p LEFT JOIN studio_agent_config_view v ON v.tenant_id=p.tenant_id AND v.workspace_id=p.space_id AND v.agent_id=p.agent_id AND v.revision=p.configuration_revision AND v.content_sha256=p.configuration_hash AND p.user_id=v.created_by WHERE v.agent_id IS NULL LIMIT 1;
SELECT 'deployment' FROM studio_agent_deployment_view d LEFT JOIN studio_agent_release_view p ON p.id=d.release_id AND p.agent_id=d.agent_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND p.user_id=d.user_id WHERE p.id IS NULL LIMIT 1;
SELECT 'previous_release' FROM studio_agent_deployment_view d LEFT JOIN studio_agent_release_view p ON p.id=d.previous_release_id AND p.agent_id=d.agent_id AND p.tenant_id=d.tenant_id AND p.space_id=d.space_id AND p.user_id=d.user_id WHERE d.previous_release_id IS NOT NULL AND p.id IS NULL LIMIT 1;
SELECT 'model_request' FROM studio_model_turn_run t LEFT JOIN studio_model_run_view r ON r.id=t.run_id AND r.tenant_id=t.tenant_id AND r.space_id=t.space_id AND r.user_id=t.user_id WHERE r.id IS NULL LIMIT 1;

SELECT 'model_conversation' FROM studio_model_run_view r LEFT JOIN studio_model_conversation_view c ON c.id=r.conversation_id AND c.user_id=r.user_id AND c.tenant_id=r.tenant_id AND c.space_id=r.space_id WHERE r.conversation_id IS NOT NULL AND c.id IS NULL LIMIT 1;
SELECT 'resource_space' FROM studio_res_item_view r LEFT JOIN studio_org_space_view s ON s.id=r.space_id AND s.tenant_id=r.tenant_id WHERE s.id IS NULL LIMIT 1;
SELECT 'model_attempt_current' FROM studio_model_run_view r LEFT JOIN studio_model_attempt a ON a.run_id=r.id AND a.attempt_id=r.attempt_id WHERE a.id IS NULL LIMIT 1;
SELECT 'model_binding' FROM studio_model_run_view r LEFT JOIN studio_model_binding b ON b.run_id=r.id AND b.tenant_id=r.tenant_id AND b.space_id=r.space_id AND b.user_id=r.user_id WHERE b.id IS NULL LIMIT 1;

SELECT 'agent_strategy' FROM studio_agent_strategy s
LEFT JOIN studio_agent_config c ON s.tenant_id=c.tenant_id AND s.space_id=c.space_id AND s.agent_id=c.agent_id AND s.revision=c.revision
LEFT JOIN studio_agent_member m ON s.tenant_id=m.tenant_id AND s.space_id=m.space_id AND s.agent_id=m.agent_id AND s.revision=m.revision AND m.member_key=c.entry_member_key
WHERE c.id IS NULL OR m.id IS NULL OR m.is_entry<>1 LIMIT 1;
SELECT 'missing_agent_strategy' FROM studio_agent_config c
JOIN studio_value_node n ON n.parent_id=c.definition_root_id AND n.field_name='execution'
LEFT JOIN studio_agent_strategy s ON s.tenant_id=c.tenant_id AND s.space_id=c.space_id AND s.agent_id=c.agent_id AND s.revision=c.revision
WHERE s.id IS NULL LIMIT 1;
