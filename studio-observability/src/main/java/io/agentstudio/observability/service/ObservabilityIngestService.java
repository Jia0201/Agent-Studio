package io.agentstudio.observability.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.AnomalyData;
import io.agentstudio.observability.model.ObsDomainModels.EvaluationData;
import io.agentstudio.observability.model.ObsDomainModels.LogSignalData;
import io.agentstudio.observability.model.ObsDomainModels.MetricSignalData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.model.ObsDomainModels.SpanEvent;
import io.agentstudio.observability.persistence.DetailSharding;
import io.agentstudio.observability.persistence.FieldTreeCodec;
import io.agentstudio.observability.persistence.ObsEntities.ObsAnomalyRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsDetailRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsEvaluationRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsSpanStatRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceKeyRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsTraceToolRow;
import io.agentstudio.observability.persistence.ObsMappers.ObsAnomalyMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsDetailMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsEvaluationMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsSpanStatMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceKeyMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceToolMapper;
import io.agentstudio.observability.persistence.ObservabilityOrmConfig.ObsOrm;
import io.agentstudio.observability.persistence.SnowflakeIdGenerator;
import io.agentstudio.observability.security.RequestScope;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Atomic, workspace-scoped telemetry write pipeline backed by MyBatis-Plus ORM.
 * Writes spans, logs, metrics, evaluations, and derived anomalies into the backend's
 * observation schema (obs_trace_key, obs_trace, obs_trace_tool, obs_span_stat,
 * obs_evaluation, obs_anomaly, and sharded obs_detail_00..obs_detail_99).
 */
@Service
public class ObservabilityIngestService {
    private static final Map<String, Set<String>> WINDOW_ENGINES = Map.of(
            "official_run_window", Set.of("agentscope-service-java-2.0.4", "agentscope-service-java-2.0.5"),
            "gateway_run_window", Set.of("agentscope-service-java-2.0.5", "pi-agent-java-0.1.0",
                    "pi-coding-agent-1.10.0", "google-adk-java-1.16.0"));
    private static final Set<String> SAFE_RUN_STATUSES = Set.of("succeeded", "failed", "cancelled");

    private final ObsOrm orm;
    private final SnowflakeIdGenerator idGenerator;
    private final ObservabilityProperties properties;
    private final RedactionService redactionService;
    private final AnomalyDetector anomalyDetector;
    private final AlertService alertService;

    public ObservabilityIngestService(
            ObsOrm orm,
            SnowflakeIdGenerator idGenerator,
            ObservabilityProperties properties,
            RedactionService redactionService,
            AnomalyDetector anomalyDetector,
            AlertService alertService) {
        this.orm = orm;
        this.idGenerator = idGenerator;
        this.properties = properties;
        this.redactionService = redactionService;
        this.anomalyDetector = anomalyDetector;
        this.alertService = alertService;
    }

    @Transactional
    public int ingest(
            List<SpanData> spans,
            List<EvaluationData> evaluations,
            List<LogSignalData> logs,
            List<MetricSignalData> metrics) {
        RequestScope scope = RequestScope.current();
        List<SpanData> safeSpans = spans == null ? List.of() : spans;
        List<EvaluationData> safeEvals = evaluations == null ? List.of() : evaluations;
        List<LogSignalData> safeLogs = logs == null ? List.of() : logs;
        List<MetricSignalData> safeMetrics = metrics == null ? List.of() : metrics;

        for (SpanData span : safeSpans) {
            StudioTurns.prepare(span, safeSpans.size(), scope, properties, redactionService);
            sanitizeSpan(span);
        }
        for (EvaluationData eval : safeEvals) {
            sanitizeEvaluation(eval);
        }
        for (LogSignalData log : safeLogs) {
            sanitizeLog(log);
        }
        for (MetricSignalData metric : safeMetrics) {
            sanitizeMetric(metric, true);
        }

        Map<String, Map<String, SpanData>> spansByTrace = new LinkedHashMap<>();
        for (SpanData span : safeSpans) {
            String tid = DetailSharding.validateObservationId(span.traceId);
            String sid = DetailSharding.validateObservationId(span.spanId);
            Map<String, SpanData> batch = spansByTrace.computeIfAbsent(tid, k -> new LinkedHashMap<>());
            SpanData existing = batch.get(sid);
            if (existing == null || supersedes(span, existing)) {
                batch.put(sid, span);
            }
        }

        Map<String, Map<String, EvaluationData>> evalsByTrace = new LinkedHashMap<>();
        for (EvaluationData ev : safeEvals) {
            String tid = DetailSharding.validateObservationId(ev.traceId);
            String eid = DetailSharding.validateObservationId(ev.id);
            evalsByTrace.computeIfAbsent(tid, k -> new LinkedHashMap<>()).put(eid, ev);
        }

        Set<String> traceIds = new TreeSet<>();
        traceIds.addAll(spansByTrace.keySet());
        traceIds.addAll(evalsByTrace.keySet());

        return orm.withSession(session -> {
            List<AnomalyData> newlyDetected = new ArrayList<>();
            ObsTraceKeyMapper keyMapper = session.getMapper(ObsTraceKeyMapper.class);

            for (String traceId : traceIds) {
                ensureTraceKey(keyMapper, scope, traceId);
                String shardTable = DetailSharding.tableForTrace(scope.tenantId(), scope.workspaceId(), traceId);

                Map<String, SpanData> incomingSpans = spansByTrace.getOrDefault(traceId, Map.of());
                Map<String, EvaluationData> incomingEvals = evalsByTrace.getOrDefault(traceId, Map.of());

                Map<String, OwnerSpan> currentSpans = loadTraceSpans(session, scope, shardTable, traceId);
                ObsDetailRow turn = incomingSpans.isEmpty() || currentSpans.isEmpty() ? null
                        : DetailSharding.withShard(shardTable, () ->
                                StudioTurns.binding(session.getMapper(ObsDetailMapper.class), scope, traceId));
                boolean spansChanged = writeSpans(session, scope, shardTable, traceId, incomingSpans, currentSpans, turn);

                if (!spansChanged && incomingEvals.isEmpty()) {
                    continue;
                }

                List<ObsEvaluationRow> allEvalRows = upsertEvaluations(session, scope, shardTable, traceId, incomingEvals);
                if (!spansChanged) {
                    updateTraceEvalStats(session, scope, traceId, allEvalRows);
                    continue;
                }

                List<SpanData> allSpans = currentSpans.values().stream().map(OwnerSpan::span).toList();
                List<AnomalyData> detected = anomalyDetector.detect(traceId, allSpans, properties);
                List<AnomalyData> addedAnomalies = replaceAnomalies(session, scope, shardTable, traceId, detected);
                newlyDetected.addAll(addedAnomalies);
                boolean platformTurn = turn != null || incomingSpans.values().stream().anyMatch(StudioTurns::present);
                refreshTraceSummary(session, scope, traceId, allSpans, allEvalRows, detected, platformTurn);
            }

            persistLogs(session, scope, safeLogs);
            persistMetrics(session, scope, safeMetrics);

            if (!newlyDetected.isEmpty()) {
                alertService.onAnomaliesInSession(session, scope, newlyDetected);
            }
            return newlyDetected.size();
        });
    }

