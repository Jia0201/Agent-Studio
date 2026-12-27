-- Existing platform schemas only. Check column existence before applying the ALTER.
ALTER TABLE studio_res_item
  ADD COLUMN api_key_requests_per_second INT UNSIGNED NULL COMMENT 'API Key 每秒请求上限，非密钥资源为空',
  ALGORITHM=INSTANT;

UPDATE studio_res_item SET api_key_requests_per_second=30
 WHERE item_kind='api-key' AND api_key_requests_per_second IS NULL;

CREATE OR REPLACE ALGORITHM=MERGE SQL SECURITY INVOKER VIEW studio_res_item_view AS
  SELECT id AS studio_row_id, resource_id AS id, tenant_id AS tenant_id, space_id AS space_id, owner_id AS owner_id, item_kind AS kind, revision AS revision, is_deleted AS deleted, created_at AS created_at, api_key_requests_per_second AS api_key_requests_per_second
  FROM studio_res_item;
