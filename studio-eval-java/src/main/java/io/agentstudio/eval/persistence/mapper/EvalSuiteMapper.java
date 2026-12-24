package io.agentstudio.eval.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.agentstudio.eval.persistence.entity.EvalSuiteEntity;
import org.apache.ibatis.annotations.Select;

public interface EvalSuiteMapper extends BaseMapper<EvalSuiteEntity> {
    @Select("SELECT 1 FROM studio_eval_suite WHERE 1 = 0")
    Integer ping();
}