    public void sanitizeSpan(SpanData span) {
        int hits = 0;
        var rName = redactionService.redactString(span.name, false);
        span.name = rName.value();
        hits += rName.hits();

        var rOp = redactionService.redactString(span.operationName, false);
        span.operationName = rOp.value();
        hits += rOp.hits();

        var rSvc = redactionService.redactString(span.serviceName, false);
        span.serviceName = rSvc.value();
        hits += rSvc.hits();

        var rAgent = redactionService.redactString(span.agentName, false);
        span.agentName = rAgent.value();
        hits += rAgent.hits();

        var rModel = redactionService.redactString(span.model, false);
        span.model = rModel.value();
        hits += rModel.hits();

        var rProv = redactionService.redactString(span.provider, false);
        span.provider = rProv.value();
        hits += rProv.hits();

        var rTool = redactionService.redactString(span.toolName, false);
        span.toolName = rTool.value();
        hits += rTool.hits();

        if (span.attributes != null) {
            span.attributes.remove("studio.configuration");
        }

        if (!properties.isCaptureContent() || StudioTurns.present(span)) {
            span.inputPreview = null;
            span.outputPreview = null;
            span.reasoningPreview = null;
            span.statusMessage = null;
            span.attributes = extractSafeWindowEvidence(span);
            span.openinferenceAttributes = new LinkedHashMap<>();
            if (span.events != null) {
                for (SpanEvent ev : span.events) {
                    ev.attributes = new LinkedHashMap<>();
                }
            }
        } else {
            var rIn = redactionService.boundedPreview(span.inputPreview, properties.getMaxPayloadChars(), properties.isRedactPii());
            span.inputPreview = rIn.value();
            hits += rIn.hits();

            var rOut = redactionService.boundedPreview(span.outputPreview, properties.getMaxPayloadChars(), properties.isRedactPii());
            span.outputPreview = rOut.value();
            hits += rOut.hits();

            var rReas = redactionService.boundedPreview(span.reasoningPreview, properties.getMaxPayloadChars(), properties.isRedactPii());
            span.reasoningPreview = rReas.value();
            hits += rReas.hits();

            var rMsg = redactionService.boundedPreview(span.statusMessage, properties.getMaxPayloadChars(), properties.isRedactPii());
            span.statusMessage = rMsg.value();
            hits += rMsg.hits();

            var rAttrs = redactionService.redactMap(span.attributes, properties.isRedactPii());
            span.attributes = rAttrs.value();
            hits += rAttrs.hits();

            var rOi = redactionService.redactMap(span.openinferenceAttributes, properties.isRedactPii());
            span.openinferenceAttributes = rOi.value();
            hits += rOi.hits();

            if (span.events != null) {
                for (SpanEvent ev : span.events) {
                    var rEvName = redactionService.redactString(ev.name, false);
                    ev.name = rEvName.value();
                    hits += rEvName.hits();
                    var rEvAttrs = redactionService.redactMap(ev.attributes, properties.isRedactPii());
                    ev.attributes = rEvAttrs.value();
                    hits += rEvAttrs.hits();
                }
            }
        }
        span.redactedFields += hits;
    }

