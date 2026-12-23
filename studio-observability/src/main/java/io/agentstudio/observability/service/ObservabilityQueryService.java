package io.agentstudio.observability.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
    private final ObsOrm orm;
    private final ObservabilityProperties properties;
    private final ObservabilityIngestService ingestService;
    private final RedactionService redactionService;

    public ObservabilityQueryService(
            ObsOrm orm,
            ObservabilityProperties properties,
            ObservabilityIngestService ingestService,
            RedactionService redactionService) {
        this.orm = orm;
        this.properties = properties;
        this.ingestService = ingestService;
        this.redactionService = redactionService;
    }

    public boolean isReady() {
        return orm.ready();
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
        RequestScope scope = RequestScope.current();
        int clampedLimit = Math.max(1, Math.min(limit, 200));
        int clampedOffset = Math.max(0, offset);

        return orm.withSession(session -> {
            ObsTraceMapper traceMapper = session.getMapper(ObsTraceMapper.class);
            ObsTraceToolMapper toolMapper = session.getMapper(ObsTraceToolMapper.class);

            LambdaQueryWrapper<ObsTraceRow> query = new LambdaQueryWrapper<ObsTraceRow>()
                    .eq(ObsTraceRow::getTenantId, scope.tenantId())
                    .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                    .orderByDesc(ObsTraceRow::getStartTimeMs, ObsTraceRow::getTraceId);

            if (status != null && !status.isBlank() && !"all".equals(status)) {
                query.eq(ObsTraceRow::getStatus, status);
            }
            if (serviceName != null && !serviceName.isBlank()) {
                query.eq(ObsTraceRow::getServiceName, serviceName);
            }
            if (agentId != null && !agentId.isBlank()) {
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

            List<ObsTraceRow> candidates = traceMapper.selectList(query);
            Map<String, List<String>> toolsByTrace = loadTraceTools(toolMapper, scope,
                    candidates.stream().map(ObsTraceRow::getTraceId).toList());

            String search = q == null ? "" : q.trim().toLowerCase(Locale.ROOT);
            List<ObsTraceRow> filtered = candidates;
            Map<String, ObsDetailRow> turns = new HashMap<>();
            if (!search.isEmpty()) {
                Set<String> matches = new HashSet<>();
                for (var row : candidates) {
                    if (matchesSearch(row, toolsByTrace.getOrDefault(row.getTraceId(), List.of()), search)) {
                        matches.add(row.getTraceId());
                    }
                }
                // Search the complete redacted fields but retain only short list excerpts.
                StudioTurns.read(session, scope, properties, redactionService, candidates, (id, turn) -> {
                    if (matches.contains(id) || contains(turn.getInputPreview(), search)
                            || contains(turn.getOutputPreview(), search)) {
                        matches.add(id);
                        turns.put(id, excerpt(turn));
                    }
                });
                filtered = candidates.stream().filter(row -> matches.contains(row.getTraceId())).toList();
            }

            int total = filtered.size();
            List<Map<String, Object>> items = new ArrayList<>();
            if (clampedOffset < total) {
                int end = Math.min(total, clampedOffset + clampedLimit);
                List<ObsTraceRow> page = filtered.subList(clampedOffset, end);
                if (search.isEmpty()) {
                    StudioTurns.read(session, scope, properties, redactionService, page,
                            (id, turn) -> turns.put(id, excerpt(turn)));
                }
                for (ObsTraceRow row : page) {
                    items.add(toTraceSummaryMap(row, toolsByTrace.getOrDefault(row.getTraceId(), List.of()),
                            turns.get(row.getTraceId())));
                }
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("items", items);
            resp.put("total", total);
            resp.put("limit", clampedLimit);
            resp.put("offset", clampedOffset);
            return resp;
        });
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
            ObsSpanStatRow hit = session.getMapper(ObsSpanStatMapper.class).selectOne(
                    new LambdaQueryWrapper<ObsSpanStatRow>()
                            .eq(ObsSpanStatRow::getTenantId, scope.tenantId())
                            .eq(ObsSpanStatRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsSpanStatRow::getRunId, validRunId)
                            .orderByDesc(ObsSpanStatRow::getStartTimeMs, ObsSpanStatRow::getTraceId)
                            .last("LIMIT 1"));
            if (hit == null) {
                return null;
            }
            return buildTraceDetail(session, scope, hit.getTraceId());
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
            List<ObsDetailRow> rows = detailMapper.selectList(
                    new LambdaQueryWrapper<ObsDetailRow>()
                            .eq(ObsDetailRow::getTenantId, scope.tenantId())
                            .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsDetailRow::getTraceId, validTrace)
                            .in(ObsDetailRow::getRowKind, List.of("log", "metric"))
                            .gt(ObsDetailRow::getId, afterId)
                            .orderByAsc(ObsDetailRow::getId)
                            .last("LIMIT " + limit));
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
                    .orderByDesc(ObsAnomalyRow::getDetectedAtMs, ObsAnomalyRow::getId)
                    .last("LIMIT " + clamped);
            if (severity != null && !severity.isBlank() && !"all".equals(severity)) {
                q.eq(ObsAnomalyRow::getSeverity, severity);
            }
            List<ObsAnomalyRow> rows = session.getMapper(ObsAnomalyMapper.class).selectList(q);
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
                    .orderByDesc(ObsEvaluationRow::getCreatedAtMs, ObsEvaluationRow::getId)
                    .last("LIMIT " + clamped);
            if (traceId != null && !traceId.isBlank()) {
                q.eq(ObsEvaluationRow::getTraceId, traceId);
            }
            if (experimentId != null && !experimentId.isBlank()) {
                q.eq(ObsEvaluationRow::getExperimentId, experimentId);
            }
            List<ObsEvaluationRow> rows = session.getMapper(ObsEvaluationMapper.class).selectList(q);
            List<EvaluationData> items = materializeEvaluations(session, scope, rows);
            return Map.of("items", items.stream().map(EvaluationData::toApiMap).toList());
        });
    }

    @Transactional(readOnly = true)
    public Map<String, Object> pipelineStatus() {
        RequestScope scope = RequestScope.current();
        return orm.withSession(session -> {
            List<Map<String, Object>> svcRows = session.getMapper(ObsTraceMapper.class)
                    .activeServices(scope.tenantId(), scope.workspaceId());
            Map<String, Long> activeServices = new LinkedHashMap<>();
            long total = 0L;
            for (Map<String, Object> r : svcRows) {
                String svc = strVal(r, "service_name");
                long cnt = longVal(r, "calls");
                if (svc != null) {
                    activeServices.put(svc, cnt);
                    total += cnt;
                }
            }
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("mode", "structured_otlp_push");
            status.put("runtime", "java-spring-boot-mybatis-plus");
            status.put("log_scraping_enabled", false);
            status.put("supported_protocols", List.of(
                    "otlp/http+json (/v1/traces, /v1/metrics, /v1/logs)",
                    "direct_structured_spans (/v1/spans)",
                    "studio_middleware_push (/v1/ingest/studio-events)"));
            status.put("total_traces", total);
            status.put("active_services", activeServices);
            status.put("capture_content", properties.isCaptureContent());
            status.put("redact_pii", properties.isRedactPii());
            return status;
        });
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getOverviewMetrics() {
        RequestScope scope = RequestScope.current();
        return orm.withSession(session -> {
            ObsTraceMapper traceMapper = session.getMapper(ObsTraceMapper.class);
            ObsAnomalyMapper anomalyMapper = session.getMapper(ObsAnomalyMapper.class);
            ObsEvaluationMapper evalMapper = session.getMapper(ObsEvaluationMapper.class);
            ObsSpanStatMapper statMapper = session.getMapper(ObsSpanStatMapper.class);

            List<ObsTraceRow> traces = traceMapper.selectList(
                    new LambdaQueryWrapper<ObsTraceRow>()
                            .eq(ObsTraceRow::getTenantId, scope.tenantId())
                            .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId()));

            int count = traces.size();
            long totalSpans = 0, totalLlms = 0, totalTools = 0, errorTraces = 0;
            long inTok = 0, outTok = 0, cacheTok = 0, reasTok = 0, totTok = 0;
            double totalCost = 0.0, totalDuration = 0.0;
            List<Double> durations = new ArrayList<>(count);
            Map<LocalDate, DailyBucket> dailyMap = new TreeMap<>();

            for (ObsTraceRow t : traces) {
                totalSpans += orZero(t.getSpanCount());
                totalLlms += orZero(t.getLlmCallCount());
                totalTools += orZero(t.getToolCallCount());
                if ("error".equals(t.getStatus())) errorTraces++;
                inTok += orZero(t.getInputTokens());
                outTok += orZero(t.getOutputTokens());
                cacheTok += orZero(t.getCacheReadTokens());
                reasTok += orZero(t.getReasoningTokens());
                totTok += orZero(t.getTotalTokens());
                double c = t.getCostUsd() == null ? 0.0 : t.getCostUsd();
                double d = t.getDurationMs() == null ? 0.0 : t.getDurationMs();
                totalCost += c;
                totalDuration += d;
                durations.add(d);

                LocalDate day = Instant.ofEpochMilli(orZero(t.getStartTimeMs())).atZone(ZoneOffset.UTC).toLocalDate();
                DailyBucket bucket = dailyMap.computeIfAbsent(day, k -> new DailyBucket());
                bucket.traces++;
                if ("error".equals(t.getStatus())) bucket.errors++;
                bucket.totalTokens += orZero(t.getTotalTokens());
                bucket.costUsd += c;
            }
            durations.sort(Double::compareTo);

            Map<String, Object> latency = new LinkedHashMap<>();
            latency.put("p50", percentile(durations, 50));
            latency.put("p95", percentile(durations, 95));
            latency.put("p99", percentile(durations, 99));
            latency.put("avg", count == 0 ? 0.0 : round2(totalDuration / count));

            Map<String, Object> tokens = new LinkedHashMap<>();
            tokens.put("input", inTok);
            tokens.put("output", outTok);
            tokens.put("cache_read", cacheTok);
            tokens.put("reasoning", reasTok);
            tokens.put("total", totTok);

            List<ObsAnomalyRow> anomalyRows = anomalyMapper.selectList(
                    new LambdaQueryWrapper<ObsAnomalyRow>()
                            .eq(ObsAnomalyRow::getTenantId, scope.tenantId())
                            .eq(ObsAnomalyRow::getWorkspaceId, scope.workspaceId()));
            long crit = anomalyRows.stream().filter(a -> "critical".equals(a.getSeverity())).count();
            long warn = anomalyRows.stream().filter(a -> "warning".equals(a.getSeverity())).count();
            long info = anomalyRows.stream().filter(a -> "info".equals(a.getSeverity())).count();
            Map<String, Object> anomaliesSummary = new LinkedHashMap<>();
            anomaliesSummary.put("critical", crit);
            anomaliesSummary.put("warning", warn);
            anomaliesSummary.put("info", info);
            anomaliesSummary.put("total", anomalyRows.size());

            List<ObsEvaluationRow> evalRows = evalMapper.selectList(
                    new LambdaQueryWrapper<ObsEvaluationRow>()
                            .eq(ObsEvaluationRow::getTenantId, scope.tenantId())
                            .eq(ObsEvaluationRow::getWorkspaceId, scope.workspaceId()));
            Double avgScore = null;
            Double passRate = null;
            double scoreSum = 0.0;
            int scoreCnt = 0, passSum = 0, passCnt = 0;
            for (ObsEvaluationRow e : evalRows) {
                if (e.getScoreValue() != null) {
                    scoreSum += e.getScoreValue();
                    scoreCnt++;
                }
                if (e.getPassed() != null) {
                    passSum += e.getPassed() != 0 ? 1 : 0;
                    passCnt++;
                }
            }
            if (scoreCnt > 0) avgScore = round4(scoreSum / scoreCnt);
            if (passCnt > 0) passRate = round4((double) passSum / passCnt);
            Map<String, Object> evalSummary = new LinkedHashMap<>();
            evalSummary.put("total", evalRows.size());
            evalSummary.put("avg_score", avgScore);
            evalSummary.put("pass_rate", passRate);

            List<Map<String, Object>> models = statMapper.modelBreakdown(scope.tenantId(), scope.workspaceId()).stream()
                    .map(r -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("model", strVal(r, "model"));
                        m.put("provider", strVal(r, "provider"));
                        m.put("calls", longVal(r, "calls"));
                        m.put("input_tokens", longVal(r, "input_tokens"));
                        m.put("output_tokens", longVal(r, "output_tokens"));
                        m.put("cache_read_tokens", longVal(r, "cache_read_tokens"));
                        m.put("reasoning_tokens", longVal(r, "reasoning_tokens"));
                        m.put("total_tokens", longVal(r, "total_tokens"));
                        m.put("cost_usd", round6(dblVal(r, "cost_usd")));
                        m.put("avg_latency_ms", round2(dblVal(r, "avg_latency_ms")));
                        return m;
                    }).toList();

            List<Map<String, Object>> tools = statMapper.toolBreakdown(scope.tenantId(), scope.workspaceId()).stream()
                    .map(r -> {
                        long calls = longVal(r, "calls");
                        long errs = longVal(r, "errors");
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("tool_name", strVal(r, "tool_name"));
                        m.put("calls", calls);
                        m.put("errors", errs);
                        m.put("error_rate", calls == 0 ? 0.0 : round4((double) errs / calls));
                        m.put("avg_latency_ms", round2(dblVal(r, "avg_latency_ms")));
                        return m;
                    }).toList();

            List<Map<String, Object>> daily = dailyMap.entrySet().stream().map(e -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("day", e.getKey().toString());
                m.put("traces", e.getValue().traces);
                m.put("errors", e.getValue().errors);
                m.put("total_tokens", e.getValue().totalTokens);
                m.put("cost_usd", round6(e.getValue().costUsd));
                return m;
            }).toList();

            Map<String, Object> overview = new LinkedHashMap<>();
            overview.put("generated_at_ms", System.currentTimeMillis());
            overview.put("total_traces", count);
            overview.put("total_spans", totalSpans);
            overview.put("total_llm_calls", totalLlms);
            overview.put("total_tool_calls", totalTools);
            overview.put("error_traces", errorTraces);
            overview.put("error_rate", count == 0 ? 0.0 : round4((double) errorTraces / count));
            overview.put("latency_ms", latency);
            overview.put("tokens", tokens);
            overview.put("total_cost_usd", round6(totalCost));
            overview.put("anomalies", anomaliesSummary);
            overview.put("evaluations", evalSummary);
            overview.put("models", models);
            overview.put("tools", tools);
            overview.put("daily_series", daily);
            return redactionService.redactMap(overview, false).value();
        });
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
        List<ObsTraceToolRow> rows = toolMapper.selectList(
                new LambdaQueryWrapper<ObsTraceToolRow>()
                        .eq(ObsTraceToolRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceToolRow::getWorkspaceId, scope.workspaceId())
                        .in(ObsTraceToolRow::getTraceId, traceIds)
                        .orderByAsc(ObsTraceToolRow::getTraceId, ObsTraceToolRow::getOrdinalNo));
        for (ObsTraceToolRow r : rows) {
            out.computeIfAbsent(r.getTraceId(), k -> new ArrayList<>()).add(r.getToolName());
        }
        return out;
    }

    private ObsDetailRow excerpt(ObsDetailRow turn) {
        turn.setInputPreview(redactionService.turnPreview(turn.getInputPreview(), TURN_LIST_CHARS));
        turn.setOutputPreview(redactionService.turnPreview(turn.getOutputPreview(), TURN_LIST_CHARS));
        return turn;
    }

    private boolean matchesSearch(ObsTraceRow row, List<String> tools, String needle) {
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

    private static double percentile(List<Double> sorted, int p) {
        if (sorted.isEmpty()) return 0.0;
        int n = sorted.size();
        double idx = ((n - 1) * p) / 100.0;
        int low = (int) Math.floor(idx);
        int high = Math.min(n - 1, low + 1);
        double frac = idx - low;
        return round2(sorted.get(low) + (sorted.get(high) - sorted.get(low)) * frac);
    }

    private static String strVal(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key) && e.getValue() != null) {
                return String.valueOf(e.getValue());
            }
        }
        return null;
    }

    private static long longVal(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key) && e.getValue() instanceof Number n) {
                return n.longValue();
            }
        }
        return 0L;
    }

    private static double dblVal(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey().equalsIgnoreCase(key) && e.getValue() instanceof Number n) {
                return n.doubleValue();
            }
        }
        return 0.0;
    }

    private static long orZero(Long v) { return v == null ? 0L : v; }
    private static int orZero(Integer v) { return v == null ? 0 : v; }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round4(double v) { return Math.round(v * 10_000.0) / 10_000.0; }
    private static double round6(double v) { return Math.round(v * 1_000_000.0) / 1_000_000.0; }

    private static final class DailyBucket {
        int traces;
        int errors;
        long totalTokens;
        double costUsd;
    }
}
