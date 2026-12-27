package io.agentstudio.observability.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.AnomalyData;
import io.agentstudio.observability.model.ObsDomainModels.EvaluationData;
import io.agentstudio.observability.model.ObsDomainModels.LogSignalData;
import io.agentstudio.observability.model.ObsDomainModels.MetricSignalData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.persistence.DetailSharding;
import io.agentstudio.observability.persistence.ObsEntities.ObsAnomalyRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsDetailRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsEvaluationRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsSpanStatRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceToolRow;
import io.agentstudio.observability.persistence.ObsMappers.ObsAnomalyMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsDetailMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsEvaluationMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsSpanStatMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceToolMapper;
import io.agentstudio.observability.persistence.ObservabilityOrmConfig.ObsOrm;
import io.agentstudio.observability.security.RequestScope;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read-only workspace-scoped queries over the MyBatis-Plus observation projections
 * and sharded obs_detail_00..obs_detail_99 tables.
 */
@Service
public class ObservabilityQueryService {
    private static final int TURN_LIST_CHARS = 512;
    private static final int TOOL_BATCH_SIZE = 256;

    private final ObsOrm orm;
    private final ObservabilityProperties properties;
    private final ObservabilityIngestService ingestService;
    private final RedactionService redactionService;
    private final OverviewMetricsQuery overviewMetrics;

    public ObservabilityQueryService(
            ObsOrm orm,
            ObservabilityProperties properties,
            ObservabilityIngestService ingestService,
            RedactionService redactionService) {
        this.orm = orm;
        this.properties = properties;
        this.ingestService = ingestService;
        this.redactionService = redactionService;
        this.overviewMetrics = new OverviewMetricsQuery(properties, redactionService);
    }

    public boolean isReady() {
        return orm.ready();
    }

