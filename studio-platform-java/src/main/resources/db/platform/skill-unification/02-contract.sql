-- 旧列已可空，所有写入进程均已重新探测为 CURRENT。确认备份后单独执行。
ALTER TABLE studio_skill_detail
    DROP INDEX idx_skill_type_publish_state,
    DROP COLUMN execution_mode,
    DROP COLUMN skill_type;
