package io.agentstudio.observability.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import io.agentstudio.observability.model.ObsDomainModels.AnomalyData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.persistence.ObsEntities.ObsEvaluationRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceToolRow;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceToolMapper;
import io.agentstudio.observability.persistence.SnowflakeIdGenerator;
import io.agentstudio.observability.security.RequestScope;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.session.SqlSession;

/** Maintains the obs_trace and obs_trace_tool projections with scoped updates and batch tool inserts. */
final class TraceSummaryProjector {
    private final SnowflakeIdGenerator idGenerator;
    private final int insertBatch;

    TraceSummaryProjector(SnowflakeIdGenerator idGenerator, int insertBatch) {
        this.idGenerator = idGenerator;
        this.insertBatch = Math.max(1, insertBatch);
    }

    void updateTraceEvalStats(SqlSession session, RequestScope scope, String traceId, List<ObsEvaluationRow> evals) {
        ObsTraceMapper traceMapper = session.getMapper(ObsTraceMapper.class);
        traceMapper.update(
                null,
                new LambdaUpdateWrapper<ObsTraceRow>()
                        .eq(ObsTraceRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceRow::getTraceId, traceId)
                        .set(ObsTraceRow::getEvaluationCount, evals.size())
                        .set(ObsTraceRow::getAvgEvaluationScore, averageScore(evals)));
    }