    public void sanitizeEvaluation(EvaluationData ev) {
        ev.name = redactionService.redactString(ev.name, false).value();
        if (!properties.isCaptureContent()) {
            ev.explanation = null;
            ev.scoreLabel = null;
            ev.metadata = new LinkedHashMap<>();
        } else {
            ev.explanation = redactionService.boundedPreview(ev.explanation, properties.getMaxPayloadChars(), properties.isRedactPii()).value();
            ev.scoreLabel = redactionService.redactString(ev.scoreLabel, properties.isRedactPii()).value();
            ev.metadata = redactionService.redactMap(ev.metadata, properties.isRedactPii()).value();
        }
    }

    public void sanitizeLog(LogSignalData log) {
        log.eventName = redactionService.redactString(log.eventName, false).value();
        log.severity = redactionService.redactString(log.severity, false).value();
        log.serviceName = redactionService.redactString(log.serviceName, false).value();
        if (!properties.isCaptureContent()) {
            log.body = "";
            log.attributes = new LinkedHashMap<>();
        } else {
            String cleanBody = redactionService.boundedPreview(log.body, properties.getMaxPayloadChars(), properties.isRedactPii()).value();
            log.body = cleanBody == null ? "" : cleanBody;
            log.attributes = redactionService.redactMap(log.attributes, properties.isRedactPii()).value();
        }
    }

    public void sanitizeMetric(MetricSignalData metric, boolean writing) {
        metric.name = redactionService.redactString(metric.name, false).value();
        metric.unit = redactionService.redactString(metric.unit, false).value();
        metric.serviceName = redactionService.redactString(metric.serviceName, false).value();

        Map<String, Object> original = metric.attributes == null ? Map.of() : metric.attributes;
        Map<String, Object> attrs = properties.isCaptureContent() ? new LinkedHashMap<>(original) : new LinkedHashMap<>();
        for (String key : DetailSharding.METRIC_TRACE_KEYS) {
            attrs.remove(key);
        }
        attrs = redactionService.redactMap(attrs, properties.isRedactPii()).value();
        try {
            String tid = DetailSharding.extractMetricTrace(original);
            if (tid != null) {
                attrs.put("trace_id", tid);
            }
        } catch (IllegalArgumentException ex) {
            if (writing) {
                throw new IllegalArgumentException("INVALID_METRIC_TRACE_ID");
            }
        }
        metric.attributes = attrs;
    }

    static Map<String, Object> extractSafeWindowEvidence(SpanData span) {
        Map<String, Object> attrs = span.attributes == null ? Map.of() : span.attributes;
        if (!"agent".equals(span.kind)
                || (span.parentSpanId != null && !span.parentSpanId.isEmpty())
                || !"studio-agent-java".equals(span.serviceName)
                || !(attrs.get("studio.observation_source") instanceof String source)
                || !(attrs.get("studio.engine") instanceof String engine)
                || !WINDOW_ENGINES.getOrDefault(source, Set.of()).contains(engine)
                || !Boolean.FALSE.equals(attrs.get("studio.usage_captured"))
                || !(attrs.get("studio.run_status") instanceof String status)
                || !SAFE_RUN_STATUSES.contains(status)) {
            return new LinkedHashMap<>();
        }
        Object rev = attrs.get("studio.configuration_revision");
        if (!(rev instanceof String revStr) || !revStr.matches("^[1-9][0-9]{0,18}$")) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        safe.put("studio.observation_source", attrs.get("studio.observation_source"));
        safe.put("studio.usage_captured", false);
        safe.put("studio.run_status", attrs.get("studio.run_status"));
        safe.put("studio.engine", attrs.get("studio.engine"));
        safe.put("studio.configuration_revision", revStr);
        Object attempt = attrs.get("studio.attempt_id");
        if (attempt instanceof String a && a.matches("^[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}$")) {
            safe.put("studio.attempt_id", a);
        }
        for (String seqKey : List.of("studio.start_sequence", "studio.end_sequence")) {
            Object seq = attrs.get(seqKey);
            if (seq instanceof Number n && n.longValue() > 0) {
                safe.put(seqKey, n.longValue());
            }
        }
        return safe;
    }

    private void ensureTraceKey(ObsTraceKeyMapper keyMapper, RequestScope scope, String traceId) {
        ObsTraceKeyRow existing = keyMapper.selectOne(
                new LambdaQueryWrapper<ObsTraceKeyRow>()
                        .eq(ObsTraceKeyRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceKeyRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceKeyRow::getTraceId, traceId)
                        .last("FOR UPDATE"));
        if (existing == null) {
            ObsTraceKeyRow row = new ObsTraceKeyRow();
            row.setId(idGenerator.nextId());
            row.setTenantId(scope.tenantId());
            row.setWorkspaceId(scope.workspaceId());
            row.setTraceId(traceId);
            keyMapper.insert(row);
        }
    }

