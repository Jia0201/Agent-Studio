-- 使用同一维护会话已核验的临时表，仅恢复备份中的历史投影。
UPDATE studio_skill_detail AS d
JOIN restore_skill_labels AS b ON b.version_id=d.version_id
SET d.skill_type=b.skill_type, d.execution_mode=b.execution_mode, d.update_time=d.update_time
WHERE d.skill_type IS NULL AND b.skill_type IN ('instruction','script','skill');
