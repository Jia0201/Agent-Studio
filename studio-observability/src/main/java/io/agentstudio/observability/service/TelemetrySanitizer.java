package io.agentstudio.observability.service;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.EvaluationData;
import io.agentstudio.observability.model.ObsDomainModels.LogSignalData;
import io.agentstudio.observability.model.ObsDomainModels.MetricSignalData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.model.ObsDomainModels.SpanEvent;
import io.agentstudio.observability.persistence.DetailSharding;
import io.agentstudio.observability.persistence.ObsEntities.ObsDetailRow;
import io.agentstudio.observability.persistence.ObsEntities.ObsSpanStatRow;
import io.agentstudio.observability.security.RequestScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Telemetry redaction, safe window evidence filtering, and Span <-> ORM row mappers. */
final class TelemetrySanitizer {
    private static final Map<String, Set<String>> WINDOW_ENGINES = Map.of(
            "official_run_window", Set.of("agentscope-service-java-2.0.5"),
            "gateway_run_window", Set.of("agentscope-service-java-2.0.5", "pi-agent-java-0.1.0",
                    "pi-coding-agent-1.10.0", "google-adk-java-1.16.0"));
    private static final Set<String> SAFE_RUN_STATUSES = Set.of("succeeded", "failed", "cancelled");

    private final ObservabilityProperties properties;
    private final RedactionService redactionService;

    TelemetrySanitizer(ObservabilityProperties properties, RedactionService redactionService) {
        this.properties = properties;
        this.redactionService = redactionService;
    }

    void sanitizeSpan(SpanData span) {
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

        boolean capture = properties.isCaptureContent() && !StudioTurns.present(span);
        if (!capture) {
            span.inputPreview = null;
            span.outputPreview = null;
            span.reasoningPreview = null;
            span.statusMessage = null;
            span.attributes = extractSafeWindowEvidence(span);
            span.openinferenceAttributes = new LinkedHashMap<>();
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
        }

        // Event names remain visible even when event attributes are discarded.
        if (span.events != null) {
            for (SpanEvent ev : span.events) {
                var name = redactionService.redactString(ev.name, properties.isRedactPii());
                ev.name = boundedEventName(name.value(), properties.getMaxPayloadChars());
                hits += name.hits();
                if (capture) {
                    var rEvAttrs = redactionService.redactMap(ev.attributes, properties.isRedactPii());
                    ev.attributes = rEvAttrs.value();
                    hits += rEvAttrs.hits();
                } else {
                    ev.attributes = new LinkedHashMap<>();
                }
            }
        }
        span.redactedFields += hits;
    }

    private static String boundedEventName(String name, int maxChars) {
        if (name == null || maxChars < 1) return "";
        if (name.length() <= maxChars) return name;
        int end = maxChars - 1;
        if (end > 0 && Character.isHighSurrogate(name.charAt(end - 1))) end--;
        return name.substring(0, end) + "…";
    }

    void sanitizeEvaluation(EvaluationData ev) {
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

    void sanitizeLog(LogSignalData log) {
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

    void sanitizeMetric(MetricSignalData metric, boolean writing) {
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

    @SuppressWarnings("unchecked")
    static SpanData toSpanData(ObsDetailRow r, Map<String, Object> fields) {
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

    static ObsDetailRow toSpanDetailRow(RequestScope scope, long id, SpanData s) {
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

    static ObsSpanStatRow toSpanStatRow(RequestScope scope, long id, SpanData s) {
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
}
