package io.agentstudio.mcp.storage;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.agentstudio.mcp.storage.McpEntities.McpBindingRow;
import io.agentstudio.mcp.storage.McpEntities.McpCutoverRow;
import io.agentstudio.mcp.storage.McpEntities.McpReceiptRow;
import io.agentstudio.mcp.storage.McpEntities.McpValueRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/** MyBatis-Plus mappers for MCP gateway persistence tables. */
final class McpMappers {
    private McpMappers() {}

    interface McpCutoverMapper extends BaseMapper<McpCutoverRow> {
        @Select("SELECT source_sha256, binding_count, receipt_count, "
                + "(SELECT COUNT(*) FROM mcp_binding) AS actual_bindings, "
                + "(SELECT COUNT(*) FROM mcp_receipt) AS actual_receipts "
                + "FROM mcp_cutover WHERE schema_version = 1")
        Map<String, Object> cutoverSummary();
    }

    interface McpBindingMapper extends BaseMapper<McpBindingRow> {}

    interface McpReceiptMapper extends BaseMapper<McpReceiptRow> {}

    interface McpValueMapper extends BaseMapper<McpValueRow> {
        @Select("SELECT COALESCE(MAX(position_no), -1) + 1 FROM mcp_value "
                + "WHERE owner_kind = #{ownerKind} AND owner_id = #{ownerId} AND parent_id = #{parentId}")
        int nextPosition(
                @Param("ownerKind") String ownerKind,
                @Param("ownerId") long ownerId,
                @Param("parentId") long parentId);

        @Insert("""
                <script>
                INSERT INTO mcp_value
                  (id, owner_kind, owner_id, parent_id, position_no, field_name, field_type, field_value) VALUES
                <foreach collection="rows" item="row" separator=",">
                  (#{row.id}, #{row.ownerKind}, #{row.ownerId}, #{row.parentId},
                   #{row.positionNo}, #{row.fieldName}, #{row.fieldType}, #{row.fieldValue})
                </foreach>
                </script>
                """)
        int insertBatch(@Param("rows") List<McpValueRow> rows);
    }
}
