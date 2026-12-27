package io.agentstudio.observability.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.persistence.DetailSharding;
import io.agentstudio.observability.persistence.ObsEntities.ObsDetailRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceRow;
import io.agentstudio.observability.persistence.ObsMappers.ObsDetailMapper;
import io.agentstudio.observability.security.RequestScope;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.apache.ibatis.session.SqlSession;

/** Authenticated first-party text lives only on the root's shard, outside normal span projections. */
final class StudioTurns {
    private static final String KIND = "studio_io";
    private static final String ROOT = "root";
    private static final int BATCH = 256;

    private StudioTurns() {}

    static boolean present(SpanData span) {
        return span.turnQuery != null || span.turnReply != null;
    }

    static void prepare(List<SpanData> spans, RequestScope scope, ObservabilityProperties properties,
            RedactionService redaction) {
        if (spans.stream().noneMatch(StudioTurns::present)) return;
        SpanData span = spans.get(0);
        if (!present(span) || span.parentSpanId != null || spans.size() > 500)
            throw new IllegalArgumentException("INVALID_TURN_BATCH");
        var parents = new HashMap<String, SpanData>();
        parents.put(span.spanId, span);
        for (int i = 1; i < spans.size(); i++) {
            var child = spans.get(i);
            var parent = parents.get(child.parentSpanId);
            if (present(child) || parent == null || !"agent".equals(parent.kind)
                    || !List.of("agent", "llm", "tool").contains(child.kind)
                    || child.spanId == null || !child.spanId.matches("[a-f0-9]{16}")
                    || parents.putIfAbsent(child.spanId, child) != null
                    || !child.traceId.equals(span.traceId) || !child.serviceName.equals(span.serviceName)
                    || !java.util.Objects.equals(child.sessionId, span.sessionId)
                    || !java.util.Objects.equals(child.runId, span.runId)
                    || child.startTimeMs < parent.startTimeMs || child.endTimeMs > parent.endTimeMs)
                throw new IllegalArgumentException("INVALID_TURN_CHILD");
        }
        // Only the signed direct-span parser populates these transient fields. Never infer trust
        // from a caller-supplied service name, operation or attribute.
        var evidence = ObservabilityIngestService.extractSafeWindowEvidence(span);
        if (!scope.hasPermission("ingest") || properties.getTurnSecret().isBlank()
                || evidence.isEmpty() || !"invoke_agent".equals(span.name)
                || span.sessionId == null || span.runId == null || span.agentId == null
                || (span.turnReply != null && !"succeeded".equals(evidence.get("studio.run_status")))) {
            throw new IllegalArgumentException("INVALID_TURN_PREVIEW");
        }
        span.turnQuery = redaction.turnPreview(span.turnQuery, properties.getMaxPayloadChars());
        span.turnReply = redaction.turnPreview(span.turnReply, properties.getMaxPayloadChars());
    }

    /** Read only the association on ingest, even when the channel is subsequently disabled. */
    static ObsDetailRow binding(ObsDetailMapper mapper, RequestScope scope, String traceId) {
        return mapper.selectOne(new LambdaQueryWrapper<ObsDetailRow>()
                .select(ObsDetailRow::getOwnerId, ObsDetailRow::getSpanId, ObsDetailRow::getSessionId,
                        ObsDetailRow::getRunId, ObsDetailRow::getAgentId)
                .eq(ObsDetailRow::getTenantId, scope.tenantId())
                .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                .eq(ObsDetailRow::getTraceId, traceId)
                .eq(ObsDetailRow::getRowKind, KIND)
                .eq(ObsDetailRow::getRecordKey, ROOT)
                .last("FOR UPDATE"));
    }

    static ObsDetailRow row(RequestScope scope, long id, long ownerId, SpanData span) {
        var row = new ObsDetailRow();
        row.setId(id);
        row.setTenantId(scope.tenantId());
        row.setWorkspaceId(scope.workspaceId());
        row.setTraceId(span.traceId);
        row.setRowKind(KIND);
        row.setRecordKey(ROOT);
        row.setOwnerId(ownerId);
        row.setSpanId(span.spanId);
        row.setSessionId(span.sessionId);
        row.setRunId(span.runId);
        row.setAgentId(span.agentId);
        row.setInputPreview(span.turnQuery);
        row.setOutputPreview(span.turnReply);
        return row;
    }

    /** Batch the authorizable candidates by shard, applying today's redaction before matching. */
    static void read(SqlSession session, RequestScope scope, ObservabilityProperties properties,
            RedactionService redaction, List<ObsTraceRow> traces, BiConsumer<String, ObsDetailRow> accept) {
        read(session, scope, properties, redaction, traces, false, accept);
    }

