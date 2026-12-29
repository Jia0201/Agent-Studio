package io.agentstudio.observability.service;

import static io.agentstudio.observability.service.OtlpValueCodec.*;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.EvaluationData;
import io.agentstudio.observability.model.ObsDomainModels.LogSignalData;
import io.agentstudio.observability.model.ObsDomainModels.MetricSignalData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.model.ObsDomainModels.SpanEvent;
import io.agentstudio.observability.security.RequestScope;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;

/**
 * Normalizes OTLP/HTTP JSON traces, logs, metrics, direct /v1/spans batches, and Agent Studio
 * native runtime events into unified OpenTelemetry GenAI + OpenInference records.
 */
@Service
public class OtlpNormalizer {
    private static final Set<String> VALID_KINDS = Set.of(
            "agent", "llm", "tool", "handoff", "guardrail",
            "retriever", "embedding", "evaluation", "chain", "unknown");
    private static final Set<String> VALID_STATUSES = Set.of("ok", "error", "unset", "running");

    private final ObjectMapper objectMapper;
    private final PricingService pricingService;
    private final RedactionService redactionService;
    private final StudioEventNormalizer studioEventNormalizer;

    public OtlpNormalizer(
            ObjectMapper objectMapper,
            PricingService pricingService,
            RedactionService redactionService) {
        this.objectMapper = objectMapper;
        this.pricingService = pricingService;
        this.redactionService = redactionService;
        this.studioEventNormalizer = new StudioEventNormalizer(pricingService, redactionService);
    }

    public record TraceParseResult(List<SpanData> spans, List<EvaluationData> evaluations) {}
    public record LogParseResult(List<LogSignalData> logs, List<EvaluationData> evaluations) {}

