-- Step 2 for all existing model gateway tables after rps is present. Keep counters and revision intact.
ALTER TABLE studio_model_gateway
  MODIFY COLUMN rpm INT UNSIGNED NOT NULL DEFAULT 1000 COMMENT '自然分钟请求上限，1 至 1000',
  MODIFY COLUMN rps INT UNSIGNED NOT NULL DEFAULT 100 COMMENT '自然秒请求上限，1 至 100',
  MODIFY COLUMN max_concurrency INT UNSIGNED NOT NULL DEFAULT 50 COMMENT '最大并发请求数，1 至 100';

UPDATE studio_model_gateway
   SET rps = CASE WHEN rps BETWEEN 1 AND 100 THEN rps ELSE 100 END,
       rpm = CASE WHEN rpm BETWEEN 1 AND 1000 THEN rpm ELSE 1000 END,
       max_concurrency = CASE
           WHEN max_concurrency = 0 OR (revision = 0 AND max_concurrency = 64) THEN 50
           WHEN max_concurrency > 100 THEN 100
           ELSE max_concurrency END
 WHERE id = 1326339588096000101
   AND (rps NOT BETWEEN 1 AND 100 OR rpm NOT BETWEEN 1 AND 1000 OR max_concurrency NOT BETWEEN 1 AND 100
        OR (revision = 0 AND max_concurrency = 64));
