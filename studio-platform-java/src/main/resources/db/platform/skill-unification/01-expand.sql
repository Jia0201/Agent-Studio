-- 已确认旧列存在且为 NOT NULL。执行前检查目标库、停写和备份。
ALTER TABLE studio_skill_detail
    MODIFY COLUMN skill_type VARCHAR(24) NULL DEFAULT NULL COMMENT '仅保留旧版本分类投影';