    @SuppressWarnings("unchecked")
    public TraceParseResult parseOtlpTraces(byte[] rawBytes, ObservabilityProperties cfg) {
        Map<String, Object> payload = parseJsonMap(rawBytes);
        List<SpanData> spans = new ArrayList<>();
        List<EvaluationData> evaluations = new ArrayList<>();
        long nowMs = System.currentTimeMillis();

        for (Map<String, Object> rs : asMapList(payload.get("resourceSpans"))) {
            Map<String, Object> resource = asMap(rs.get("resource"));
            Map<String, Object> resourceAttrs = attrsToMap(resource.get("attributes"));
            String serviceName = firstStr(resourceAttrs, "service.name");
            if (serviceName == null) {
                serviceName = "agent-studio";
            }
            for (Map<String, Object> ss : asMapList(rs.get("scopeSpans"))) {
                for (Map<String, Object> rawSpan : asMapList(ss.get("spans"))) {
                    Map<String, Object> attrs = new LinkedHashMap<>(resourceAttrs);
                    attrs.putAll(attrsToMap(rawSpan.get("attributes")));

                    String rawTraceId = asStr(rawSpan.get("traceId"));
                    String rawSpanId = asStr(rawSpan.get("spanId"));
                    if (cfg.isMysql() && (rawTraceId == null || rawSpanId == null)) {
                        throw new IllegalArgumentException("Missing OTLP correlation identifiers");
                    }
                    String traceId = decodeOtlpId(rawTraceId, 16);
                    String spanId = decodeOtlpId(rawSpanId, 8);
                    String parentRaw = asStr(rawSpan.get("parentSpanId"));
                    String parentSpanId = (parentRaw != null && !parentRaw.isBlank()) ? decodeOtlpId(parentRaw, 8) : null;
                    String name = firstNonBlank(asStr(rawSpan.get("name")), "unnamed-span");

                    long startMs = nsToMs(rawSpan.get("startTimeUnixNano"), nowMs);
                    long endMs = nsToMs(rawSpan.get("endTimeUnixNano"), startMs);
                    if (endMs < startMs) {
                        if (cfg.isMysql()) {
                            throw new IllegalArgumentException("Invalid OTLP time range");
                        }
                        endMs = startMs;
                    }

                    String[] statusPair = normalizeStatus(asMap(rawSpan.get("status")));
                    String[] kindPair = classifySpanKind(name, attrs);

                    String provider = firstStr(attrs, "gen_ai.provider.name", "gen_ai.system", "llm.provider");
                    String model = firstStr(attrs, "gen_ai.response.model", "gen_ai.request.model", "llm.model_name");
                    String agentId = firstStr(attrs, "gen_ai.agent.id", "studio.application.id");
                    String agentName = firstStr(attrs, "gen_ai.agent.name", "agent.name", "studio.application.name");
                    String sessionId = firstStr(attrs, "gen_ai.conversation.id", "session.id", "studio.session.id");
                    String runId = firstStr(attrs, "studio.run.id", "gen_ai.agent.run_id", "run.id");
                    String toolName = firstStr(attrs, "gen_ai.tool.name", "tool.name");

                    long inputTokens = firstLong(attrs, "gen_ai.usage.input_tokens", "gen_ai.usage.prompt_tokens", "llm.token_count.prompt");
                    long outputTokens = firstLong(attrs, "gen_ai.usage.output_tokens", "gen_ai.usage.completion_tokens", "llm.token_count.completion");
                    long cacheReadTokens = firstLong(attrs, "gen_ai.usage.cache_read.input_tokens", "gen_ai.usage.cached_tokens", "llm.token_count.prompt_details.cache_read");
                    long cacheCreationTokens = firstLong(attrs, "gen_ai.usage.cache_creation.input_tokens", "llm.token_count.prompt_details.cache_write");
                    long reasoningTokens = firstLong(attrs, "gen_ai.usage.reasoning_tokens", "llm.token_count.completion_details.reasoning");
                    long totalTokens = firstLong(attrs, "gen_ai.usage.total_tokens", "llm.token_count.total");
                    if (totalTokens <= 0) {
                        totalTokens = inputTokens + outputTokens + reasoningTokens;
                    }
                    Double explicitCost = firstDouble(attrs, "gen_ai.usage.cost", "llm.cost.total");
                    double costUsd = explicitCost != null
                            ? round6(explicitCost)
                            : pricingService.estimateCostUsd(model, inputTokens, outputTokens, cacheReadTokens, reasoningTokens);

                    int redactedHits = 0;
                    Object rawInput = firstObj(attrs, "gen_ai.input.messages", "input.value", "gen_ai.tool.call.arguments", "studio.input");
                    Object rawOutput = firstObj(attrs, "gen_ai.output.messages", "output.value", "gen_ai.tool.call.result", "studio.output");
                    Object rawReasoning = firstObj(attrs, "gen_ai.output.reasoning", "studio.reasoning");

                    String inputPreview = null;
                    String outputPreview = null;
                    String reasoningPreview = null;
                    if (cfg.isCaptureContent()) {
                        var inRes = redactionService.boundedPreview(rawInput, cfg.getMaxPayloadChars(), cfg.isRedactPii());
                        var outRes = redactionService.boundedPreview(rawOutput, cfg.getMaxPayloadChars(), cfg.isRedactPii());
                        var reasRes = redactionService.boundedPreview(rawReasoning, cfg.getMaxPayloadChars(), cfg.isRedactPii());
                        inputPreview = inRes.value();
                        outputPreview = outRes.value();
                        reasoningPreview = reasRes.value();
                        redactedHits += inRes.hits() + outRes.hits() + reasRes.hits();
                    }

                    var attrRes = redactionService.redactMap(attrs, cfg.isRedactPii());
                    Map<String, Object> cleanedAttrs = attrRes.value();
                    redactedHits += attrRes.hits();

                    List<SpanEvent> events = new ArrayList<>();
                    for (Map<String, Object> rawEv : asMapList(rawSpan.get("events"))) {
                        String evName = firstNonBlank(asStr(rawEv.get("name")), "event");
                        long evTs = nsToMs(rawEv.get("timeUnixNano"), endMs);
                        var evAttrsRes = redactionService.redactMap(attrsToMap(rawEv.get("attributes")), cfg.isRedactPii());
                        redactedHits += evAttrsRes.hits();
                        events.add(new SpanEvent(evName, evTs, evAttrsRes.value()));

                        if ("gen_ai.evaluation.result".equals(evName)) {
                            EvaluationData eval = evaluationFromAttrs(evAttrsRes.value(), traceId, spanId, runId, evTs);
                            if (eval != null) {
                                evaluations.add(eval);
                            }
                        }
                    }

                    Map<String, Object> oiAttrs = buildOpenInferenceAttrs(kindPair[0], model, provider, toolName, sessionId, inputTokens, outputTokens, totalTokens);

                    SpanData span = new SpanData();
                    span.spanId = spanId;
                    span.traceId = traceId;
                    span.parentSpanId = parentSpanId;
                    span.name = name;
                    span.kind = kindPair[0];
                    span.operationName = firstStr(attrs, "gen_ai.operation.name");
                    span.serviceName = serviceName;
                    span.provider = provider;
                    span.model = model;
                    span.agentId = agentId;
                    span.agentName = agentName;
                    span.sessionId = sessionId;
                    span.runId = runId;
                    span.toolName = toolName;
                    span.status = statusPair[0];
                    span.statusMessage = statusPair[1];
                    span.startTimeMs = startMs;
                    span.endTimeMs = endMs;
                    span.durationMs = Math.max(0.0, (double) (endMs - startMs));
                    span.inputTokens = inputTokens;
                    span.outputTokens = outputTokens;
                    span.cacheReadTokens = cacheReadTokens;
                    span.cacheCreationTokens = cacheCreationTokens;
                    span.reasoningTokens = reasoningTokens;
                    span.totalTokens = totalTokens;
                    span.costUsd = costUsd;
                    span.inputPreview = inputPreview;
                    span.outputPreview = outputPreview;
                    span.reasoningPreview = reasoningPreview;
                    span.attributes = cleanedAttrs;
                    span.openinferenceAttributes = oiAttrs;
                    span.events = events;
                    span.redactedFields = redactedHits;
                    span.sourceStandard = kindPair[1];
                    spans.add(span);
                }
            }
        }
        return new TraceParseResult(spans, evaluations);
    }