    void refreshTraceSummary(
            SqlSession session,
            RequestScope scope,
            String traceId,
            List<SpanData> spans,
            List<ObsEvaluationRow> evals,
            List<AnomalyData> anomalies,
            boolean platformTurn) {
        if (spans.isEmpty()) {
            return;
        }
        List<SpanData> ordered = new ArrayList<>(spans);
        ordered.sort(Comparator.comparingLong((SpanData s) -> s.startTimeMs)
                .thenComparing(s -> s.spanId == null ? "" : s.spanId));
        SpanData root = ordered.stream()
                .filter(s -> s.parentSpanId == null || s.parentSpanId.isEmpty())
                .findFirst()
                .orElse(ordered.get(0));

        long startMs = ordered.stream().mapToLong(s -> s.startTimeMs).min().orElse(0L);
        long endMs = ordered.stream().mapToLong(s -> s.endTimeMs).max().orElse(startMs);
        int llmCalls = (int) ordered.stream().filter(s -> "llm".equals(s.kind)).count();
        int toolCalls = (int) ordered.stream().filter(s -> "tool".equals(s.kind)).count();
        int handoffs = (int) ordered.stream().filter(s -> "handoff".equals(s.kind)
                || ("studio-agent-java".equals(root.serviceName) && "invoke_agent".equals(root.name)
                    && "agent".equals(s.kind) && s.parentSpanId != null && !s.parentSpanId.isBlank())).count();
        int errors = (int) ordered.stream().filter(s -> "error".equals(s.status)).count();
        long inTok = ordered.stream().mapToLong(s -> s.inputTokens).sum();
        long outTok = ordered.stream().mapToLong(s -> s.outputTokens).sum();
        long cacheTok = ordered.stream().mapToLong(s -> s.cacheReadTokens).sum();
        long reasTok = ordered.stream().mapToLong(s -> s.reasoningTokens).sum();
        long totTok = ordered.stream().mapToLong(s -> s.totalTokens).sum();
        double costUsd = Math.round(ordered.stream().mapToDouble(s -> s.costUsd).sum() * 1_000_000.0) / 1_000_000.0;

        String status = errors > 0 ? "error"
                : (ordered.stream().anyMatch(s -> "running".equals(s.status)) ? "running" : "ok");
        String primaryModel = ordered.stream().map(s -> s.model).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String primaryProvider = ordered.stream().map(s -> s.provider).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String agentId = ordered.stream().map(s -> s.agentId).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String agentName = ordered.stream().map(s -> s.agentName).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String sessionId = ordered.stream().map(s -> s.sessionId).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String runId = ordered.stream().map(s -> s.runId).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String inputPreview = root.inputPreview != null ? root.inputPreview
                : ordered.stream().map(s -> s.inputPreview).filter(v -> v != null && !v.isBlank()).findFirst().orElse(null);
        String outputPreview = root.outputPreview != null ? root.outputPreview
                : ordered.stream().map(s -> s.outputPreview).filter(v -> v != null && !v.isBlank()).reduce((a, b) -> b).orElse(null);

        Set<String> toolNames = new LinkedHashSet<>();
        for (SpanData s : ordered) {
            if ("tool".equals(s.kind)) {
                String t = (s.toolName != null && !s.toolName.isBlank()) ? s.toolName : s.name;
                if (t != null && !t.isBlank()) {
                    toolNames.add(t);
                }
            }
        }

        ObsTraceMapper traceMapper = session.getMapper(ObsTraceMapper.class);
        ObsTraceToolMapper toolMapper = session.getMapper(ObsTraceToolMapper.class);

        ObsTraceRow prev = traceMapper.selectOne(
                new LambdaQueryWrapper<ObsTraceRow>()
                        .select(ObsTraceRow::getId)
                        .eq(ObsTraceRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceRow::getTraceId, traceId));

        ObsTraceRow summary = new ObsTraceRow();
        summary.setId(prev != null ? prev.getId() : idGenerator.nextId());
        summary.setTenantId(scope.tenantId());
        summary.setWorkspaceId(scope.workspaceId());
        summary.setTraceId(traceId);
        summary.setRootSpanName(root.name);
        summary.setServiceName(root.serviceName);
        summary.setAgentId(platformTurn ? root.agentId : agentId);
        summary.setAgentName(platformTurn ? root.agentName : agentName);
        summary.setSessionId(platformTurn ? root.sessionId : sessionId);
        summary.setRunId(platformTurn ? root.runId : runId);
        summary.setPrimaryModel(primaryModel);
        summary.setPrimaryProvider(primaryProvider);
        summary.setStatus(status);
        summary.setStartTimeMs(startMs);
        summary.setEndTimeMs(endMs);
        summary.setDurationMs(Math.max(0.0, (double) (endMs - startMs)));
        summary.setSpanCount(ordered.size());
        summary.setLlmCallCount(llmCalls);
        summary.setToolCallCount(toolCalls);
        summary.setHandoffCount(handoffs);
        summary.setErrorCount(errors);
        summary.setInputTokens(inTok);
        summary.setOutputTokens(outTok);
        summary.setCacheReadTokens(cacheTok);
        summary.setReasoningTokens(reasTok);
        summary.setTotalTokens(totTok);
        summary.setCostUsd(costUsd);
        summary.setInputPreview(platformTurn ? null : inputPreview);
        summary.setOutputPreview(platformTurn ? null : outputPreview);
        summary.setAnomalyCount(anomalies.size());
        summary.setEvaluationCount(evals.size());
        summary.setAvgEvaluationScore(averageScore(evals));

        if (prev != null) {
            traceMapper.update(
                    summary,
                    new LambdaUpdateWrapper<ObsTraceRow>()
                            .eq(ObsTraceRow::getTenantId, scope.tenantId())
                            .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsTraceRow::getId, prev.getId()));
            toolMapper.delete(new LambdaQueryWrapper<ObsTraceToolRow>()
                    .eq(ObsTraceToolRow::getTenantId, scope.tenantId())
                    .eq(ObsTraceToolRow::getWorkspaceId, scope.workspaceId())
                    .eq(ObsTraceToolRow::getTraceId, traceId));
        } else {
            traceMapper.insert(summary);
        }

        if (!toolNames.isEmpty()) {
            List<ObsTraceToolRow> toolRows = new ArrayList<>(toolNames.size());
            int ordinal = 0;
            for (String toolName : toolNames) {
                ObsTraceToolRow tr = new ObsTraceToolRow();
                tr.setId(idGenerator.nextId());
                tr.setTenantId(scope.tenantId());
                tr.setWorkspaceId(scope.workspaceId());
                tr.setTraceId(traceId);
                tr.setToolName(toolName);
                tr.setOrdinalNo(ordinal++);
                toolRows.add(tr);
            }
            for (int start = 0; start < toolRows.size(); start += insertBatch) {
                toolMapper.insertBatch(toolRows.subList(start, Math.min(start + insertBatch, toolRows.size())));
            }
        }
    }

    private static Double averageScore(List<ObsEvaluationRow> evals) {
        double sum = 0.0;
        int count = 0;
        for (ObsEvaluationRow r : evals) {
            if (r.getScoreValue() != null) {
                sum += r.getScoreValue();
                count++;
            }
        }
        return count == 0 ? null : Math.round((sum / count) * 10_000.0) / 10_000.0;
    }
}
