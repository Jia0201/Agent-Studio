package io.agentstudio.observability.persistence;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * MyBatis-Plus mappers for all backend observation tables (core, sharded detail, alerts).
 */
public final class ObsMappers {
    private ObsMappers() {}

    public interface ObsTraceKeyMapper extends BaseMapper<ObsEntities.ObsTraceKeyRow> {}

    public interface ObsTraceMapper extends BaseMapper<ObsEntities.ObsTraceRow> {
        @Select("SELECT service_name, COUNT(*) AS calls FROM obs_trace "
                + "WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId} "
                + "GROUP BY service_name ORDER BY service_name")
        List<Map<String, Object>> activeServices(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);

        @Select("SELECT duration_ms FROM obs_trace "
                + "WHERE tenant_id = #{tenantId} AND workspace_id = #{workspaceId} "
                + "ORDER BY duration_ms ASC")
        List<Double> sortedDurations(
                @Param("tenantId") String tenantId,
                @Param("workspaceId") String workspaceId);
    }

    public interface ObsTraceToolMapper extends BaseMapper<ObsEntities.ObsTraceToolRow> {}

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

    public interface ObsEvaluationMapper extends BaseMapper<ObsEntities.ObsEvaluationRow> {}

    public interface ObsAnomalyMapper extends BaseMapper<ObsEntities.ObsAnomalyRow> {}

    public interface ObsDetailMapper extends BaseMapper<ObsEntities.ObsDetailRow> {}

    public interface ObsAlertRuleMapper extends BaseMapper<ObsEntities.ObsAlertRuleRow> {}

    public interface ObsAlertMapper extends BaseMapper<ObsEntities.ObsAlertRow> {}

    public interface ObsAlertNotificationMapper extends BaseMapper<ObsEntities.ObsAlertNotificationRow> {}

    public interface ObsAlertAuditMapper extends BaseMapper<ObsEntities.ObsAlertAuditRow> {}
}