    public LogParseResult parseOtlpLogs(byte[] rawBytes, ObservabilityProperties cfg) {
        Map<String, Object> payload = parseJsonMap(rawBytes);
        List<LogSignalData> logs = new ArrayList<>();
        List<EvaluationData> evaluations = new ArrayList<>();
        long nowMs = System.currentTimeMillis();

        for (Map<String, Object> rl : asMapList(payload.get("resourceLogs"))) {
            Map<String, Object> resourceAttrs = attrsToMap(asMap(rl.get("resource")).get("attributes"));
            String serviceName = firstNonBlank(firstStr(resourceAttrs, "service.name"), "agent-studio");
            for (Map<String, Object> sl : asMapList(rl.get("scopeLogs"))) {
                for (Map<String, Object> rec : asMapList(sl.get("logRecords"))) {
                    long ts = nsToMs(rec.get("timeUnixNano") != null ? rec.get("timeUnixNano") : rec.get("observedTimeUnixNano"), nowMs);
                    Map<String, Object> rawAttrs = new LinkedHashMap<>(resourceAttrs);
                    rawAttrs.putAll(attrsToMap(rec.get("attributes")));
                    var cleanAttrs = redactionService.redactMap(rawAttrs, cfg.isRedactPii()).value();
                    String traceRaw = asStr(rec.get("traceId"));
                    String spanRaw = asStr(rec.get("spanId"));
                    String traceId = (traceRaw != null && !traceRaw.isBlank()) ? decodeOtlpId(traceRaw, 16) : firstStr(cleanAttrs, "trace_id");
                    String spanId = (spanRaw != null && !spanRaw.isBlank()) ? decodeOtlpId(spanRaw, 8) : firstStr(cleanAttrs, "span_id");
                    String eventName = firstNonBlank(asStr(rec.get("eventName")), firstStr(cleanAttrs, "event.name"));
                    Object bodyRaw = otlpAnyValue(rec.get("body"));
                    String body = redactionService.boundedPreview(bodyRaw, cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();

                    LogSignalData log = new LogSignalData();
                    log.sourceDigest = ScopeSecurityFilter.sha256Hex(serviceName + "|" + ts + "|" + eventName + "|" + (body == null ? "" : body));
                    log.timestampMs = ts;
                    log.severity = firstNonBlank(asStr(rec.get("severityText")), "INFO");
                    log.body = body == null ? "" : body;
                    log.eventName = eventName;
                    log.traceId = traceId;
                    log.spanId = spanId;
                    log.serviceName = serviceName;
                    log.attributes = cleanAttrs;
                    logs.add(log);

                    if (("gen_ai.evaluation.result".equals(eventName) || cleanAttrs.containsKey("gen_ai.evaluation.name")) && traceId != null) {
                        EvaluationData ev = evaluationFromAttrs(cleanAttrs, traceId, spanId, firstStr(cleanAttrs, "studio.run.id"), ts);
                        if (ev != null) {
                            evaluations.add(ev);
                        }
                    }
                }
            }
        }
        return new LogParseResult(logs, evaluations);
    }

    public List<MetricSignalData> parseOtlpMetrics(byte[] rawBytes, ObservabilityProperties cfg) {
        Map<String, Object> payload = parseJsonMap(rawBytes);
        List<MetricSignalData> points = new ArrayList<>();
        long nowMs = System.currentTimeMillis();

        for (Map<String, Object> rm : asMapList(payload.get("resourceMetrics"))) {
            Map<String, Object> resourceAttrs = attrsToMap(asMap(rm.get("resource")).get("attributes"));
            String serviceName = firstNonBlank(firstStr(resourceAttrs, "service.name"), "agent-studio");
            for (Map<String, Object> sm : asMapList(rm.get("scopeMetrics"))) {
                for (Map<String, Object> metric : asMapList(sm.get("metrics"))) {
                    String name = firstNonBlank(asStr(metric.get("name")), "unnamed.metric");
                    String unit = asStr(metric.get("unit"));
                    List<Map<String, Object>> dps = new ArrayList<>();
                    if (metric.containsKey("sum")) {
                        dps.addAll(asMapList(asMap(metric.get("sum")).get("dataPoints")));
                    } else if (metric.containsKey("gauge")) {
                        dps.addAll(asMapList(asMap(metric.get("gauge")).get("dataPoints")));
                    } else if (metric.containsKey("histogram")) {
                        for (Map<String, Object> hp : asMapList(asMap(metric.get("histogram")).get("dataPoints"))) {
                            Map<String, Object> flat = new LinkedHashMap<>();
                            flat.put("asDouble", hp.getOrDefault("sum", 0.0));
                            flat.put("timeUnixNano", hp.get("timeUnixNano"));
                            flat.put("attributes", hp.getOrDefault("attributes", List.of()));
                            dps.add(flat);
                        }
                    }
                    for (Map<String, Object> dp : dps) {
                        double val = parseDouble(dp.get("asDouble") != null ? dp.get("asDouble") : dp.get("asInt"), 0.0);
                        long ts = nsToMs(dp.get("timeUnixNano"), nowMs);
                        Map<String, Object> rawAttrs = new LinkedHashMap<>(resourceAttrs);
                        rawAttrs.putAll(attrsToMap(dp.get("attributes")));
                        var cleanAttrs = redactionService.redactMap(rawAttrs, cfg.isRedactPii()).value();

                        MetricSignalData point = new MetricSignalData();
                        point.sourceDigest = ScopeSecurityFilter.sha256Hex(serviceName + "|" + name + "|" + unit + "|" + ts + "|" + val);
                        point.name = name;
                        point.unit = unit;
                        point.value = val;
                        point.timestampMs = ts;
                        point.serviceName = serviceName;
                        point.attributes = cleanAttrs;
                        points.add(point);
                    }
                }
            }
        }
        return points;
    }

    public List<SpanData> parseDirectBatch(byte[] bytes, ObservabilityProperties cfg, boolean signedTurn) {
        Map<String, Object> body;
        try {
            var tree = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(bytes);
            if (tree == null || !tree.isObject()) throw new IllegalArgumentException();
            body = objectMapper.convertValue(tree, new TypeReference<>() {});
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("INVALID_SPAN_BATCH");
        }
        List<SpanData> records = parseDirectSpans(body, cfg);
        List<Map<String, Object>> items = asMapList(body.get("spans"));
        if (!signedTurn) {
            if (items.stream().anyMatch(item -> item.containsKey("turn_preview")))
                throw new IllegalArgumentException("UNVERIFIED_TURN_PREVIEW");
            return records;
        }
        if (!(body.get("spans") instanceof List<?> raw) || raw.size() != records.size())
            throw new IllegalArgumentException("INVALID_TURN_BATCH");
        for (int i = 1; i < items.size(); i++) {
            var child = items.get(i);
            if (!EXECUTION_FIELDS.containsAll(child.keySet())
                    || !"studio-agent-java".equals(child.get("service_name"))
                    || !(child.get("status") instanceof String state) || !Set.of("ok", "error", "unset").contains(state)
                    || !(child.get("name") instanceof String name) || name.isBlank() || name.length() > 180
                    || !(child.get("start_time_ms") instanceof Integer || child.get("start_time_ms") instanceof Long)
                    || !(child.get("end_time_ms") instanceof Integer || child.get("end_time_ms") instanceof Long)
                    || child.entrySet().stream().anyMatch(e -> !e.getKey().endsWith("_time_ms")
                            && (!(e.getValue() instanceof String text)
                                || (!e.getKey().equals("name") && text.length() > 128))))
                throw new IllegalArgumentException("INVALID_TURN_CHILD");
        }
        readTurn(records.get(0), items.get(0), cfg);
        return records;
    }

    private static final Set<String> EXECUTION_FIELDS = Set.of(
            "trace_id", "span_id", "parent_span_id", "name", "kind", "status", "service_name",
            "session_id", "run_id", "start_time_ms", "end_time_ms", "tool_name", "model");
    private static final String TURN_UUID = "[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}";

    private void readTurn(SpanData span, Map<String, Object> raw, ObservabilityProperties cfg) {
        Map<String, Object> preview = asMap(raw.get("turn_preview"));
        Map<String, Object> evidence = ObservabilityIngestService.extractSafeWindowEvidence(span);
        boolean success = "succeeded".equals(evidence.get("studio.run_status"));
        String expectedStatus = success ? "ok" : "failed".equals(evidence.get("studio.run_status")) ? "error" : "unset";
        if (preview.isEmpty() || !Set.of("query", "reply").containsAll(preview.keySet())
                || !success && preview.containsKey("reply")
                || !"invoke_agent".equals(span.name) || !"invoke_agent".equals(span.operationName)
                || !"studio-agent-java".equals(raw.get("service_name"))
                || evidence.isEmpty() || span.agentId == null || span.sessionId == null || span.runId == null
                || !span.sessionId.matches(TURN_UUID) || !span.runId.matches(TURN_UUID)
                || !(evidence.get("studio.start_sequence") instanceof Number start)
                || !(evidence.get("studio.end_sequence") instanceof Number end) || start.longValue() >= end.longValue()
                || !expectedStatus.equals(raw.get("status"))) {
            throw new IllegalArgumentException("INVALID_TURN_PREVIEW");
        }
        RequestScope scope = RequestScope.current();
        String hash = ScopeSecurityFilter.sha256Hex(String.join("\n", "studio:observed:v1", scope.tenantId(),
                scope.workspaceId(), span.sessionId, span.runId));
        if (!span.traceId.equals(hash.substring(0, 32)) || !span.spanId.equals(hash.substring(32, 48)))
            throw new IllegalArgumentException("INVALID_TURN_BINDING");
        span.turnQuery = turnText(preview, "query", cfg);
        span.turnReply = turnText(preview, "reply", cfg);
    }

    private String turnText(Map<String, Object> preview, String field, ObservabilityProperties cfg) {
        if (!preview.containsKey(field)) return null;
        if (!(preview.get(field) instanceof String text) || text.isBlank())
            throw new IllegalArgumentException("INVALID_TURN_TEXT");
        return redactionService.turnPreview(text, cfg.getMaxPayloadChars());
    }

    public List<SpanData> parseDirectSpans(Map<String, Object> body, ObservabilityProperties cfg) {
        List<Map<String, Object>> items = asMapList(body.get("spans"));
        if (items.isEmpty() || items.size() > 500) {
            throw new IllegalArgumentException("INVALID_SPAN_BATCH");
        }
        List<SpanData> records = new ArrayList<>(items.size());
        for (Map<String, Object> item : items) {
            String traceId = asStr(item.get("trace_id"));
            String spanId = asStr(item.get("span_id"));
            String name = asStr(item.get("name"));
            if (traceId == null || spanId == null || name == null) {
                throw new IllegalArgumentException("MISSING_SPAN_FIELDS");
            }
            long startMs = parseLong(item.get("start_time_ms"), -1L);
            long endMs = parseLong(item.get("end_time_ms"), -1L);
            if (startMs < 0 || endMs < startMs) {
                throw new IllegalArgumentException("INVALID_SPAN_TIME");
            }
            String kind = firstNonBlank(asStr(item.get("kind")), "unknown");
            if (!VALID_KINDS.contains(kind)) {
                kind = "unknown";
            }
            String status = firstNonBlank(asStr(item.get("status")), "ok");
            if (!VALID_STATUSES.contains(status)) {
                status = "ok";
            }
            String op = firstNonBlank(asStr(item.get("operation_name")),
                    "llm".equals(kind) ? "chat" : ("tool".equals(kind) ? "execute_tool" : ("agent".equals(kind) ? "invoke_agent" : kind)));
            long inTok = Math.max(0L, parseLong(item.get("input_tokens"), 0L));
            long outTok = Math.max(0L, parseLong(item.get("output_tokens"), 0L));
            long cacheRead = Math.max(0L, parseLong(item.get("cache_read_tokens"), 0L));
            long cacheCreate = Math.max(0L, parseLong(item.get("cache_creation_tokens"), 0L));
            long reasonTok = Math.max(0L, parseLong(item.get("reasoning_tokens"), 0L));
            long totTok = parseLong(item.get("total_tokens"), 0L);
            if (totTok <= 0) {
                totTok = inTok + outTok + reasonTok;
            }
            String model = asStr(item.get("model"));
            Double explicitCost = item.get("cost_usd") != null ? parseDouble(item.get("cost_usd"), 0.0) : null;
            double cost = explicitCost != null
                    ? round6(explicitCost)
                    : pricingService.estimateCostUsd(model, inTok, outTok, cacheRead, reasonTok);

            int redactedHits = 0;
            String inPreview = null;
            String outPreview = null;
            String reasonPreview = null;
            if (cfg.isCaptureContent()) {
                var r1 = redactionService.boundedPreview(item.get("input"), cfg.getMaxPayloadChars(), cfg.isRedactPii());
                var r2 = redactionService.boundedPreview(item.get("output"), cfg.getMaxPayloadChars(), cfg.isRedactPii());
                var r3 = redactionService.boundedPreview(item.get("reasoning"), cfg.getMaxPayloadChars(), cfg.isRedactPii());
                inPreview = r1.value();
                outPreview = r2.value();
                reasonPreview = r3.value();
                redactedHits += r1.hits() + r2.hits() + r3.hits();
            }
            var attrRes = redactionService.redactMap(asMap(item.get("attributes")), cfg.isRedactPii());
            redactedHits += attrRes.hits();
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("gen_ai.operation.name", op);
            attrs.putAll(attrRes.value());

            SpanData span = new SpanData();
            span.traceId = traceId;
            span.spanId = spanId;
            span.parentSpanId = asStr(item.get("parent_span_id"));
            span.name = name;
            span.kind = kind;
            span.operationName = op;
            span.serviceName = firstNonBlank(asStr(item.get("service_name")), "studio-agent-java");
            span.provider = asStr(item.get("provider"));
            span.model = model;
            span.agentId = asStr(item.get("agent_id"));
            span.agentName = asStr(item.get("agent_name"));
            span.sessionId = asStr(item.get("session_id"));
            span.runId = asStr(item.get("run_id"));
            span.toolName = asStr(item.get("tool_name"));
            span.status = status;
            span.statusMessage = asStr(item.get("status_message"));
            span.startTimeMs = startMs;
            span.endTimeMs = endMs;
            span.durationMs = Math.max(0.0, (double) (endMs - startMs));
            span.inputTokens = inTok;
            span.outputTokens = outTok;
            span.cacheReadTokens = cacheRead;
            span.cacheCreationTokens = cacheCreate;
            span.reasoningTokens = reasonTok;
            span.totalTokens = totTok;
            span.costUsd = cost;
            span.inputPreview = inPreview;
            span.outputPreview = outPreview;
            span.reasoningPreview = reasonPreview;
            span.attributes = attrs;
            span.openinferenceAttributes = Map.of("openinference.span.kind", kind.toUpperCase(Locale.ROOT));
            span.redactedFields = redactedHits;
            span.sourceStandard = "otel_genai";
            records.add(span);
        }
        return records;
    }

    public List<SpanData> normalizeStudioEvents(Map<String, Object> body, ObservabilityProperties cfg) {
        return studioEventNormalizer.normalize(body, cfg);
    }

    private EvaluationData evaluationFromAttrs(
            Map<String, Object> attrs, String traceId, String spanId, String runId, long createdAtMs) {
        String name = firstStr(attrs, "gen_ai.evaluation.name", "evaluation.name");
        if (name == null) {
            return null;
        }
        Double scoreVal = firstDouble(attrs, "gen_ai.evaluation.score.value", "evaluation.score");
        String scoreLabel = firstStr(attrs, "gen_ai.evaluation.score.label", "evaluation.label");
        String explanation = firstStr(attrs, "gen_ai.evaluation.explanation", "evaluation.explanation");
        Boolean passed = null;
        if (attrs.get("studio.eval.passed") instanceof Boolean b) {
            passed = b;
        } else if (scoreLabel != null) {
            String low = scoreLabel.toLowerCase(Locale.ROOT);
            if (Set.of("pass", "passed", "true", "relevant", "safe").contains(low)) {
                passed = true;
            } else if (Set.of("fail", "failed", "false", "hallucinated", "unsafe").contains(low)) {
                passed = false;
            }
        }
        if (passed == null && scoreVal != null) {
            passed = scoreVal >= 0.5;
        }
        EvaluationData ev = new EvaluationData();
        ev.id = "eval-" + ScopeSecurityFilter.sha256Hex(traceId + ":" + spanId + ":" + name + ":" + createdAtMs + ":" + scoreVal).substring(0, 16);
        ev.traceId = traceId;
        ev.spanId = spanId;
        ev.runId = runId;
        ev.responseId = firstStr(attrs, "gen_ai.response.id");
        ev.name = name;
        ev.scoreValue = scoreVal;
        ev.scoreLabel = scoreLabel;
        ev.passed = passed;
        ev.explanation = explanation;
        ev.evaluatorType = "otel_event";
        ev.experimentId = firstStr(attrs, "studio.eval.experiment_id");
        ev.createdAtMs = createdAtMs;
        ev.metadata = new LinkedHashMap<>(attrs);
        return ev;
    }

    private Map<String, Object> parseJsonMap(byte[] rawBytes) {
        if (rawBytes == null || rawBytes.length == 0) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(rawBytes, new TypeReference<>() {});
        } catch (tools.jackson.core.JacksonException invalid) {
            throw new IllegalArgumentException("INVALID_JSON");
        }
    }
}
