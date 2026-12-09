CREATE PROCEDURE studio_v2_login_finish_v1(
    IN account_id VARCHAR(64), IN verified_hash VARCHAR(512), IN new_token CHAR(64),
    IN old_token CHAR(64), IN now_ms BIGINT
)
SQL SECURITY INVOKER
finish: BEGIN
    DECLARE current_hash VARCHAR(512);
    DECLARE is_disabled, is_admin BOOLEAN;
    DECLARE selected_space, selected_tenant VARCHAR(64);
    DECLARE space_role, tenant_role VARCHAR(16);
    DECLARE space_name VARCHAR(80);
    DECLARE account_phone VARCHAR(24);
    DECLARE account_name VARCHAR(120);
    DECLARE EXIT HANDLER FOR SQLEXCEPTION BEGIN ROLLBACK; RESIGNAL; END;
    START TRANSACTION;
    SELECT password_hash,disabled,platform_admin,phone,display_name
      INTO current_hash,is_disabled,is_admin,account_phone,account_name
      FROM studio_v2_user WHERE id=account_id FOR UPDATE;
    IF current_hash IS NULL OR is_disabled OR BINARY current_hash<>BINARY verified_hash THEN
        ROLLBACK;
        SELECT 'LOGIN_FAILED' AS outcome;
        LEAVE finish;
    END IF;
    SELECT s.id,t.id,sm.role,tm.role,s.name
      INTO selected_space,selected_tenant,space_role,tenant_role,space_name
      FROM studio_v2_space_member sm
      JOIN studio_v2_space s ON s.id=sm.space_id AND s.enabled
      JOIN studio_v2_tenant t ON t.id=s.tenant_id AND t.enabled
      JOIN studio_v2_tenant_member tm ON tm.tenant_id=t.id AND tm.user_id=sm.user_id AND tm.enabled
     WHERE sm.user_id=account_id AND sm.enabled
     ORDER BY s.is_default DESC,s.created_at,s.id LIMIT 1 FOR SHARE;
    IF selected_space IS NULL THEN
        ROLLBACK;
        SELECT 'NO_WORKSPACE_ACCESS' AS outcome;
        LEAVE finish;
    END IF;
    IF old_token IS NOT NULL THEN
        UPDATE studio_v2_login_session SET revoked=TRUE WHERE token_hash=old_token;
    END IF;
    INSERT INTO studio_v2_login_session (token_hash,user_id,space_id,expires_at,last_seen,revoked)
        VALUES (new_token,account_id,selected_space,now_ms+86400000,now_ms,FALSE);
    COMMIT;
    SELECT 'OK' AS outcome, account_id AS user_id, account_phone AS phone, account_name AS display_name,
           is_admin AS platform_admin, selected_space AS space_id, selected_tenant AS tenant_id,
           space_role AS space_role, tenant_role AS tenant_role, space_name AS space_name;
END
