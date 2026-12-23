package io.agentstudio.observability.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Domain records for normalized OpenTelemetry GenAI & OpenInference spans,
 * evaluations, anomalies, logs, metrics, and trace summaries.
 */
public final class ObsDomainModels {
    private ObsDomainModels() {}

    public static class SpanEvent {
        public String name;
        public long timestampMs;
        public Map<String, Object> attributes = new LinkedHashMap<>();

        public SpanEvent() {}

        public SpanEvent(String name, long timestampMs, Map<String, Object> attributes) {
            this.name = name;
            this.timestampMs = timestampMs;
            this.attributes = attributes != null ? new LinkedHashMap<>(attributes) : new LinkedHashMap<>();
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("timestamp_ms", timestampMs);
            m.put("attributes", attributes);
            return m;
        }
    }

    public static class SpanData {
        public String spanId;
        public String traceId;
        public String parentSpanId;
        public String name = "unnamed-span";
        public String kind = "unknown";
        public String operationName;
        public String serviceName = "agent-studio";
        public String provider;
        public String model;
        public String agentId;
        public String agentName;
        public String sessionId;
        public String runId;
        public String toolName;
        public String status = "ok";
        public String statusMessage;
        public long startTimeMs;
        public long endTimeMs;
        public double durationMs;
        public long inputTokens;
        public long outputTokens;
        public long cacheReadTokens;
        public long cacheCreationTokens;
        public long reasoningTokens;
        public long totalTokens;
        public double costUsd;
        public String inputPreview;
        public String outputPreview;
        // Verified platform input for the dedicated row only. Never serialize these fields.
        public transient String turnQuery;
        public transient String turnReply;
        public String reasoningPreview;
        public Map<String, Object> attributes = new LinkedHashMap<>();
        public Map<String, Object> openinferenceAttributes = new LinkedHashMap<>();
        public List<SpanEvent> events = new ArrayList<>();
        public int redactedFields;
        public String sourceStandard = "otel_genai";

        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("span_id", spanId);
            m.put("trace_id", traceId);
            m.put("parent_span_id", parentSpanId);
            m.put("name", name);
            m.put("kind", kind);
            m.put("operation_name", operationName);
            m.put("service_name", serviceName);
            m.put("provider", provider);
            m.put("model", model);
            m.put("agent_id", agentId);
            m.put("agent_name", agentName);
            m.put("session_id", sessionId);
            m.put("run_id", runId);
            m.put("tool_name", toolName);
            m.put("status", status);
            m.put("status_message", statusMessage);
            m.put("start_time_ms", startTimeMs);
            m.put("end_time_ms", endTimeMs);
            m.put("duration_ms", durationMs);
            m.put("input_tokens", inputTokens);
            m.put("output_tokens", outputTokens);
            m.put("cache_read_tokens", cacheReadTokens);
            m.put("cache_creation_tokens", cacheCreationTokens);
            m.put("reasoning_tokens", reasoningTokens);
            m.put("total_tokens", totalTokens);
            m.put("cost_usd", costUsd);
            m.put("input_preview", inputPreview);
            m.put("output_preview", outputPreview);
            m.put("reasoning_preview", reasoningPreview);
            m.put("attributes", attributes);
            m.put("openinference_attributes", openinferenceAttributes);
            m.put("events", events.stream().map(SpanEvent::toMap).toList());
            m.put("redacted_fields", redactedFields);
            m.put("source_standard", sourceStandard);
            return m;
        }
    }

    public static class EvaluationData {
        public String id;
        public String traceId;
        public String spanId;
        public String runId;
        public String responseId;
        public String name;
        public Double scoreValue;
        public String scoreLabel;
        public Boolean passed;
        public String explanation;
        public String evaluatorType = "code";
        public String experimentId;
        public long createdAtMs;
        public Map<String, Object> metadata = new LinkedHashMap<>();

        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("trace_id", traceId);
            m.put("span_id", spanId);
            m.put("run_id", runId);
            m.put("response_id", responseId);
            m.put("name", name);
            m.put("score_value", scoreValue);
            m.put("score_label", scoreLabel);
            m.put("passed", passed);
            m.put("explanation", explanation);
            m.put("evaluator_type", evaluatorType);
            m.put("experiment_id", experimentId);
            m.put("created_at_ms", createdAtMs);
            m.put("metadata", metadata);
            return m;
        }
    }

    public static class AnomalyData {
        public String id;
        public String traceId;
        public String spanId;
        public String kind;
        public String severity;
        public String title;
        public String description;
        public long detectedAtMs;
        public Map<String, Object> metadata = new LinkedHashMap<>();

        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("trace_id", traceId);
            m.put("span_id", spanId);
            m.put("kind", kind);
            m.put("severity", severity);
            m.put("title", title);
            m.put("description", description);
            m.put("detected_at_ms", detectedAtMs);
            m.put("metadata", metadata);
            return m;
        }
    }

    public static class LogSignalData {
        public String sourceDigest;
        public long timestampMs;
        public String severity = "INFO";
        public String body = "";
        public String eventName;
        public String traceId;
        public String spanId;
        public String serviceName = "agent-studio";
        public Map<String, Object> attributes = new LinkedHashMap<>();

        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("timestamp_ms", timestampMs);
            m.put("severity", severity);
            m.put("body", body);
            m.put("event_name", eventName);
            m.put("trace_id", traceId);
            m.put("span_id", spanId);
            m.put("service_name", serviceName);
            m.put("attributes", attributes);
            return m;
        }
    }

    public static class MetricSignalData {
        public String sourceDigest;
        public String name;
        public String unit;
        public double value;
        public long timestampMs;
        public String serviceName = "agent-studio";
        public Map<String, Object> attributes = new LinkedHashMap<>();

        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("unit", unit);
            m.put("value", value);
            m.put("timestamp_ms", timestampMs);
            m.put("service_name", serviceName);
            m.put("attributes", attributes);
            return m;
        }
    }
}
