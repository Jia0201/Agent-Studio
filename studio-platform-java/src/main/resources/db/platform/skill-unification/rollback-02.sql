-- 仅在已执行 02 且需要恢复旧列时执行。历史值由受控备份另行还原。
ALTER TABLE studio_skill_detail
    ADD COLUMN skill_type VARCHAR(24) NULL DEFAULT NULL COMMENT '仅保留旧版本分类投影' AFTER summary_text,
    ADD COLUMN execution_mode VARCHAR(32) NULL COMMENT '仅保留旧版执行方式投影' AFTER policy_version_id,
    ADD INDEX idx_skill_type_publish_state (skill_type,publish_state);
