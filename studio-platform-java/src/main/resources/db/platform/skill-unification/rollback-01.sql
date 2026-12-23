-- 仅当严格模式已启用、没有空值且已冻结写入时恢复原约束。否则保留可空列。
ALTER TABLE studio_skill_detail
    MODIFY COLUMN skill_type VARCHAR(24) NOT NULL COMMENT '指令或脚本类型';