    static void read(SqlSession session, RequestScope scope, ObservabilityProperties properties,
            RedactionService redaction, List<ObsTraceRow> traces, boolean questionsOnly,
            BiConsumer<String, ObsDetailRow> accept) {
        if (!scope.canReadTurns() || properties.getTurnSecret().isBlank()) return;
        BiConsumer<String, ObsDetailRow> sanitized = (id, turn) -> {
            turn.setInputPreview(redaction.turnPreview(turn.getInputPreview(), properties.getMaxPayloadChars()));
            turn.setOutputPreview(redaction.turnPreview(turn.getOutputPreview(), properties.getMaxPayloadChars()));
            accept.accept(id, turn);
        };
        Map<String, List<ObsTraceRow>> groups = new HashMap<>();
        for (ObsTraceRow trace : traces) {
            if (!"studio-agent-java".equals(trace.getServiceName()) || !"invoke_agent".equals(trace.getRootSpanName())
                    || trace.getSessionId() == null || trace.getRunId() == null || trace.getAgentId() == null) continue;
            String shard = DetailSharding.tableForTrace(scope.tenantId(), scope.workspaceId(), trace.getTraceId());
            groups.computeIfAbsent(shard, key -> new ArrayList<>()).add(trace);
        }
        groups.forEach((shard, group) -> DetailSharding.runWithShard(shard, () -> {
            ObsDetailMapper mapper = session.getMapper(ObsDetailMapper.class);
            for (int start = 0; start < group.size(); start += BATCH) {
                readBatch(mapper, scope, group.subList(start, Math.min(start + BATCH, group.size())), questionsOnly, sanitized);
            }
        }));
    }

    private static void readBatch(ObsDetailMapper mapper, RequestScope scope,
            List<ObsTraceRow> traces, boolean questionsOnly, BiConsumer<String, ObsDetailRow> accept) {
        // Require both the immutable association and its original root. No orphaned row or
        // unrelated span sharing the same trace ID can supply a preview.
        List<SFunction<ObsDetailRow, ?>> columns = new ArrayList<>(List.of(
                ObsDetailRow::getId, ObsDetailRow::getOwnerId, ObsDetailRow::getTraceId,
                ObsDetailRow::getSpanId, ObsDetailRow::getRowKind, ObsDetailRow::getSessionId,
                ObsDetailRow::getAgentId, ObsDetailRow::getRunId, ObsDetailRow::getInputPreview));
        if (!questionsOnly) columns.add(ObsDetailRow::getOutputPreview);
        var rows = mapper.selectList(new LambdaQueryWrapper<ObsDetailRow>().select(columns)
                .eq(ObsDetailRow::getTenantId, scope.tenantId())
                .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                .in(ObsDetailRow::getTraceId, traces.stream().map(ObsTraceRow::getTraceId).toList())
                .and(q -> q.and(t -> t.eq(ObsDetailRow::getRowKind, KIND).eq(ObsDetailRow::getRecordKey, ROOT))
                        .or(r -> r.eq(ObsDetailRow::getRowKind, "span").eq(ObsDetailRow::getKind, "agent")
                                .eq(ObsDetailRow::getName, "invoke_agent")
                                .eq(ObsDetailRow::getServiceName, "studio-agent-java")
                                .and(p -> p.isNull(ObsDetailRow::getParentSpanId).or().eq(ObsDetailRow::getParentSpanId, "")))));
        Map<Long, ObsDetailRow> roots = new HashMap<>();
        Map<String, ObsDetailRow> turns = new HashMap<>();
        for (var row : rows) {
            if (KIND.equals(row.getRowKind())) turns.put(row.getTraceId(), row);
            else roots.put(row.getId(), row);
        }
        for (var trace : traces) {
            var turn = turns.get(trace.getTraceId());
            if (turn == null) continue;
            var root = roots.get(turn.getOwnerId());
            if (root != null && turn.getSpanId() != null && turn.getTraceId().equals(root.getTraceId())
                    && turn.getSpanId().equals(root.getSpanId())
                    && matchesTrace(trace, root) && matchesTrace(trace, turn)) {
                accept.accept(trace.getTraceId(), turn);
            }
        }
    }

    private static boolean matchesTrace(ObsTraceRow trace, ObsDetailRow row) {
        return trace.getSessionId().equals(row.getSessionId())
                && trace.getRunId().equals(row.getRunId())
                && trace.getAgentId().equals(row.getAgentId());
    }
}
