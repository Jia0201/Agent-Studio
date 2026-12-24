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
import io.agentstudio.observability.persistence.ObsMappers.ObsAnomalyMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsDetailMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsEvaluationMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsSpanStatMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceKeyMapper;
import io.agentstudio.observability.persistence.ObservabilityOrmConfig.ObsOrm;
import io.agentstudio.observability.persistence.SnowflakeIdGenerator;
import io.agentstudio.observability.security.RequestScope;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.ibatis.session.SqlSession;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Atomic, workspace-scoped telemetry write pipeline backed by MyBatis-Plus ORM.
 * Uses INSERT IGNORE for deadlock-free trace locking and batched field inserts.
 */
@Service
public class ObservabilityIngestService {
    private static final int READ_CHUNK_SIZE = 256;

    private final ObsOrm orm;
    private final SnowflakeIdGenerator idGenerator;
    private final ObservabilityProperties properties;
    private final RedactionService redactionService;
    private final AnomalyDetector anomalyDetector;
    private final AlertService alertService;
    private final TelemetrySanitizer sanitizer;
    private final TraceSummaryProjector projector;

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
        this.sanitizer = new TelemetrySanitizer(properties, redactionService);
        this.projector = new TraceSummaryProjector(idGenerator, properties.getDb().getInsertBatch());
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
            sanitizer.sanitizeSpan(span);
        }
        for (EvaluationData eval : safeEvals) {
            sanitizer.sanitizeEvaluation(eval);
        }
        for (LogSignalData log : safeLogs) {
            sanitizer.sanitizeLog(log);
        }
        for (MetricSignalData metric : safeMetrics) {
            sanitizer.sanitizeMetric(metric, true);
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
                    projector.updateTraceEvalStats(session, scope, traceId, allEvalRows);
                    continue;
                }

                List<SpanData> allSpans = currentSpans.values().stream().map(OwnerSpan::span).toList();
                List<AnomalyData> detected = anomalyDetector.detect(traceId, allSpans, properties);
                List<AnomalyData> addedAnomalies = replaceAnomalies(session, scope, shardTable, traceId, detected);
                newlyDetected.addAll(addedAnomalies);
                boolean platformTurn = turn != null || incomingSpans.values().stream().anyMatch(StudioTurns::present);
                projector.refreshTraceSummary(session, scope, traceId, allSpans, allEvalRows, detected, platformTurn);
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
        sanitizer.sanitizeSpan(span);
    }

    public void sanitizeEvaluation(EvaluationData ev) {
        sanitizer.sanitizeEvaluation(ev);
    }

    public void sanitizeLog(LogSignalData log) {
        sanitizer.sanitizeLog(log);
    }

    public void sanitizeMetric(MetricSignalData metric, boolean writing) {
        sanitizer.sanitizeMetric(metric, writing);
    }

    static Map<String, Object> extractSafeWindowEvidence(SpanData span) {
        return TelemetrySanitizer.extractSafeWindowEvidence(span);
    }

    public static SpanData toSpanData(ObsDetailRow r, Map<String, Object> fields) {
        return TelemetrySanitizer.toSpanData(r, fields);
    }

    /** Ensure row exists before taking FOR UPDATE to avoid InnoDB gap-lock deadlocks on new traces. */
    private void ensureTraceKey(ObsTraceKeyMapper keyMapper, RequestScope scope, String traceId) {
        ObsTraceKeyRow row = new ObsTraceKeyRow();
        row.setId(idGenerator.nextId());
        row.setTenantId(scope.tenantId());
        row.setWorkspaceId(scope.workspaceId());
        row.setTraceId(traceId);
        keyMapper.insertIgnore(row);
        keyMapper.selectOne(
                new LambdaQueryWrapper<ObsTraceKeyRow>()
                        .select(ObsTraceKeyRow::getId)
                        .eq(ObsTraceKeyRow::getTenantId, scope.tenantId())
                        .eq(ObsTraceKeyRow::getWorkspaceId, scope.workspaceId())
                        .eq(ObsTraceKeyRow::getTraceId, traceId)
                        .last("FOR UPDATE"));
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
                SpanData span = TelemetrySanitizer.toSpanData(r, fieldsByOwner.getOrDefault(r.getId(), Map.of()));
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
                for (SpanData span : incoming.values()) {
                    if (StudioTurns.present(span)) {
                        if (!sameRoot(root.span(), span)) throw new IllegalArgumentException("TURN_TRACE_CONFLICT");
                        return false;
                    }
                    checkChild(turn, current, span);
                }
            }

            List<ObsDetailRow> pendingFields = new ArrayList<>();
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
                detailMapper.insert(TelemetrySanitizer.toSpanDetailRow(scope, ownerId, span));
                if (StudioTurns.present(span)) {
                    detailMapper.insert(StudioTurns.row(scope, idGenerator.nextId(), ownerId, span));
                }
                statMapper.insert(TelemetrySanitizer.toSpanStatRow(scope, ownerId, span));

                Map<String, Object> nested = new LinkedHashMap<>();
                nested.put("attributes", span.attributes);
                nested.put("openinference_attributes", span.openinferenceAttributes);
                nested.put("events", span.events.stream().map(SpanEvent::toMap).toList());
                pendingFields.addAll(FieldTreeCodec.flatten(
                        scope.tenantId(), scope.workspaceId(), traceId, ownerId, nested, idGenerator));
                changed = true;
            }
            insertFieldsBatched(detailMapper, pendingFields);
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
                List<ObsDetailRow> pendingFields = new ArrayList<>();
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
                        evalMapper.delete(new LambdaQueryWrapper<ObsEvaluationRow>()
                                .eq(ObsEvaluationRow::getTenantId, scope.tenantId())
                                .eq(ObsEvaluationRow::getWorkspaceId, scope.workspaceId())
                                .eq(ObsEvaluationRow::getId, ownerId));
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
                        pendingFields.addAll(FieldTreeCodec.flatten(
                                scope.tenantId(), scope.workspaceId(), traceId, ownerId,
                                Map.of("metadata", ev.metadata), idGenerator));
                    }
                }
                insertFieldsBatched(detailMapper, pendingFields);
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
            List<ObsDetailRow> pendingFields = new ArrayList<>();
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
                    pendingFields.addAll(FieldTreeCodec.flatten(
                            scope.tenantId(), scope.workspaceId(), traceId, ownerId,
                            Map.of("metadata", anomaly.metadata), idGenerator));
                }
            }
            insertFieldsBatched(detailMapper, pendingFields);
        });
        return newlyDetected;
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
                        .select(ObsDetailRow::getId)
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
                    insertFieldsBatched(mapper, FieldTreeCodec.flatten(scope.tenantId(), scope.workspaceId(), tid, ownerId,
                            Map.of("attributes", log.attributes), idGenerator));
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
                        .select(ObsDetailRow::getId)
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
                    insertFieldsBatched(mapper, FieldTreeCodec.flatten(scope.tenantId(), scope.workspaceId(), tid, ownerId,
                            Map.of("attributes", metric.attributes), idGenerator));
                }
            });
        }
    }

    private void insertFieldsBatched(ObsDetailMapper mapper, List<ObsDetailRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        int batchSize = Math.max(1, properties.getDb().getInsertBatch());
        for (int start = 0; start < rows.size(); start += batchSize) {
            mapper.insertFieldBatch(rows.subList(start, Math.min(start + batchSize, rows.size())));
        }
    }

    public static Map<Long, Map<String, Object>> loadFields(
            ObsDetailMapper detailMapper, RequestScope scope, List<Long> ownerIds) {
        if (ownerIds == null || ownerIds.isEmpty()) {
            return Map.of();
        }
        List<ObsDetailRow> allRows = new ArrayList<>();
        for (int start = 0; start < ownerIds.size(); start += READ_CHUNK_SIZE) {
            List<Long> chunk = ownerIds.subList(start, Math.min(start + READ_CHUNK_SIZE, ownerIds.size()));
            allRows.addAll(detailMapper.selectList(
                    new LambdaQueryWrapper<ObsDetailRow>()
                            .eq(ObsDetailRow::getTenantId, scope.tenantId())
                            .eq(ObsDetailRow::getWorkspaceId, scope.workspaceId())
                            .eq(ObsDetailRow::getRowKind, "field")
                            .in(ObsDetailRow::getOwnerId, chunk)));
        }
        return FieldTreeCodec.rebuild(allRows);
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

    private record OwnerSpan(long ownerId, SpanData span) {}
}
