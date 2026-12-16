package io.agentstudio.observability.service;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.AnomalyData;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Deterministic runtime anomaly detector for Agent traces:
 * tool_loop, tool_error_cascade, high_latency, token_spike, cost_spike, excessive_depth, pii_redacted.
 */
@Service
public class AnomalyDetector {

    public List<AnomalyData> detect(String traceId, List<SpanData> spans, ObservabilityProperties props) {
        if (spans == null || spans.isEmpty()) {
            return List.of();
        }
        long nowMs = System.currentTimeMillis();
        List<AnomalyData> anomalies = new ArrayList<>();
        List<SpanData> ordered = new ArrayList<>(spans);
        ordered.sort(Comparator.comparingLong((SpanData s) -> s.startTimeMs)
                .thenComparing(s -> s.spanId == null ? "" : s.spanId));

        long minStart = ordered.stream().mapToLong(s -> s.startTimeMs).min().orElse(0L);
        long maxEnd = ordered.stream().mapToLong(s -> s.endTimeMs).max().orElse(minStart);
        double totalDuration = Math.max(0.0, (double) (maxEnd - minStart));
        long totalTokens = ordered.stream().mapToLong(s -> s.totalTokens).sum();
        double totalCost = ordered.stream().mapToDouble(s -> s.costUsd).sum();
        int totalRedacted = ordered.stream().mapToInt(s -> s.redactedFields).sum();

        // 1. Tool loop detection
        List<SpanData> toolSpans = ordered.stream().filter(s -> "tool".equals(s.kind)).toList();
        if (toolSpans.size() >= props.getToolLoopThreshold()) {
            int streak = 1;
            for (int i = 1; i < toolSpans.size(); i++) {
                SpanData prev = toolSpans.get(i - 1);
                SpanData curr = toolSpans.get(i);
                String prevKey = (prev.toolName != null ? prev.toolName : prev.name) + "::" + (prev.inputPreview == null ? "" : prev.inputPreview);
                String currKey = (curr.toolName != null ? curr.toolName : curr.name) + "::" + (curr.inputPreview == null ? "" : curr.inputPreview);
                if (currKey.equals(prevKey)) {
                    streak++;
                    if (streak == props.getToolLoopThreshold()) {
                        String tool = curr.toolName != null ? curr.toolName : curr.name;
                        anomalies.add(build(traceId, curr.spanId, "tool_loop", "critical",
                                "检测到工具死循环：" + tool,
                                "工具 `" + tool + "` 连续重复调用至少 " + streak + " 次且参数相似，疑似陷入死循环。",
                                nowMs, Map.of("tool_name", tool, "streak", streak)));
                    }
                } else {
                    streak = 1;
                }
            }
        }

        // 2. Tool error cascade
        long toolErrors = toolSpans.stream().filter(s -> "error".equals(s.status)).count();
        if (toolErrors >= 2) {
            anomalies.add(build(traceId, null, "tool_error_cascade", "warning",
                    "工具连续报错 (" + toolErrors + " 次)",
                    "单条链路内共发生 " + toolErrors + " 次工具调用失败，建议排查上游 MCP/工具契约或重试策略。",
                    nowMs, Map.of("tool_error_count", toolErrors)));
        }

        // 3. High latency
        if (totalDuration >= props.getLatencyThresholdMs()) {
            anomalies.add(build(traceId, null, "high_latency",
                    totalDuration >= props.getLatencyThresholdMs() * 2 ? "critical" : "warning",
                    String.format("链路高延迟 (%.0f ms)", totalDuration),
                    String.format("端到端耗时 %.0f ms，超过告警阈值 %.0f ms。", totalDuration, props.getLatencyThresholdMs()),
                    nowMs, Map.of("duration_ms", totalDuration, "threshold_ms", props.getLatencyThresholdMs())));
        }

        // 4. Token spike
        if (totalTokens >= props.getTokenSpikeThreshold()) {
            anomalies.add(build(traceId, null, "token_spike",
                    totalTokens >= props.getTokenSpikeThreshold() * 2L ? "critical" : "warning",
                    "Token 消耗突增 (" + totalTokens + ")",
                    "单条链路总消耗 " + totalTokens + " tokens，超过阈值 " + props.getTokenSpikeThreshold() + "。",
                    nowMs, Map.of("total_tokens", totalTokens, "threshold", props.getTokenSpikeThreshold())));
        }

        // 5. Cost spike
        if (totalCost >= props.getCostSpikeUsd()) {
            anomalies.add(build(traceId, null, "cost_spike", "warning",
                    String.format("单次执行成本偏高 ($%.4f)", totalCost),
                    String.format("估算总成本 $%.4f，超过预算阈值 $%.4f。", totalCost, props.getCostSpikeUsd()),
                    nowMs, Map.of("cost_usd", totalCost, "threshold_usd", props.getCostSpikeUsd())));
        }

        // 6. Excessive nesting depth
        int maxDepth = computeMaxDepth(ordered);
        if (maxDepth >= props.getMaxDepthThreshold()) {
            anomalies.add(build(traceId, null, "excessive_depth", "warning",
                    "调用嵌套层级过深 (" + maxDepth + " 层)",
                    "Span 树最大深度达到 " + maxDepth + "，超过阈值 " + props.getMaxDepthThreshold() + "。",
                    nowMs, Map.of("max_depth", maxDepth, "threshold", props.getMaxDepthThreshold())));
        }

        // 7. PII / Credential redacted notice
        if (totalRedacted > 0) {
            anomalies.add(build(traceId, null, "pii_redacted", "info",
                    "已自动脱敏敏感字段 (" + totalRedacted + " 处)",
                    "采集边界自动拦截并脱敏了 " + totalRedacted + " 处凭据或个人敏感信息。",
                    nowMs, Map.of("redacted_fields", totalRedacted)));
        }

        return anomalies;
    }

    private static int computeMaxDepth(List<SpanData> spans) {
        Map<String, String> parentOf = new HashMap<>();
        for (SpanData s : spans) {
            if (s.spanId != null) {
                parentOf.put(s.spanId, s.parentSpanId);
            }
        }
        int best = 1;
        for (SpanData s : spans) {
            int depth = 1;
            String curr = s.parentSpanId;
            Set<String> visited = new HashSet<>();
            while (curr != null && !curr.isEmpty() && parentOf.containsKey(curr) && visited.add(curr)) {
                depth++;
                curr = parentOf.get(curr);
            }
            if (depth > best) {
                best = depth;
            }
        }
        return best;
    }

    private static AnomalyData build(
            String traceId,
            String spanId,
            String kind,
            String severity,
            String title,
            String description,
            long detectedAtMs,
            Map<String, Object> metadata) {
        AnomalyData a = new AnomalyData();
        String hash = ScopeSecurityFilter.sha256Hex(traceId + ":" + kind + ":" + (spanId == null ? "" : spanId));
        a.id = "anom-" + hash.substring(0, 16);
        a.traceId = traceId;
        a.spanId = spanId;
        a.kind = kind;
        a.severity = severity;
        a.title = title;
        a.description = description;
        a.detectedAtMs = detectedAtMs;
        a.metadata = new LinkedHashMap<>(metadata);
        return a;
    }
}
