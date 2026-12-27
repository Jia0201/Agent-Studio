package io.agentstudio.observability.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * MyBatis-Plus mappers for all backend observation tables (core, sharded detail, alerts).
 */
public final class ObsMappers {
    private ObsMappers() {}

    public interface ObsTraceKeyMapper extends BaseMapper<ObsEntities.ObsTraceKeyRow> {
        @Select("SELECT 1 FROM obs_trace_key WHERE 1 = 0")
        Integer ping();

        @Insert("INSERT IGNORE INTO obs_trace_key (id, tenant_id, workspace_id, trace_id) "
                + "VALUES (#{id}, #{tenantId}, #{workspaceId}, #{traceId})")
        int insertIgnore(ObsEntities.ObsTraceKeyRow row);
    }

    public interface ObsTraceMapper extends BaseMapper<ObsEntities.ObsTraceRow> {
        @Select("SELECT service_name, COUNT(*) AS calls FROM obs_trace "
                + "WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId} "
                + "GROUP BY service_name ORDER BY service_name")
        List<Map<String, Object>> activeServices(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);

        record AgentGroup(String agentId, String agentName, long calls, long errors, long llms,
                          long tools, long lastSeen, long total) {}

        // All aggregates are computed on the workspace projection, never on span or payload tables.
        String AGENT_GROUPS = """
                FROM (
                    SELECT COALESCE(agent_id, '') AS agent_key, MAX(NULLIF(agent_name, '')) AS display_name,
                           COUNT(*) AS calls, SUM(CASE WHEN status = 'error' THEN 1 ELSE 0 END) AS errors,
                           SUM(llm_call_count) AS llms, SUM(tool_call_count) AS tools, MAX(start_time_ms) AS last_seen
                      FROM obs_trace WHERE tenant_id = #{tenant} AND workspace_id = #{workspace}
                     GROUP BY COALESCE(agent_id, '')
                ) AS scoped_agents
                WHERE #{search} = '' OR LOCATE(#{search}, LOWER(agent_key)) > 0
                      OR LOCATE(#{search}, LOWER(display_name)) > 0
                """;

        @Select("""
                SELECT agent_key, display_name, calls, errors, llms, tools, last_seen, COUNT(*) OVER () AS total
                """ + AGENT_GROUPS + """
                ORDER BY last_seen DESC, agent_key ASC LIMIT #{limit} OFFSET #{offset}
                """)
        List<AgentGroup> agentPage(@Param("tenant") String tenant, @Param("workspace") String workspace,
                @Param("search") String search, @Param("limit") int limit, @Param("offset") int offset);

        @Select("SELECT COUNT(*) " + AGENT_GROUPS)
        long countAgents(@Param("tenant") String tenant, @Param("workspace") String workspace,
                @Param("search") String search);

        @Select("SELECT status, start_time_ms, duration_ms, span_count, llm_call_count, tool_call_count, "
                + "input_tokens, output_tokens, cache_read_tokens, reasoning_tokens, total_tokens, cost_usd "
                + "FROM obs_trace WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId}")
        List<Map<String, Object>> overviewTraceMetrics(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);
    }

    public interface ObsTraceToolMapper extends BaseMapper<ObsEntities.ObsTraceToolRow> {
        @Insert("""
                <script>
                INSERT INTO obs_trace_tool (id, tenant_id, workspace_id, trace_id, tool_name, ordinal_no) VALUES
                <foreach collection="rows" item="row" separator=",">
                  (#{row.id}, #{row.tenantId}, #{row.workspaceId}, #{row.traceId}, #{row.toolName}, #{row.ordinalNo})
                </foreach>
                </script>
                """)
        int insertBatch(@Param("rows") List<ObsEntities.ObsTraceToolRow> rows);
    }

    public interface ObsSpanStatMapper extends BaseMapper<ObsEntities.ObsSpanStatRow> {
        @Select("SELECT COALESCE(model, 'unknown') AS model, COALESCE(provider, 'unknown') AS provider, "
                + "COUNT(*) AS calls, SUM(input_tokens) AS input_tokens, SUM(output_tokens) AS output_tokens, "
                + "SUM(cache_read_tokens) AS cache_read_tokens, SUM(reasoning_tokens) AS reasoning_tokens, "
                + "SUM(total_tokens) AS total_tokens, SUM(cost_usd) AS cost_usd, AVG(duration_ms) AS avg_latency_ms "
                + "FROM obs_span_stat WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId} AND kind = 'llm' "
                + "GROUP BY COALESCE(model, 'unknown'), COALESCE(provider, 'unknown') "
                + "ORDER BY total_tokens DESC, model, provider")
        List<Map<String, Object>> modelBreakdown(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);

        @Select("SELECT COALESCE(tool_name, name) AS tool_name, COUNT(*) AS calls, "
                + "SUM(CASE WHEN status = 'error' THEN 1 ELSE 0 END) AS errors, "
                + "AVG(duration_ms) AS avg_latency_ms "
                + "FROM obs_span_stat WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId} AND kind = 'tool' "
                + "GROUP BY COALESCE(tool_name, name) "
                + "ORDER BY calls DESC, tool_name LIMIT 20")
        List<Map<String, Object>> toolBreakdown(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);
    }

    public interface ObsEvaluationMapper extends BaseMapper<ObsEntities.ObsEvaluationRow> {
        @Select("SELECT COUNT(*) AS total, "
                + "SUM(CASE WHEN score_value IS NOT NULL THEN score_value ELSE 0 END) AS score_sum, "
                + "SUM(CASE WHEN score_value IS NOT NULL THEN 1 ELSE 0 END) AS score_cnt, "
                + "SUM(CASE WHEN passed IS NOT NULL AND passed != 0 THEN 1 ELSE 0 END) AS pass_sum, "
                + "SUM(CASE WHEN passed IS NOT NULL THEN 1 ELSE 0 END) AS pass_cnt "
                + "FROM obs_evaluation WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId}")
        Map<String, Object> evaluationSummary(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);
    }

    public interface ObsAnomalyMapper extends BaseMapper<ObsEntities.ObsAnomalyRow> {
        @Select("SELECT severity, COUNT(*) AS cnt FROM obs_anomaly "
                + "WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId} "
                + "GROUP BY severity")
        List<Map<String, Object>> severityCounts(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);
    }

    public interface ObsDetailMapper extends BaseMapper<ObsEntities.ObsDetailRow> {
        @Insert("""
                <script>
                INSERT INTO obs_detail
                  (id, tenant_id, workspace_id, row_kind, trace_id, owner_id, parent_id, ordinal_no, field_name, field_type, field_value)
                VALUES
                <foreach collection="rows" item="row" separator=",">
                  (#{row.id}, #{row.tenantId}, #{row.workspaceId}, #{row.rowKind}, #{row.traceId},
                   #{row.ownerId}, #{row.parentId}, #{row.ordinalNo}, #{row.fieldName}, #{row.fieldType}, #{row.fieldValue})
                </foreach>
                </script>
                """)
        int insertFieldBatch(@Param("rows") List<ObsEntities.ObsDetailRow> rows);
    }

    public interface ObsAlertRuleMapper extends BaseMapper<ObsEntities.ObsAlertRuleRow> {}

    public interface ObsAlertMapper extends BaseMapper<ObsEntities.ObsAlertRow> {}

    public interface ObsAlertNotificationMapper extends BaseMapper<ObsEntities.ObsAlertNotificationRow> {}

    public interface ObsAlertAuditMapper extends BaseMapper<ObsEntities.ObsAlertAuditRow> {}
}
