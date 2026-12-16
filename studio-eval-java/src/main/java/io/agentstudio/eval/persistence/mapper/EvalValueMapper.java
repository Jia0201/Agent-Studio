package io.agentstudio.eval.persistence.mapper;

import io.agentstudio.eval.persistence.EvalScope;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/** Only scoped, append-only access. There is no unscoped lookup by a node's snowflake ID. */
public interface EvalValueMapper {
    record Row(
            long id,
            long rootId,
            long parentId,
            int positionNo,
            String fieldName,
            String valueType,
            int childCount,
            Long integerValue,
            String textValue,
            Long previousRootId) {}

    @Insert(
            """
            <script>
              INSERT INTO studio_eval_value_node
                (id,tenant_id,space_id,root_id,parent_id,position_no,field_name,
                 value_type,child_count,integer_value,text_value,previous_root_id) VALUES
              <foreach collection="rows" item="row" separator=",">
                (#{row.id},#{scope.tenantId},#{scope.spaceId},#{row.rootId},#{row.parentId},
                 #{row.positionNo},#{row.fieldName},#{row.valueType},#{row.childCount},
                 #{row.integerValue},#{row.textValue},#{row.previousRootId})
              </foreach>
            </script>
            """)
    int append(@Param("scope") EvalScope scope, @Param("rows") List<Row> rows);

    @Select(
            """
            <script>
               SELECT id,root_id,parent_id,position_no,field_name,value_type,
                      child_count,integer_value,text_value,previous_root_id
                 FROM studio_eval_value_node
                WHERE tenant_id=#{scope.tenantId} AND space_id=#{scope.spaceId}
                  AND root_id IN
                  <foreach collection="roots" item="root" open="(" separator="," close=")">#{root}</foreach>
                ORDER BY root_id,position_no
            </script>
            """)
    List<Row> find(@Param("scope") EvalScope scope, @Param("roots") List<Long> roots);
}
