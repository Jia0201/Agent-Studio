package io.agentstudio.observability.web;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.EvaluationData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import io.agentstudio.observability.security.TurnAccess;
import io.agentstudio.observability.service.ObservabilityIngestService;
import io.agentstudio.observability.service.ObservabilityQueryService;
import io.agentstudio.observability.service.OtlpNormalizer;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class TelemetryController {
    private final ObservabilityProperties properties;
    private final OtlpNormalizer normalizer;
    private final ObservabilityIngestService ingestService;
    private final ObservabilityQueryService queryService;

    public TelemetryController(
            ObservabilityProperties properties,
            OtlpNormalizer normalizer,
            ObservabilityIngestService ingestService,
            ObservabilityQueryService queryService) {
        this.properties = properties;
        this.normalizer = normalizer;
        this.ingestService = ingestService;
        this.queryService = queryService;
    }

    @GetMapping("/healthz")
    public Map<String, Object> healthz() {
        return Map.of("status", "ok", "service", "studio-observability", "runtime", "java", "version", "0.1.0");
    }

    @GetMapping("/readyz")
    public Map<String, Object> readyz() {
        if (!queryService.isReady()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "NOT_READY");
        }
        return Map.of("status", "ready", "service", "studio-observability", "runtime", "java");
    }

    @PostMapping("/v1/traces")
    public Map<String, Object> ingestOtlpTraces(@RequestBody(required = false) byte[] body) {
        enforceBodySize(body);
        try {
            var parsed = normalizer.parseOtlpTraces(body, properties);
            int anomalies = ingestService.ingest(parsed.spans(), parsed.evaluations(), List.of(), List.of());
            return Map.of(
                    "partialSuccess", Map.of(),
                    "ingested", Map.of(
                            "spans", parsed.spans().size(),
                            "evaluations", parsed.evaluations().size(),
                            "anomalies", anomalies));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OTLP_TRACES");
        }
    }

    @PostMapping("/v1/logs")
    public Map<String, Object> ingestOtlpLogs(@RequestBody(required = false) byte[] body) {
        enforceBodySize(body);
        try {
            var parsed = normalizer.parseOtlpLogs(body, properties);
            ingestService.ingest(List.of(), parsed.evaluations(), parsed.logs(), List.of());
            return Map.of(
                    "partialSuccess", Map.of(),
                    "ingested", Map.of(
                            "logs", parsed.logs().size(),
                            "evaluations", parsed.evaluations().size()));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OTLP_LOGS");
        }
    }

    @PostMapping("/v1/metrics")
    public Map<String, Object> ingestOtlpMetrics(@RequestBody(required = false) byte[] body) {
        enforceBodySize(body);
        try {
            var points = normalizer.parseOtlpMetrics(body, properties);
            ingestService.ingest(List.of(), List.of(), List.of(), points);
            return Map.of(
                    "partialSuccess", Map.of(),
                    "ingested", Map.of("data_points", points.size()));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OTLP_METRICS");
        }
    }

    @PostMapping("/v1/spans")
    public Map<String, Object> ingestDirectSpans(HttpServletRequest request, @RequestBody byte[] body) {
        enforceBodySize(body);
        boolean signedTurn = TurnAccess.verifyIngest(properties, request, body);
        List<SpanData> spans = normalizer.parseDirectBatch(body, properties, signedTurn);
        int anomalies = ingestService.ingest(spans, List.of(), List.of(), List.of());
        return Map.of("ingested", Map.of("spans", spans.size(), "anomalies", anomalies));
    }

    @PostMapping("/v1/ingest/studio-events")
    public Map<String, Object> ingestStudioEvents(@RequestBody Map<String, Object> body) {
        List<SpanData> spans = normalizer.normalizeStudioEvents(body, properties);
        int anomalies = ingestService.ingest(spans, List.of(), List.of(), List.of());
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("trace_id", spans.isEmpty() ? null : spans.get(0).traceId);
        resp.put("ingested_spans", spans.size());
        resp.put("detected_anomalies", anomalies);
        return resp;
    }

    @PostMapping("/v1/evaluations")
    public ResponseEntity<Map<String, Object>> ingestEvaluation(@RequestBody Map<String, Object> body) {
        String traceId = body.get("trace_id") instanceof String s ? s.trim() : "";
        String name = body.get("name") instanceof String s ? s.trim() : "";
        if (traceId.isEmpty() || name.isEmpty() || name.length() > 120) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "INVALID_REQUEST");
        }
        long nowMs = System.currentTimeMillis();
        EvaluationData ev = new EvaluationData();
        ev.traceId = traceId;
        ev.spanId = asNullableString(body.get("span_id"));
        ev.runId = asNullableString(body.get("run_id"));
        ev.responseId = asNullableString(body.get("response_id"));
        ev.name = name;
        ev.scoreValue = body.get("score_value") instanceof Number n ? n.doubleValue() : null;
        ev.scoreLabel = asNullableString(body.get("score_label"));
        ev.passed = body.get("passed") instanceof Boolean b ? b : null;
        ev.explanation = asNullableString(body.get("explanation"));
        ev.evaluatorType = body.get("evaluator_type") instanceof String s && !s.isBlank() ? s : "code";
        ev.experimentId = asNullableString(body.get("experiment_id"));
        ev.createdAtMs = nowMs;
        if (body.get("metadata") instanceof Map<?, ?> meta) {
            Map<String, Object> copied = new LinkedHashMap<>();
            meta.forEach((k, v) -> copied.put(String.valueOf(k), v));
            ev.metadata = copied;
        }
        String digest = ScopeSecurityFilter.sha256Hex(traceId + ":" + ev.spanId + ":" + name + ":" + ev.experimentId + ":" + nowMs);
        ev.id = "eval-" + digest.substring(0, 16);
        ingestService.ingest(List.of(), List.of(ev), List.of(), List.of());
        return ResponseEntity.status(HttpStatus.CREATED).body(ev.toApiMap());
    }

    @GetMapping("/v1/evaluations")
    public Map<String, Object> listEvaluations(
            @RequestParam(name = "trace_id", required = false) String traceId,
            @RequestParam(name = "experiment_id", required = false) String experimentId,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        return queryService.listEvaluations(traceId, experimentId, limit);
    }

    @GetMapping("/v1/agents")
    public Map<String, Object> agents(@RequestParam MultiValueMap<String, String> params) {
        return queryService.listAgents(params.getFirst("q"), pageParameter(params, "limit", 12),
                pageParameter(params, "offset", 0));
    }

    @GetMapping("/v1/calls")
    public Map<String, Object> calls(
            @RequestParam(name = "has_anomalies", required = false) Boolean hasAnomalies,
            @RequestParam MultiValueMap<String, String> params) {
        return queryService.listCalls(params.getFirst("q"), params.getFirst("status"),
                agentFilter(params.getFirst("agent_id"), params), hasAnomalies,
                pageParameter(params, "limit", 12), pageParameter(params, "offset", 0));
    }

    @GetMapping("/v1/traces")
    public Map<String, Object> listTraces(
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "service", required = false) String service,
            @RequestParam(name = "agent_id", required = false) String agentId,
            @RequestParam(name = "model", required = false) String model,
            @RequestParam(name = "has_anomalies", required = false) Boolean hasAnomalies,
            @RequestParam MultiValueMap<String, String> params) {
        return queryService.listTraces(q, status, service, agentFilter(agentId, params), model, hasAnomalies,
                pageParameter(params, "limit", 50), pageParameter(params, "offset", 0));
    }

    private static String agentFilter(String agentId, MultiValueMap<String, String> params) {
        if (params.containsKey("missing_agent")) {
            if (agentId != null || !List.of("true").equals(params.get("missing_agent")))
                throw new IllegalArgumentException("INVALID_AGENT_FILTER");
            agentId = "";
        } else if (agentId != null && agentId.isBlank()) {
            agentId = null;
        }
        return agentId;
    }

    private static int pageParameter(MultiValueMap<String, String> params, String key, int fallback) {
        List<String> values = params.get(key);
        if (values == null) return fallback;
        if (values.size() != 1 || !values.get(0).matches("[0-9]+")) {
            throw new IllegalArgumentException("INVALID_TRACE_PAGE");
        }
        try {
            return Integer.parseInt(values.get(0));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("INVALID_TRACE_PAGE");
        }
    }

    @GetMapping("/v1/traces/{traceId}")
    public Map<String, Object> getTrace(@PathVariable("traceId") String traceId) {
        Map<String, Object> detail = queryService.getTraceDetail(traceId);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "TRACE_NOT_FOUND");
        }
        return detail;
    }

    @GetMapping("/v1/traces/{traceId}/signals")
    public Map<String, Object> getTraceSignals(
            @PathVariable("traceId") String traceId,
            @RequestParam(name = "after", defaultValue = "0") long after,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        return queryService.listSignalsForTrace(traceId, after, limit);
    }

    @GetMapping("/v1/runs/{runId}")
    public Map<String, Object> getTraceByRun(@PathVariable("runId") String runId) {
        Map<String, Object> detail = queryService.findTraceByRunId(runId);
        if (detail == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "RUN_TRACE_NOT_FOUND");
        }
        return detail;
    }

    @GetMapping("/v1/anomalies")
    public Map<String, Object> listAnomalies(
            @RequestParam(name = "severity", required = false) String severity,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        return queryService.listAnomalies(severity, limit);
    }

    @GetMapping("/v1/metrics/overview")
    public Map<String, Object> overviewMetrics() {
        return queryService.getOverviewMetrics();
    }

    @GetMapping("/v1/pipeline/status")
    public Map<String, Object> pipelineStatus() {
        return queryService.pipelineStatus();
    }

    @GetMapping("/v1/config/otlp-snippets")
    public Map<String, Object> otlpSnippets(HttpServletRequest request) {
        String base = properties.isProduction()
                ? "${STUDIO_OBS_URL}"
                : request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("otlp_http_endpoint", base);
        out.put("ingestion_mode", "structured_otlp_push");
        out.put("java_otel_agent",
                "export OTEL_SERVICE_NAME=studio-agent-java\n"
                        + "export OTEL_EXPORTER_OTLP_PROTOCOL=http/json\n"
                        + "export OTEL_EXPORTER_OTLP_ENDPOINT=" + base + "\n"
                        + "export OTEL_TRACES_EXPORTER=otlp\n"
                        + "export OTEL_METRICS_EXPORTER=otlp");
        out.put("claude_code",
                "export CLAUDE_CODE_ENABLE_TELEMETRY=1\n"
                        + "export OTEL_TRACES_EXPORTER=otlp\n"
                        + "export OTEL_METRICS_EXPORTER=otlp\n"
                        + "export OTEL_LOGS_EXPORTER=otlp\n"
                        + "export OTEL_EXPORTER_OTLP_PROTOCOL=http/json\n"
                        + "export OTEL_EXPORTER_OTLP_ENDPOINT=" + base);
        out.put("google_adk",
                "export OTEL_EXPORTER_OTLP_PROTOCOL=http/json\n"
                        + "export OTEL_EXPORTER_OTLP_ENDPOINT=" + base + "\n"
                        + "export OTEL_SERVICE_NAME=adk-agent");
        out.put("openai_agents_sdk",
                "OTLP_ENDPOINT=" + base + "/v1/traces\n"
                        + "# Configure OpenTelemetry OTLP HTTP exporter or OpenInference instrumentor");
        out.put("direct_structured_push", "POST " + base + "/v1/spans");
        out.put("studio_native_sync", "POST " + base + "/v1/ingest/studio-events");
        return out;
    }

    private void enforceBodySize(byte[] body) {
        if (body != null && body.length > properties.getMaxRequestBytes()) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "REQUEST_TOO_LARGE");
        }
    }

    private static String asNullableString(Object value) {
        if (value == null) return null;
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : s;
    }
}
