-- Step 1 only for an existing studio_model_gateway without rps. Then apply upgrade-model-gateway-limits.sql.
ALTER TABLE studio_model_gateway
  ADD COLUMN rps INT UNSIGNED NOT NULL DEFAULT 100 COMMENT '自然秒请求上限，1 至 100',
  ALGORITHM=INSTANT;
