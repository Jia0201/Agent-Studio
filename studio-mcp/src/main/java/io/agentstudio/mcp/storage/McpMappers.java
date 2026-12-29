package io.agentstudio.mcp.storage;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import io.agentstudio.mcp.storage.McpEntities.McpBindingRow;
import io.agentstudio.mcp.storage.McpEntities.McpCutoverRow;
import io.agentstudio.mcp.storage.McpEntities.McpReceiptRow;
import io.agentstudio.mcp.storage.McpEntities.McpValueRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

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

    interface RateLimitMapper {
        // Older tables may predate the CHECK constraints. Never reset a corrupt window on rollover.
        String VALID_ROW = "id = 1 AND revision >= 0 AND requests_per_second BETWEEN 0 AND "
                + GatewayRateLimit.MAX_RATE + " AND window_second >= 0 AND used_count BETWEEN 0 AND "
                + GatewayRateLimit.MAX_RATE;

        @Select("SELECT revision, requests_per_second FROM mcp_rate_limit WHERE " + VALID_ROW)
        GatewayRateLimit.Policy current();

        @Update("UPDATE mcp_rate_limit SET revision = #{next}, requests_per_second = #{rate} "
                + "WHERE " + VALID_ROW + " AND revision = #{expected}")
        int configure(@Param("expected") int expected, @Param("next") int next, @Param("rate") int rate);

        // One conditional row update serializes admissions across gateway instances. Use the
        // database clock. Assign used_count first so it is compared against the previous window.
        @Update("""
                UPDATE mcp_rate_limit
                   SET used_count = CASE WHEN window_second = UNIX_TIMESTAMP() THEN used_count + 1 ELSE 1 END,
                       window_second = UNIX_TIMESTAMP()
                 WHERE requests_per_second > 0 AND
                       (window_second < UNIX_TIMESTAMP() OR
                       (window_second = UNIX_TIMESTAMP() AND used_count < requests_per_second)) AND
                """ + VALID_ROW)
        int admit();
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