    private static void checkPage(int limit, int offset) {
        if (limit < 1 || limit > 200 || offset < 0) {
            throw new IllegalArgumentException("INVALID_TRACE_PAGE");
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listAgents(String q, int limit, int offset) {
        checkPage(limit, offset);
        RequestScope scope = RequestScope.current();
        return orm.withSession(session -> ObservedAgents.page(session.getMapper(ObsTraceMapper.class),
                scope, redactionService, q, limit, offset));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listCalls(String q, String status, String agentId, Boolean hasAnomalies,
            int limit, int offset) {
        return tracePage(q, status, null, agentId, null, hasAnomalies, limit, offset, true);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listTraces(
            String q,
            String status,
            String serviceName,
            String agentId,
            String model,
            Boolean hasAnomalies,
            int limit,
            int offset) {
        return tracePage(q, status, serviceName, agentId, model, hasAnomalies, limit, offset, false);
    }

    private Map<String, Object> tracePage(String q, String status, String serviceName, String agentId,
            String model, Boolean hasAnomalies, int limit, int offset, boolean callsOnly) {
        checkPage(limit, offset);
        RequestScope scope = RequestScope.current();
        String search = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
        return orm.withSession(session -> {
            ObsTraceMapper traces = session.getMapper(ObsTraceMapper.class);
            LambdaQueryWrapper<ObsTraceRow> filter = buildTraceFilter(
                    scope, status, serviceName, agentId, model, hasAnomalies);
            List<Map<String, Object>> items = new ArrayList<>(limit);
            // Count in SQL whenever all predicates are on the trace projection.
            boolean searching = !search.isEmpty();
            long total = searching ? 0 : traces.selectCount(filter);
            boolean questionsOnly = callsOnly && !searching;
            if (questionsOnly) {
                // Keep the root binding for authorized previews. No tool names, replies or usage data.
                filter.select(ObsTraceRow::getTraceId, ObsTraceRow::getAgentId, ObsTraceRow::getAgentName,
                        ObsTraceRow::getRootSpanName, ObsTraceRow::getStatus, ObsTraceRow::getStartTimeMs,
                        ObsTraceRow::getDurationMs, ObsTraceRow::getSpanCount, ObsTraceRow::getAnomalyCount,
                        ObsTraceRow::getServiceName, ObsTraceRow::getSessionId, ObsTraceRow::getRunId,
                        ObsTraceRow::getInputPreview);
            }
            filter.orderByDesc(ObsTraceRow::getStartTimeMs, ObsTraceRow::getTraceId);
            long start = searching ? 0 : offset;
            long end = searching ? properties.getDb().getMaxSearchScan() : Math.min(total, start + limit);
            long batchSize = Math.min(200, properties.getDb().getMaxPageSize());
            while (start < end) {
                long size = Math.min(batchSize, end - start);
                // A shorter final batch must not change the SQL offset of earlier batches.
                List<ObsTraceRow> batch = traces.selectPage(offsetPage(start, size), filter).getRecords();
                if (batch.isEmpty()) break;
                start += batch.size();
                Map<String, List<String>> batchTools = questionsOnly ? Map.of()
                        : loadTraceTools(session.getMapper(ObsTraceToolMapper.class), scope,
                        batch.stream().map(ObsTraceRow::getTraceId).toList());
                Map<String, ObsDetailRow> turns = new HashMap<>();
                StudioTurns.read(session, scope, properties, redactionService, batch, questionsOnly, turns::put);
                for (ObsTraceRow row : batch) {
                    String id = row.getTraceId();
                    List<String> names = batchTools.getOrDefault(id, List.of());
                    ObsDetailRow turn = turns.get(id);
                    if (searching) {
                        if (!matchesSearch(row, names, turn, search)) continue;
                        total++;
                        if (total <= offset || items.size() >= limit) continue;
                    }
                    items.add(callsOnly ? toCallRow(row, turn)
                            : toTraceSummaryMap(row, names, turn == null ? null : excerpt(turn)));
                }
                if (batch.size() < size) break;
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("items", items);
            if (searching) resp.put("total", Math.toIntExact(total));
            else resp.put("total", total);
            resp.put("limit", limit);
            resp.put("offset", offset);
            return resp;
        });
    }

    private static <T> Page<T> offsetPage(long offset, long limit) {
        return new Page<T>(1L, limit, false) {
            @Override
            public long offset() {
                return Math.max(0L, offset);
            }
        };
    }

    private static LambdaQueryWrapper<ObsTraceRow> buildTraceFilter(
            RequestScope scope, String status, String serviceName, String agentId, String model, Boolean hasAnomalies) {
        LambdaQueryWrapper<ObsTraceRow> query = new LambdaQueryWrapper<ObsTraceRow>()
                .eq(ObsTraceRow::getTenantId, scope.tenantId())
                .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId());
        if (status != null && !status.isBlank() && !"all".equals(status)) {
            query.eq(ObsTraceRow::getStatus, status);
        }
        if (serviceName != null && !serviceName.isBlank()) {
            query.eq(ObsTraceRow::getServiceName, serviceName);
        }
        if ("".equals(agentId)) {
            query.and(w -> w.isNull(ObsTraceRow::getAgentId).or().eq(ObsTraceRow::getAgentId, ""));
        } else if (agentId != null) {
            query.eq(ObsTraceRow::getAgentId, agentId);
        }
        if (model != null && !model.isBlank()) {
            query.eq(ObsTraceRow::getPrimaryModel, model);
        }
        if (hasAnomalies != null) {
            if (hasAnomalies) {
                query.gt(ObsTraceRow::getAnomalyCount, 0);
            } else {
                query.eq(ObsTraceRow::getAnomalyCount, 0);
            }
        }
        return query;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getTraceDetail(String traceId) {
        RequestScope scope = RequestScope.current();
        String validId = DetailSharding.validateObservationId(traceId);
        return orm.withSession(session -> buildTraceDetail(session, scope, validId));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> findTraceByRunId(String runId) {
        RequestScope scope = RequestScope.current();
        String validRunId = DetailSharding.validateObservationId(runId);
        return orm.withSession(session -> {
            List<ObsSpanStatRow> hits = session.getMapper(ObsSpanStatMapper.class).selectPage(
                    new Page<>(1, 1, false),
                    new LambdaQueryWrapper<ObsSpanStatRow>()
                            .select(ObsSpanStatRow::getTraceId)
                            .eq(ObsSpanStatRow::getTenantId, scope.tenantId())
                            .eq(ObsSpanStatRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsSpanStatRow::getRunId, validRunId)
                            .orderByDesc(ObsSpanStatRow::getStartTimeMs, ObsSpanStatRow::getTraceId))
                    .getRecords();
            if (hits.isEmpty()) {
                return null;
            }
            return buildTraceDetail(session, scope, hits.get(0).getTraceId());
        });
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listSignalsForTrace(String traceId, long afterId, int limit) {
        RequestScope scope = RequestScope.current();
        String validTrace = DetailSharding.validateObservationId(traceId);
        if (afterId < 0 || limit < 1 || limit > 500) {
            throw new IllegalArgumentException("INVALID_SIGNAL_PAGE");
        }
        String shard = DetailSharding.tableForTrace(scope.tenantId(), scope.workspaceId(), validTrace);
        return orm.withSession(session -> DetailSharding.withShard(shard, () -> {
            ObsDetailMapper detailMapper = session.getMapper(ObsDetailMapper.class);
            List<ObsDetailRow> rows = detailMapper.selectPage(
                    new Page<>(1, limit, false),
                    new LambdaQueryWrapper<ObsDetailRow>()
                            .eq(ObsDetailRow::getTenantId, scope.tenantId())
                            .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsDetailRow::getTraceId, validTrace)
                            .in(ObsDetailRow::getRowKind, List.of("log", "metric"))
                            .gt(ObsDetailRow::getId, afterId)
                            .orderByAsc(ObsDetailRow::getId)).getRecords();
            Map<Long, Map<String, Object>> fields = ObservabilityIngestService.loadFields(
                    detailMapper, scope, rows.stream().map(ObsDetailRow::getId).toList());
            List<Map<String, Object>> items = new ArrayList<>();
            for (ObsDetailRow r : rows) {
                Map<String, Object> attrs = extractAttributes(fields.get(r.getId()));
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", String.valueOf(r.getId()));
                entry.put("kind", r.getRowKind());
                if ("log".equals(r.getRowKind())) {
                    LogSignalData log = new LogSignalData();
                    log.timestampMs = r.getTimestampMs() == null ? 0L : r.getTimestampMs();
                    log.severity = r.getSeverity() == null ? "INFO" : r.getSeverity();
                    log.body = r.getBody() == null ? "" : r.getBody();
                    log.eventName = r.getEventName();
                    log.traceId = r.getTraceId();
                    log.spanId = r.getSpanId();
                    log.serviceName = r.getServiceName() == null ? "agent-studio" : r.getServiceName();
                    log.attributes = attrs;
                    ingestService.sanitizeLog(log);
                    entry.put("data", log.toApiMap());
                } else {
                    MetricSignalData m = new MetricSignalData();
                    m.name = r.getName();
                    m.unit = r.getUnit();
                    m.value = r.getValue() == null ? 0.0 : r.getValue();
                    m.timestampMs = r.getTimestampMs() == null ? 0L : r.getTimestampMs();
                    m.serviceName = r.getServiceName() == null ? "agent-studio" : r.getServiceName();
                    m.attributes = attrs;
                    ingestService.sanitizeMetric(m, false);
                    entry.put("data", m.toApiMap());
                }
                items.add(entry);
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("items", items);
            resp.put("next_after", items.isEmpty() ? null : items.get(items.size() - 1).get("id"));
            return resp;
        }));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listAnomalies(String severity, int limit) {
        RequestScope scope = RequestScope.current();
        int clamped = Math.max(1, Math.min(limit, 500));
        return orm.withSession(session -> {
            LambdaQueryWrapper<ObsAnomalyRow> q = new LambdaQueryWrapper<ObsAnomalyRow>()
                    .eq(ObsAnomalyRow::getTenantId, scope.tenantId())
                    .eq(ObsAnomalyRow::getWorkspaceId, scope.workspaceId())
                    .orderByDesc(ObsAnomalyRow::getDetectedAtMs, ObsAnomalyRow::getId);
            if (severity != null && !severity.isBlank() && !"all".equals(severity)) {
                q.eq(ObsAnomalyRow::getSeverity, severity);
            }
            List<ObsAnomalyRow> rows = session.getMapper(ObsAnomalyMapper.class)
                    .selectPage(new Page<>(1, clamped, false), q).getRecords();
            List<AnomalyData> items = materializeAnomalies(session, scope, rows);
            return Map.of("items", items.stream().map(AnomalyData::toApiMap).toList());
        });
    }

    @Transactional(readOnly = true)
    public Map<String, Object> listEvaluations(String traceId, String experimentId, int limit) {
        RequestScope scope = RequestScope.current();
        int clamped = Math.max(1, Math.min(limit, 500));
        return orm.withSession(session -> {
            LambdaQueryWrapper<ObsEvaluationRow> q = new LambdaQueryWrapper<ObsEvaluationRow>()
                    .eq(ObsEvaluationRow::getTenantId, scope.tenantId())
                    .eq(ObsEvaluationRow::getWorkspaceId, scope.workspaceId())
                    .orderByDesc(ObsEvaluationRow::getCreatedAtMs, ObsEvaluationRow::getId);
            if (traceId != null && !traceId.isBlank()) {
                q.eq(ObsEvaluationRow::getTraceId, traceId);
            }
            if (experimentId != null && !experimentId.isBlank()) {
                q.eq(ObsEvaluationRow::getExperimentId, experimentId);
            }
            List<ObsEvaluationRow> rows = session.getMapper(ObsEvaluationMapper.class)
                    .selectPage(new Page<>(1, clamped, false), q).getRecords();
            List<EvaluationData> items = materializeEvaluations(session, scope, rows);
            return Map.of("items", items.stream().map(EvaluationData::toApiMap).toList());
        });
    }

    @Transactional(readOnly = true)
    public Map<String, Object> pipelineStatus() {
        RequestScope scope = RequestScope.current();
        return orm.withSession(session -> overviewMetrics.pipelineStatus(session, scope));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOverviewMetrics() {
        RequestScope scope = RequestScope.current();
        return orm.withSession(session -> overviewMetrics.overviewMetrics(session, scope));
    }

    private Map<String, Object> buildTraceDetail(SqlSession session, RequestScope scope, String traceId) {
        ObsTraceRow traceRow = session.getMapper(ObsTraceMapper.class).selectOne(
                new LambdaQueryWrapper<ObsTraceRow>()
                        .eq(ObsTraceRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceRow::getTraceId, traceId));
        if (traceRow == null) {
            return null;
        }
        Map<String, List<String>> tools = loadTraceTools(session.getMapper(ObsTraceToolMapper.class), scope, List.of(traceId));
        String shard = DetailSharding.tableForTrace(scope.tenantId(), scope.workspaceId(), traceId);
        List<SpanData> spans = DetailSharding.withShard(shard, () -> {
            ObsDetailMapper detailMapper = session.getMapper(ObsDetailMapper.class);
            List<ObsDetailRow> spanRows = detailMapper.selectList(
                    new LambdaQueryWrapper<ObsDetailRow>()
                            .eq(ObsDetailRow::getTenantId, scope.tenantId())
                            .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsDetailRow::getTraceId, traceId)
                            .eq(ObsDetailRow::getRowKind, "span")
                            .orderByAsc(ObsDetailRow::getStartTimeMs, ObsDetailRow::getSpanId));
            Map<Long, Map<String, Object>> fields = ObservabilityIngestService.loadFields(
                    detailMapper, scope, spanRows.stream().map(ObsDetailRow::getId).toList());
            List<SpanData> out = new ArrayList<>(spanRows.size());
            for (ObsDetailRow r : spanRows) {
                SpanData s = ObservabilityIngestService.toSpanData(r, fields.getOrDefault(r.getId(), Map.of()));
                ingestService.sanitizeSpan(s);
                out.add(s);
            }
            return out;
        });

        List<ObsEvaluationRow> evalRows = session.getMapper(ObsEvaluationMapper.class).selectList(
                new LambdaQueryWrapper<ObsEvaluationRow>()
                        .eq(ObsEvaluationRow::getTenantId, scope.tenantId())
                        .eq(ObsEvaluationRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsEvaluationRow::getTraceId, traceId)
                        .orderByDesc(ObsEvaluationRow::getCreatedAtMs, ObsEvaluationRow::getId));
        List<ObsAnomalyRow> anomalyRows = session.getMapper(ObsAnomalyMapper.class).selectList(
                new LambdaQueryWrapper<ObsAnomalyRow>()
                        .eq(ObsAnomalyRow::getTenantId, scope.tenantId())
                        .eq(ObsAnomalyRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsAnomalyRow::getTraceId, traceId)
                        .orderByDesc(ObsAnomalyRow::getDetectedAtMs, ObsAnomalyRow::getId));

        Map<String, ObsDetailRow> turns = new HashMap<>();
        StudioTurns.read(session, scope, properties, redactionService, List.of(traceRow), turns::put);
        ObsDetailRow turn = turns.get(traceId);
        if (turn != null) {
            for (var span : spans) {
                if (turn.getSpanId().equals(span.spanId)) {
                    span.inputPreview = turn.getInputPreview();
                    span.outputPreview = turn.getOutputPreview();
                }
            }
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("trace", toTraceSummaryMap(traceRow, tools.getOrDefault(traceId, List.of()), turn));
        detail.put("spans", spans.stream().map(SpanData::toApiMap).toList());
        detail.put("evaluations", materializeEvaluations(session, scope, evalRows).stream().map(EvaluationData::toApiMap).toList());
        detail.put("anomalies", materializeAnomalies(session, scope, anomalyRows).stream().map(AnomalyData::toApiMap).toList());
        return detail;
    }

    private List<EvaluationData> materializeEvaluations(SqlSession session, RequestScope scope, List<ObsEvaluationRow> rows) {
        if (rows.isEmpty()) return List.of();
        Map<String, List<Long>> ownersByShard = new HashMap<>();
        for (ObsEvaluationRow r : rows) {
            String shard = DetailSharding.tableForTrace(scope.tenantId(), scope.workspaceId(), r.getTraceId());
            ownersByShard.computeIfAbsent(shard, k -> new ArrayList<>()).add(r.getId());
        }
        Map<Long, Map<String, Object>> fieldsByOwner = new HashMap<>();
        for (Map.Entry<String, List<Long>> e : ownersByShard.entrySet()) {
            fieldsByOwner.putAll(DetailSharding.withShard(e.getKey(), () ->
                    ObservabilityIngestService.loadFields(session.getMapper(ObsDetailMapper.class), scope, e.getValue())));
        }
        List<EvaluationData> out = new ArrayList<>(rows.size());
        for (ObsEvaluationRow r : rows) {
            EvaluationData ev = new EvaluationData();
            ev.id = r.getRecordId();
            ev.traceId = r.getTraceId();
            ev.spanId = r.getSpanId();
            ev.runId = r.getRunId();
            ev.responseId = r.getResponseId();
            ev.name = r.getName();
            ev.scoreValue = r.getScoreValue();
            ev.scoreLabel = r.getScoreLabel();
            ev.passed = r.getPassed() == null ? null : r.getPassed() != 0;
            ev.explanation = r.getExplanation();
            ev.evaluatorType = r.getEvaluatorType();
            ev.experimentId = r.getExperimentId();
            ev.createdAtMs = orZero(r.getCreatedAtMs());
            ev.metadata = extractMetadata(fieldsByOwner.get(r.getId()));
            ingestService.sanitizeEvaluation(ev);
            out.add(ev);
        }
        return out;
    }

    private List<AnomalyData> materializeAnomalies(SqlSession session, RequestScope scope, List<ObsAnomalyRow> rows) {
        if (rows.isEmpty()) return List.of();
        Map<String, List<Long>> ownersByShard = new HashMap<>();
        for (ObsAnomalyRow r : rows) {
            String shard = DetailSharding.tableForTrace(scope.tenantId(), scope.workspaceId(), r.getTraceId());
            ownersByShard.computeIfAbsent(shard, k -> new ArrayList<>()).add(r.getId());
        }
        Map<Long, Map<String, Object>> fieldsByOwner = new HashMap<>();
        for (Map.Entry<String, List<Long>> e : ownersByShard.entrySet()) {
            fieldsByOwner.putAll(DetailSharding.withShard(e.getKey(), () ->
                    ObservabilityIngestService.loadFields(session.getMapper(ObsDetailMapper.class), scope, e.getValue())));
        }
        List<AnomalyData> out = new ArrayList<>(rows.size());
        for (ObsAnomalyRow r : rows) {
            AnomalyData a = new AnomalyData();
            a.id = r.getRecordId();
            a.traceId = r.getTraceId();
            a.spanId = r.getSpanId();
            a.kind = r.getKind();
            a.severity = r.getSeverity();
            a.title = redactionService.redactString(r.getTitle(), properties.isRedactPii()).value();
            a.description = redactionService.redactString(r.getDescription(), properties.isRedactPii()).value();
            a.detectedAtMs = orZero(r.getDetectedAtMs());
            a.metadata = redactionService.redactMap(extractMetadata(fieldsByOwner.get(r.getId())), properties.isRedactPii()).value();
            out.add(a);
        }
        return out;
    }

    private Map<String, List<String>> loadTraceTools(ObsTraceToolMapper toolMapper, RequestScope scope, List<String> traceIds) {
        Map<String, List<String>> out = new HashMap<>();
        if (traceIds.isEmpty()) return out;
        for (int start = 0; start < traceIds.size(); start += TOOL_BATCH_SIZE) {
            List<String> chunk = traceIds.subList(start, Math.min(start + TOOL_BATCH_SIZE, traceIds.size()));
            List<ObsTraceToolRow> rows = toolMapper.selectList(
                    new LambdaQueryWrapper<ObsTraceToolRow>()
                            .eq(ObsTraceToolRow::getTenantId, scope.tenantId())
                            .eq(ObsTraceToolRow::getWorkspaceId, scope.workspaceId())
                            .in(ObsTraceToolRow::getTraceId, chunk)
                            .orderByAsc(ObsTraceToolRow::getTraceId, ObsTraceToolRow::getOrdinalNo));
            for (ObsTraceToolRow r : rows) {
                out.computeIfAbsent(r.getTraceId(), k -> new ArrayList<>()).add(r.getToolName());
            }
        }
        return out;
    }

    private ObsDetailRow excerpt(ObsDetailRow turn) {
        turn.setInputPreview(redactionService.turnPreview(turn.getInputPreview(), TURN_LIST_CHARS));
        turn.setOutputPreview(redactionService.turnPreview(turn.getOutputPreview(), TURN_LIST_CHARS));
        return turn;
    }

    private boolean matchesSearch(ObsTraceRow row, List<String> tools, ObsDetailRow turn, String needle) {
        if (turn != null && (contains(turn.getInputPreview(), needle) || contains(turn.getOutputPreview(), needle))) {
            return true;
        }
        if (contains(row.getTraceId(), needle)
                || contains(row.getRootSpanName(), needle)
                || contains(row.getServiceName(), needle)
                || contains(row.getAgentName(), needle)
                || contains(row.getAgentId(), needle)
                || contains(row.getRunId(), needle)
                || contains(row.getSessionId(), needle)
                || contains(row.getPrimaryModel(), needle)) {
            return true;
        }
        if (properties.isCaptureContent()
                && (contains(row.getInputPreview(), needle) || contains(row.getOutputPreview(), needle))) {
            return true;
        }
        for (String tool : tools) {
            if (contains(tool, needle)) {
                return true;
            }
        }
        return false;
    }

    private Map<String, Object> toCallRow(ObsTraceRow r, ObsDetailRow turn) {
        var item = new LinkedHashMap<String, Object>();
        item.put("trace_id", r.getTraceId());
        item.put("root_span_name", redactionService.redactString(r.getRootSpanName(), false).value());
        item.put("agent_id", r.getAgentId());
        item.put("agent_name", redactionService.redactString(r.getAgentName(), false).value());
        item.put("session_id", r.getSessionId());
        item.put("status", r.getStatus());
        item.put("start_time_ms", orZero(r.getStartTimeMs()));
        item.put("duration_ms", r.getDurationMs() == null ? 0.0 : r.getDurationMs());
        item.put("span_count", orZero(r.getSpanCount()));
        item.put("anomaly_count", orZero(r.getAnomalyCount()));
        String input = turn != null ? turn.getInputPreview() : properties.isCaptureContent()
                ? redactionService.redactString(r.getInputPreview(), properties.isRedactPii()).value() : null;
        item.put("input_preview", redactionService.turnPreview(input, TURN_LIST_CHARS));
        return item;
    }

    private Map<String, Object> toTraceSummaryMap(ObsTraceRow r, List<String> tools, ObsDetailRow turn) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("trace_id", r.getTraceId());
        m.put("root_span_name", redactionService.redactString(r.getRootSpanName(), false).value());
        m.put("service_name", redactionService.redactString(r.getServiceName(), false).value());
        m.put("agent_id", r.getAgentId());
        m.put("agent_name", redactionService.redactString(r.getAgentName(), false).value());
        m.put("session_id", r.getSessionId());
        m.put("run_id", r.getRunId());
        m.put("primary_model", redactionService.redactString(r.getPrimaryModel(), false).value());
        m.put("primary_provider", redactionService.redactString(r.getPrimaryProvider(), false).value());
        m.put("status", r.getStatus());
        m.put("start_time_ms", orZero(r.getStartTimeMs()));
        m.put("end_time_ms", orZero(r.getEndTimeMs()));
        m.put("duration_ms", r.getDurationMs() == null ? 0.0 : r.getDurationMs());
        m.put("span_count", orZero(r.getSpanCount()));
        m.put("llm_call_count", orZero(r.getLlmCallCount()));
        m.put("tool_call_count", orZero(r.getToolCallCount()));
        m.put("handoff_count", orZero(r.getHandoffCount()));
        m.put("error_count", orZero(r.getErrorCount()));
        m.put("input_tokens", orZero(r.getInputTokens()));
        m.put("output_tokens", orZero(r.getOutputTokens()));
        m.put("cache_read_tokens", orZero(r.getCacheReadTokens()));
        m.put("reasoning_tokens", orZero(r.getReasoningTokens()));
        m.put("total_tokens", orZero(r.getTotalTokens()));
        m.put("cost_usd", r.getCostUsd() == null ? 0.0 : r.getCostUsd());
        m.put("input_preview", turn != null ? turn.getInputPreview() : properties.isCaptureContent()
                ? redactionService.redactString(r.getInputPreview(), properties.isRedactPii()).value()
                : null);
        m.put("output_preview", turn != null ? turn.getOutputPreview() : properties.isCaptureContent()
                ? redactionService.redactString(r.getOutputPreview(), properties.isRedactPii()).value()
                : null);
        m.put("tool_names", tools.stream().map(t -> redactionService.redactString(t, false).value()).toList());
        m.put("anomaly_count", orZero(r.getAnomalyCount()));
        m.put("evaluation_count", orZero(r.getEvaluationCount()));
        m.put("avg_evaluation_score", r.getAvgEvaluationScore());
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractMetadata(Map<String, Object> fields) {
        if (fields != null && fields.get("metadata") instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) m);
        }
        return new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractAttributes(Map<String, Object> fields) {
        if (fields != null && fields.get("attributes") instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) m);
        }
        return new LinkedHashMap<>();
    }

    private static boolean contains(String haystack, String needle) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static long orZero(Long v) { return v == null ? 0L : v; }
    private static int orZero(Integer v) { return v == null ? 0 : v; }
}