    private Map<String, OwnerSpan> loadTraceSpans(SqlSession session, RequestScope scope, String shardTable, String traceId) {
        return DetailSharding.withShard(shardTable, () -> {
            ObsDetailMapper detailMapper = session.getMapper(ObsDetailMapper.class);
            List<ObsDetailRow> spanRows = detailMapper.selectList(
                    new LambdaQueryWrapper<ObsDetailRow>()
                            .eq(ObsDetailRow::getTenantId, scope.tenantId())
                            .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsDetailRow::getTraceId, traceId)
                            .eq(ObsDetailRow::getRowKind, "span")
                            .orderByAsc(ObsDetailRow::getStartTimeMs, ObsDetailRow::getSpanId)
                            .last("FOR UPDATE"));
            Map<Long, Map<String, Object>> fieldsByOwner = loadFields(detailMapper, scope,
                    spanRows.stream().map(ObsDetailRow::getId).toList());
            Map<String, OwnerSpan> map = new LinkedHashMap<>();
            for (ObsDetailRow r : spanRows) {
                SpanData span = toSpanData(r, fieldsByOwner.getOrDefault(r.getId(), Map.of()));
                map.put(span.spanId, new OwnerSpan(r.getId(), span));
            }
            return map;
        });
    }

    private static boolean sameRoot(SpanData previous, SpanData next) {
        return next.spanId.equals(previous.spanId) && next.sessionId.equals(previous.sessionId)
                && next.runId.equals(previous.runId) && next.agentId.equals(previous.agentId)
                && next.serviceName.equals(previous.serviceName) && next.kind.equals(previous.kind)
                && next.name.equals(previous.name) && (previous.parentSpanId == null || previous.parentSpanId.isEmpty());
    }

    private static void checkChild(ObsDetailRow turn, Map<String, OwnerSpan> current, SpanData child) {
        OwnerSpan previous = current.get(child.spanId);
        if (turn.getSpanId().equals(child.spanId) || child.parentSpanId == null
                || !current.containsKey(child.parentSpanId)
                || (previous != null && !child.parentSpanId.equals(previous.span().parentSpanId))
                || (child.sessionId != null && !turn.getSessionId().equals(child.sessionId))
                || (child.runId != null && !turn.getRunId().equals(child.runId))) {
            throw new IllegalArgumentException("TURN_TRACE_CONFLICT");
        }
    }

    private boolean writeSpans(
            SqlSession session,
            RequestScope scope,
            String shardTable,
            String traceId,
            Map<String, SpanData> incoming,
            Map<String, OwnerSpan> current,
            ObsDetailRow turn) {
        if (incoming.isEmpty()) {
            return false;
        }
        return DetailSharding.withShard(shardTable, () -> {
            ObsDetailMapper detailMapper = session.getMapper(ObsDetailMapper.class);
            ObsSpanStatMapper statMapper = session.getMapper(ObsSpanStatMapper.class);
            boolean changed = false;
            if (turn != null) {
                OwnerSpan root = current.get(turn.getSpanId());
                if (root == null || !turn.getOwnerId().equals(root.ownerId())) {
                    throw new IllegalArgumentException("TURN_TRACE_CONFLICT");
                }
                // Check the whole batch against already persisted parents before any replacement.
                for (SpanData span : incoming.values()) {
                    if (StudioTurns.present(span)) {
                        if (!sameRoot(root.span(), span)) throw new IllegalArgumentException("TURN_TRACE_CONFLICT");
                        // A completed, verified turn is immutable, including on signed delivery retries.
                        return false;
                    }
                    checkChild(turn, current, span);
                }
            }

            for (Map.Entry<String, SpanData> entry : incoming.entrySet()) {
                String sid = entry.getKey();
                SpanData span = entry.getValue();
                OwnerSpan prev = current.get(sid);
                if (StudioTurns.present(span) && !current.isEmpty()
                        && (current.size() != 1 || prev == null || !sameRoot(prev.span(), span))) {
                    throw new IllegalArgumentException("TURN_TRACE_CONFLICT");
                }
                long ownerId;
                if (prev != null) {
                    if (!supersedes(span, prev.span())) {
                        continue;
                    }
                    ownerId = prev.ownerId();
                    detailMapper.delete(new LambdaQueryWrapper<ObsDetailRow>()
                            .eq(ObsDetailRow::getTenantId, scope.tenantId())
                            .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsDetailRow::getTraceId, traceId)
                            .and(w -> w.eq(ObsDetailRow::getId, ownerId).or().eq(ObsDetailRow::getOwnerId, ownerId)));
                    statMapper.delete(new LambdaQueryWrapper<ObsSpanStatRow>()
                            .eq(ObsSpanStatRow::getTenantId, scope.tenantId())
                            .eq(ObsSpanStatRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsSpanStatRow::getTraceId, traceId)
                            .eq(ObsSpanStatRow::getId, ownerId));
                } else {
                    ownerId = idGenerator.nextId();
                }

                current.put(sid, new OwnerSpan(ownerId, span));
                detailMapper.insert(toSpanDetailRow(scope, ownerId, span));
                if (StudioTurns.present(span)) {
                    detailMapper.insert(StudioTurns.row(scope, idGenerator.nextId(), ownerId, span));
                }
                statMapper.insert(toSpanStatRow(scope, ownerId, span));

                Map<String, Object> nested = new LinkedHashMap<>();
                nested.put("attributes", span.attributes);
                nested.put("openinference_attributes", span.openinferenceAttributes);
                nested.put("events", span.events.stream().map(SpanEvent::toMap).toList());
                for (ObsDetailRow fieldRow : FieldTreeCodec.flatten(scope.tenantId(), scope.workspaceId(), traceId, ownerId, nested, idGenerator)) {
                    detailMapper.insert(fieldRow);
                }
                changed = true;
            }
            return changed;
        });
    }

    private List<ObsEvaluationRow> upsertEvaluations(
            SqlSession session,
            RequestScope scope,
            String shardTable,
            String traceId,
            Map<String, EvaluationData> incoming) {
        ObsEvaluationMapper evalMapper = session.getMapper(ObsEvaluationMapper.class);
        List<ObsEvaluationRow> existing = evalMapper.selectList(
                new LambdaQueryWrapper<ObsEvaluationRow>()
                        .eq(ObsEvaluationRow::getTenantId, scope.tenantId())
                        .eq(ObsEvaluationRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsEvaluationRow::getTraceId, traceId));
        Map<String, ObsEvaluationRow> byRecordId = new LinkedHashMap<>();
        for (ObsEvaluationRow r : existing) {
            byRecordId.put(r.getRecordId(), r);
        }

        if (!incoming.isEmpty()) {
            DetailSharding.runWithShard(shardTable, () -> {
                ObsDetailMapper detailMapper = session.getMapper(ObsDetailMapper.class);
                for (Map.Entry<String, EvaluationData> entry : incoming.entrySet()) {
                    String recId = entry.getKey();
                    EvaluationData ev = entry.getValue();
                    ObsEvaluationRow old = byRecordId.get(recId);
                    long ownerId = old != null ? old.getId() : idGenerator.nextId();
                    if (old != null) {
                        detailMapper.delete(new LambdaQueryWrapper<ObsDetailRow>()
                                .eq(ObsDetailRow::getTenantId, scope.tenantId())
                                .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                                .eq(ObsDetailRow::getTraceId, traceId)
                                .eq(ObsDetailRow::getOwnerId, ownerId));
                        evalMapper.deleteById(ownerId);
                    }
                    ObsEvaluationRow row = new ObsEvaluationRow();
                    row.setId(ownerId);
                    row.setTenantId(scope.tenantId());
                    row.setWorkspaceId(scope.workspaceId());
                    row.setRecordId(recId);
                    row.setTraceId(traceId);
                    row.setSpanId(ev.spanId);
                    row.setRunId(ev.runId);
                    row.setResponseId(ev.responseId);
                    row.setName(ev.name);
                    row.setScoreValue(ev.scoreValue);
                    row.setScoreLabel(ev.scoreLabel);
                    row.setPassed(ev.passed == null ? null : (ev.passed ? 1 : 0));
                    row.setExplanation(ev.explanation);
                    row.setEvaluatorType(ev.evaluatorType == null ? "code" : ev.evaluatorType);
                    row.setExperimentId(ev.experimentId);
                    row.setCreatedAtMs(ev.createdAtMs);
                    evalMapper.insert(row);
                    byRecordId.put(recId, row);

                    if (ev.metadata != null && !ev.metadata.isEmpty()) {
                        for (ObsDetailRow fieldRow : FieldTreeCodec.flatten(
                                scope.tenantId(), scope.workspaceId(), traceId, ownerId,
                                Map.of("metadata", ev.metadata), idGenerator)) {
                            detailMapper.insert(fieldRow);
                        }
                    }
                }
            });
        }
        return new ArrayList<>(byRecordId.values());
    }

    private List<AnomalyData> replaceAnomalies(
            SqlSession session,
            RequestScope scope,
            String shardTable,
            String traceId,
            List<AnomalyData> detected) {
        ObsAnomalyMapper anomalyMapper = session.getMapper(ObsAnomalyMapper.class);
        List<ObsAnomalyRow> oldRows = anomalyMapper.selectList(
                new LambdaQueryWrapper<ObsAnomalyRow>()
                        .eq(ObsAnomalyRow::getTenantId, scope.tenantId())
                        .eq(ObsAnomalyRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsAnomalyRow::getTraceId, traceId));
        Map<String, ObsAnomalyRow> oldByRecordId = new HashMap<>();
        for (ObsAnomalyRow r : oldRows) {
            oldByRecordId.put(r.getRecordId(), r);
        }

        List<AnomalyData> newlyDetected = new ArrayList<>();
        DetailSharding.runWithShard(shardTable, () -> {
            ObsDetailMapper detailMapper = session.getMapper(ObsDetailMapper.class);
            if (!oldRows.isEmpty()) {
                List<Long> oldIds = oldRows.stream().map(ObsAnomalyRow::getId).toList();
                detailMapper.delete(new LambdaQueryWrapper<ObsDetailRow>()
                        .eq(ObsDetailRow::getTenantId, scope.tenantId())
                        .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsDetailRow::getTraceId, traceId)
                        .in(ObsDetailRow::getOwnerId, oldIds));
                anomalyMapper.delete(new LambdaQueryWrapper<ObsAnomalyRow>()
                        .eq(ObsAnomalyRow::getTenantId, scope.tenantId())
                        .eq(ObsAnomalyRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsAnomalyRow::getTraceId, traceId));
            }
            for (AnomalyData anomaly : detected) {
                ObsAnomalyRow prev = oldByRecordId.get(anomaly.id);
                long ownerId;
                if (prev != null) {
                    ownerId = prev.getId();
                    anomaly.detectedAtMs = prev.getDetectedAtMs();
                } else {
                    ownerId = idGenerator.nextId();
                    newlyDetected.add(anomaly);
                }
                ObsAnomalyRow row = new ObsAnomalyRow();
                row.setId(ownerId);
                row.setTenantId(scope.tenantId());
                row.setWorkspaceId(scope.workspaceId());
                row.setRecordId(anomaly.id);
                row.setTraceId(traceId);
                row.setSpanId(anomaly.spanId);
                row.setKind(anomaly.kind);
                row.setSeverity(anomaly.severity);
                row.setTitle(anomaly.title);
                row.setDescription(anomaly.description);
                row.setDetectedAtMs(anomaly.detectedAtMs);
                anomalyMapper.insert(row);

                if (anomaly.metadata != null && !anomaly.metadata.isEmpty()) {
                    for (ObsDetailRow fieldRow : FieldTreeCodec.flatten(
                            scope.tenantId(), scope.workspaceId(), traceId, ownerId,
                            Map.of("metadata", anomaly.metadata), idGenerator)) {
                        detailMapper.insert(fieldRow);
                    }
                }
            }
        });
        return newlyDetected;
    }

    private void updateTraceEvalStats(SqlSession session, RequestScope scope, String traceId, List<ObsEvaluationRow> evals) {
        ObsTraceMapper traceMapper = session.getMapper(ObsTraceMapper.class);
        ObsTraceRow row = traceMapper.selectOne(
                new LambdaQueryWrapper<ObsTraceRow>()
                        .eq(ObsTraceRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceRow::getTraceId, traceId));
        if (row == null) {
            return;
        }
        row.setEvaluationCount(evals.size());
        row.setAvgEvaluationScore(averageScore(evals));
        traceMapper.updateById(row);
    }

    private void refreshTraceSummary(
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
        int handoffs = (int) ordered.stream().filter(s -> "handoff".equals(s.kind)).count();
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
                        .eq(ObsTraceRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceRow::getTraceId, traceId));
        long rowId = prev != null ? prev.getId() : idGenerator.nextId();
        if (prev != null) {
            traceMapper.deleteById(rowId);
            toolMapper.delete(new LambdaQueryWrapper<ObsTraceToolRow>()
                    .eq(ObsTraceToolRow::getTenantId, scope.tenantId())
                    .eq(ObsTraceToolRow::getWorkspaceId, scope.workspaceId())
                    .eq(ObsTraceToolRow::getTraceId, traceId));
        }

        ObsTraceRow summary = new ObsTraceRow();
        summary.setId(rowId);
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
        traceMapper.insert(summary);

        int ordinal = 0;
        for (String toolName : toolNames) {
            ObsTraceToolRow tr = new ObsTraceToolRow();
            tr.setId(idGenerator.nextId());
            tr.setTenantId(scope.tenantId());
            tr.setWorkspaceId(scope.workspaceId());
            tr.setTraceId(traceId);
            tr.setToolName(toolName);
            tr.setOrdinalNo(ordinal++);
            toolMapper.insert(tr);
        }
    }

    private void persistLogs(SqlSession session, RequestScope scope, List<LogSignalData> logs) {
        Map<String, Integer> seen = new HashMap<>();
        for (LogSignalData log : logs) {
            String fp = log.sourceDigest != null ? log.sourceDigest
                    : ScopeSecurityFilter.sha256Hex(log.serviceName + "|" + log.timestampMs + "|" + log.body);
            int count = seen.merge(fp, 1, Integer::sum);
            String recKey = count == 1 ? fp : fp + ":" + count;
            String tid = (log.traceId != null && !log.traceId.isBlank())
                    ? DetailSharding.validateObservationId(log.traceId)
                    : "";
            String shard = DetailSharding.tableFor(scope.tenantId(), scope.workspaceId(), tid, fp);
            DetailSharding.runWithShard(shard, () -> {
                ObsDetailMapper mapper = session.getMapper(ObsDetailMapper.class);
                ObsDetailRow existing = mapper.selectOne(new LambdaQueryWrapper<ObsDetailRow>()
                        .eq(ObsDetailRow::getTenantId, scope.tenantId())
                        .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsDetailRow::getTraceId, tid)
                        .eq(ObsDetailRow::getRowKind, "log")
                        .eq(ObsDetailRow::getRecordKey, recKey));
                if (existing != null) {
                    return;
                }
                long ownerId = idGenerator.nextId();
                ObsDetailRow row = new ObsDetailRow();
                row.setId(ownerId);
                row.setTenantId(scope.tenantId());
                row.setWorkspaceId(scope.workspaceId());
                row.setRowKind("log");
                row.setTraceId(tid);
                row.setRecordKey(recKey);
                row.setSpanId(log.spanId);
                row.setTimestampMs(log.timestampMs);
                row.setSeverity(log.severity);
                row.setBody(log.body);
                row.setEventName(log.eventName);
                row.setServiceName(log.serviceName);
                mapper.insert(row);
                if (log.attributes != null && !log.attributes.isEmpty()) {
                    for (ObsDetailRow f : FieldTreeCodec.flatten(scope.tenantId(), scope.workspaceId(), tid, ownerId,
                            Map.of("attributes", log.attributes), idGenerator)) {
                        mapper.insert(f);
                    }
                }
            });
        }
    }

    private void persistMetrics(SqlSession session, RequestScope scope, List<MetricSignalData> metrics) {
        Map<String, Integer> seen = new HashMap<>();
        for (MetricSignalData metric : metrics) {
            String fp = metric.sourceDigest != null ? metric.sourceDigest
                    : ScopeSecurityFilter.sha256Hex(metric.serviceName + "|" + metric.name + "|" + metric.timestampMs + "|" + metric.value);
            int count = seen.merge(fp, 1, Integer::sum);
            String recKey = count == 1 ? fp : fp + ":" + count;
            String extracted = DetailSharding.extractMetricTrace(metric.attributes);
            String tid = extracted == null ? "" : DetailSharding.validateObservationId(extracted);
            String shard = DetailSharding.tableFor(scope.tenantId(), scope.workspaceId(), tid, fp);
            DetailSharding.runWithShard(shard, () -> {
                ObsDetailMapper mapper = session.getMapper(ObsDetailMapper.class);
                ObsDetailRow existing = mapper.selectOne(new LambdaQueryWrapper<ObsDetailRow>()
                        .eq(ObsDetailRow::getTenantId, scope.tenantId())
                        .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsDetailRow::getTraceId, tid)
                        .eq(ObsDetailRow::getRowKind, "metric")
                        .eq(ObsDetailRow::getRecordKey, recKey));
                if (existing != null) {
                    return;
                }
                long ownerId = idGenerator.nextId();
                ObsDetailRow row = new ObsDetailRow();
                row.setId(ownerId);
                row.setTenantId(scope.tenantId());
                row.setWorkspaceId(scope.workspaceId());
                row.setRowKind("metric");
                row.setTraceId(tid);
                row.setRecordKey(recKey);
                row.setName(metric.name);
                row.setUnit(metric.unit);
                row.setValue(metric.value);
                row.setTimestampMs(metric.timestampMs);
                row.setServiceName(metric.serviceName);
                mapper.insert(row);
                if (metric.attributes != null && !metric.attributes.isEmpty()) {
                    for (ObsDetailRow f : FieldTreeCodec.flatten(scope.tenantId(), scope.workspaceId(), tid, ownerId,
                            Map.of("attributes", metric.attributes), idGenerator)) {
                        mapper.insert(f);
                    }
                }
            });
        }
    }

    public static Map<Long, Map<String, Object>> loadFields(
            ObsDetailMapper detailMapper, RequestScope scope, List<Long> ownerIds) {
        if (ownerIds == null || ownerIds.isEmpty()) {
            return Map.of();
        }
        List<ObsDetailRow> fieldRows = detailMapper.selectList(
                new LambdaQueryWrapper<ObsDetailRow>()
                        .eq(ObsDetailRow::getTenantId, scope.tenantId())
                        .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsDetailRow::getRowKind, "field")
                        .in(ObsDetailRow::getOwnerId, ownerIds));
        return FieldTreeCodec.rebuild(fieldRows);
    }

    @SuppressWarnings("unchecked")
    public static SpanData toSpanData(ObsDetailRow r, Map<String, Object> fields) {
        SpanData s = new SpanData();
        s.spanId = r.getSpanId();
        s.traceId = r.getTraceId();
        s.parentSpanId = r.getParentSpanId();
        s.name = r.getName();
        s.kind = r.getKind() == null ? "unknown" : r.getKind();
        s.operationName = r.getOperationName();
        s.serviceName = r.getServiceName() == null ? "agent-studio" : r.getServiceName();
        s.provider = r.getProvider();
        s.model = r.getModel();
        s.agentId = r.getAgentId();
        s.agentName = r.getAgentName();
        s.sessionId = r.getSessionId();
        s.runId = r.getRunId();
        s.toolName = r.getToolName();
        s.status = r.getStatus() == null ? "ok" : r.getStatus();
        s.statusMessage = r.getStatusMessage();
        s.startTimeMs = r.getStartTimeMs() == null ? 0L : r.getStartTimeMs();
        s.endTimeMs = r.getEndTimeMs() == null ? 0L : r.getEndTimeMs();
        s.durationMs = r.getDurationMs() == null ? 0.0 : r.getDurationMs();
        s.inputTokens = r.getInputTokens() == null ? 0L : r.getInputTokens();
        s.outputTokens = r.getOutputTokens() == null ? 0L : r.getOutputTokens();
        s.cacheReadTokens = r.getCacheReadTokens() == null ? 0L : r.getCacheReadTokens();
        s.cacheCreationTokens = r.getCacheCreationTokens() == null ? 0L : r.getCacheCreationTokens();
        s.reasoningTokens = r.getReasoningTokens() == null ? 0L : r.getReasoningTokens();
        s.totalTokens = r.getTotalTokens() == null ? 0L : r.getTotalTokens();
        s.costUsd = r.getCostUsd() == null ? 0.0 : r.getCostUsd();
        s.inputPreview = r.getInputPreview();
        s.outputPreview = r.getOutputPreview();
        s.reasoningPreview = r.getReasoningPreview();
        s.redactedFields = r.getRedactedFields() == null ? 0 : r.getRedactedFields();
        s.sourceStandard = r.getSourceStandard() == null ? "otel_genai" : r.getSourceStandard();
        if (fields.get("attributes") instanceof Map<?, ?> m) {
            s.attributes = new LinkedHashMap<>((Map<String, Object>) m);
        }
        if (fields.get("openinference_attributes") instanceof Map<?, ?> m) {
            s.openinferenceAttributes = new LinkedHashMap<>((Map<String, Object>) m);
        }
        if (fields.get("events") instanceof List<?> evList) {
            List<SpanEvent> events = new ArrayList<>();
            for (Object item : evList) {
                if (item instanceof Map<?, ?> em) {
                    String evName = em.get("name") == null ? "event" : String.valueOf(em.get("name"));
                    long evTs = em.get("timestamp_ms") instanceof Number n ? n.longValue() : s.endTimeMs;
                    Map<String, Object> evAttrs = em.get("attributes") instanceof Map<?, ?> am
                            ? new LinkedHashMap<>((Map<String, Object>) am)
                            : new LinkedHashMap<>();
                    events.add(new SpanEvent(evName, evTs, evAttrs));
                }
            }
            s.events = events;
        }
        return s;
    }

    private static ObsDetailRow toSpanDetailRow(RequestScope scope, long id, SpanData s) {
        ObsDetailRow r = new ObsDetailRow();
        r.setId(id);
        r.setTenantId(scope.tenantId());
        r.setWorkspaceId(scope.workspaceId());
        r.setRowKind("span");
        r.setTraceId(s.traceId);
        r.setRecordKey(s.spanId);
        r.setSpanId(s.spanId);
        r.setParentSpanId(s.parentSpanId);
        r.setName(s.name);
        r.setKind(s.kind);
        r.setOperationName(s.operationName);
        r.setServiceName(s.serviceName);
        r.setProvider(s.provider);
        r.setModel(s.model);
        r.setAgentId(s.agentId);
        r.setAgentName(s.agentName);
        r.setSessionId(s.sessionId);
        r.setRunId(s.runId);
        r.setToolName(s.toolName);
        r.setStatus(s.status);
        r.setStatusMessage(s.statusMessage);
        r.setStartTimeMs(s.startTimeMs);
        r.setEndTimeMs(s.endTimeMs);
        r.setDurationMs(s.durationMs);
        r.setInputTokens(s.inputTokens);
        r.setOutputTokens(s.outputTokens);
        r.setCacheReadTokens(s.cacheReadTokens);
        r.setCacheCreationTokens(s.cacheCreationTokens);
        r.setReasoningTokens(s.reasoningTokens);
        r.setTotalTokens(s.totalTokens);
        r.setCostUsd(s.costUsd);
        r.setInputPreview(s.inputPreview);
        r.setOutputPreview(s.outputPreview);
        r.setReasoningPreview(s.reasoningPreview);
        r.setRedactedFields(s.redactedFields);
        r.setSourceStandard(s.sourceStandard);
        return r;
    }

    private static ObsSpanStatRow toSpanStatRow(RequestScope scope, long id, SpanData s) {
        ObsSpanStatRow r = new ObsSpanStatRow();
        r.setId(id);
        r.setTenantId(scope.tenantId());
        r.setWorkspaceId(scope.workspaceId());
        r.setTraceId(s.traceId);
        r.setSpanId(s.spanId);
        r.setKind(s.kind);
        r.setModel(s.model);
        r.setProvider(s.provider);
        r.setToolName(s.toolName);
        r.setName(s.name);
        r.setInputTokens(s.inputTokens);
        r.setOutputTokens(s.outputTokens);
        r.setCacheReadTokens(s.cacheReadTokens);
        r.setReasoningTokens(s.reasoningTokens);
        r.setTotalTokens(s.totalTokens);
        r.setCostUsd(s.costUsd);
        r.setDurationMs(s.durationMs);
        r.setStatus(s.status);
        r.setRunId(s.runId);
        r.setStartTimeMs(s.startTimeMs);
        return r;
    }

    private static boolean supersedes(SpanData next, SpanData current) {
        boolean nextTerminal = "ok".equals(next.status) || "error".equals(next.status)
                || "cancelled".equals(next.attributes.get("studio.run_status"));
        boolean currTerminal = "ok".equals(current.status) || "error".equals(current.status)
                || "cancelled".equals(current.attributes.get("studio.run_status"));
        if (nextTerminal != currTerminal) {
            return nextTerminal;
        }
        return next.endTimeMs >= current.endTimeMs;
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

    private record OwnerSpan(long ownerId, SpanData span) {}
}
