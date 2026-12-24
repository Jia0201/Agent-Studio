package io.agentstudio.observability.service;

import static io.agentstudio.observability.service.OtlpValueCodec.*;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.model.ObsDomainModels.SpanData;
import io.agentstudio.observability.security.ScopeSecurityFilter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Normalizes Agent Studio native runtime events (/v1/ingest/studio-events) into unified spans. */
final class StudioEventNormalizer {
    private final PricingService pricingService;
    private final RedactionService redactionService;

    StudioEventNormalizer(PricingService pricingService, RedactionService redactionService) {
        this.pricingService = pricingService;
        this.redactionService = redactionService;
    }

    List<SpanData> normalize(Map<String, Object> body, ObservabilityProperties cfg) {
        String sessionId = asStr(body.get("session_id"));
        String runId = asStr(body.get("run_id"));
        if (sessionId == null || runId == null) {
            throw new IllegalArgumentException("INVALID_STUDIO_EVENTS");
        }
        List<Map<String, Object>> events = asMapList(body.get("events"));
        if (cfg.isMysql() && events.isEmpty()) {
            throw new IllegalArgumentException("NO_RECORDED_RUN_EVENTS");
        }
        String traceId = firstNonBlank(asStr(body.get("trace_id")),
                ScopeSecurityFilter.sha256Hex(sessionId + ":" + runId).substring(0, 32));
        String rootSpanId = ScopeSecurityFilter.sha256Hex(traceId + ":root").substring(0, 16);
        String serviceName = firstNonBlank(asStr(body.get("service_name")), "studio-agent-java");
        String appId = asStr(body.get("application_id"));
        String appName = asStr(body.get("application_name"));

        long nowMs = System.currentTimeMillis();
        long rootStart = nowMs;
        long rootEnd = nowMs;
        Object rootInput = null;
        Object rootOutput = null;
        String rootStatus = "ok";
        String rootError = null;
        List<SpanData> spans = new ArrayList<>();
        Map<String, Map<String, Object>> pending = new LinkedHashMap<>();

        for (int idx = 0; idx < events.size(); idx++) {
            Map<String, Object> ev = events.get(idx);
            String evType = firstNonBlank(asStr(ev.get("eventType")), asStr(ev.get("type")), "unknown");
            Map<String, Object> payload = asMap(ev.get("payload"));
            Map<String, Object> metadata = asMap(payload.get("metadata"));
            Map<String, Object> evidence = asMap(metadata.get("studio.model.evidence"));
            long ts = isoToMs(firstObj(payload, "occurred_at") != null ? payload.get("occurred_at")
                    : (ev.get("occurredAt") != null ? ev.get("occurredAt") : ev.get("createdAt")),
                    cfg.isMysql() ? -1L : nowMs + idx);
            if (ts < 0) {
                throw new IllegalArgumentException("MISSING_EVENT_TIMESTAMP");
            }
            if (idx == 0) {
                rootStart = ts;
                rootEnd = ts;
            }
            rootStart = Math.min(rootStart, ts);
            rootEnd = Math.max(rootEnd, ts);

            String callId = firstNonBlank(asStr(ev.get("spanId")), asStr(payload.get("callId")),
                    asStr(evidence.get("reply_id")), asStr(payload.get("toolCallId")), "ev-" + idx);
            String parentId = firstNonBlank(asStr(ev.get("parentSpanId")), asStr(payload.get("parentCallId")), rootSpanId);

            if ("session.run_started".equals(evType) || "run.started".equals(evType)) {
                rootStart = ts;
                rootInput = payload.getOrDefault("input", payload.get("text"));
            } else if ("span.model_request_start".equals(evType) || "model.call.started".equals(evType)) {
                Map<String, Object> reqEv = asMap(evidence.get("request"));
                String model = firstNonBlank(asStr(reqEv.get("model")), asStr(payload.get("model")));
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("span_id", ScopeSecurityFilter.sha256Hex(traceId + ":model:" + callId).substring(0, 16));
                p.put("parent_span_id", parentId);
                p.put("model", model);
                p.put("provider", asStr(payload.get("provider")));
                p.put("start_ms", ts);
                p.put("input", reqEv.isEmpty() ? payload.get("request") : reqEv);
                pending.put("model:" + callId, p);
            } else if ("span.model_request_end".equals(evType) || "model.call.completed".equals(evType)) {
                Map<String, Object> p = pending.remove("model:" + callId);
                long start = p != null ? (Long) p.get("start_ms") : ts;
                String model = p != null ? asStr(p.get("model")) : asStr(payload.get("model"));
                String provider = p != null ? asStr(p.get("provider")) : asStr(payload.get("provider"));
                Map<String, Object> usage = asMap(payload.get("usage"));
                long inTok = firstLong(usage, "inputTokens", "input_tokens", "prompt_tokens");
                long outTok = firstLong(usage, "outputTokens", "output_tokens", "completion_tokens");
                long cacheTok = firstLong(usage, "cacheTokens", "cache_read_input_tokens");
                long reasonTok = firstLong(usage, "reasoningTokens", "reasoning_tokens");
                long totTok = firstLong(usage, "totalTokens", "total_tokens");
                if (totTok <= 0) {
                    totTok = inTok + outTok + reasonTok;
                }
                SpanData llm = new SpanData();
                llm.spanId = p != null ? asStr(p.get("span_id")) : ScopeSecurityFilter.sha256Hex(traceId + ":model:" + callId).substring(0, 16);
                llm.traceId = traceId;
                llm.parentSpanId = p != null ? asStr(p.get("parent_span_id")) : parentId;
                llm.name = model != null ? "chat " + model : "chat";
                llm.kind = "llm";
                llm.operationName = "chat";
                llm.serviceName = serviceName;
                llm.model = model;
                llm.provider = provider;
                llm.agentId = appId;
                llm.agentName = appName;
                llm.sessionId = sessionId;
                llm.runId = runId;
                llm.status = "ok";
                llm.startTimeMs = start;
                llm.endTimeMs = Math.max(start, ts);
                llm.durationMs = Math.max(0.0, (double) (llm.endTimeMs - llm.startTimeMs));
                llm.inputTokens = inTok;
                llm.outputTokens = outTok;
                llm.cacheReadTokens = cacheTok;
                llm.reasoningTokens = reasonTok;
                llm.totalTokens = totTok;
                llm.costUsd = pricingService.estimateCostUsd(model, inTok, outTok, cacheTok, reasonTok);
                if (cfg.isCaptureContent()) {
                    llm.inputPreview = redactionService.boundedPreview(p != null ? p.get("input") : null, cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();
                    llm.outputPreview = redactionService.boundedPreview(evidence.getOrDefault("response", payload.get("response")), cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();
                }
                llm.sourceStandard = "studio_native";
                spans.add(llm);
            } else if ("agent.tool_use".equals(evType) || "tool.operation.started".equals(evType)) {
                String toolName = firstNonBlank(asStr(payload.get("toolName")), asStr(payload.get("name")), "unknown_tool");
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("span_id", ScopeSecurityFilter.sha256Hex(traceId + ":tool:" + callId).substring(0, 16));
                p.put("parent_span_id", parentId);
                p.put("tool_name", toolName);
                p.put("start_ms", ts);
                p.put("input", payload.getOrDefault("arguments", payload.get("input")));
                pending.put("tool:" + callId, p);
            } else if ("agent.tool_result".equals(evType) || "tool.operation.succeeded".equals(evType)
                    || "tool.operation.failed".equals(evType) || "tool.operation.completed".equals(evType)) {
                Map<String, Object> p = pending.remove("tool:" + callId);
                String toolName = firstNonBlank(p != null ? asStr(p.get("tool_name")) : null, asStr(payload.get("toolName")), asStr(payload.get("name")), "unknown_tool");
                long start = p != null ? (Long) p.get("start_ms") : ts;
                boolean isError = "tool.operation.failed".equals(evType) || Boolean.TRUE.equals(payload.get("isError")) || payload.get("error") != null;
                SpanData tool = new SpanData();
                tool.spanId = p != null ? asStr(p.get("span_id")) : ScopeSecurityFilter.sha256Hex(traceId + ":tool:" + callId + ":" + idx).substring(0, 16);
                tool.traceId = traceId;
                tool.parentSpanId = p != null ? asStr(p.get("parent_span_id")) : parentId;
                tool.name = "execute_tool " + toolName;
                tool.kind = "tool";
                tool.operationName = "execute_tool";
                tool.serviceName = serviceName;
                tool.toolName = toolName;
                tool.agentId = appId;
                tool.agentName = appName;
                tool.sessionId = sessionId;
                tool.runId = runId;
                tool.status = isError ? "error" : "ok";
                tool.statusMessage = asStr(payload.get("error"));
                tool.startTimeMs = start;
                tool.endTimeMs = Math.max(start, ts);
                tool.durationMs = Math.max(0.0, (double) (tool.endTimeMs - tool.startTimeMs));
                if (cfg.isCaptureContent()) {
                    tool.inputPreview = redactionService.boundedPreview(p != null ? p.get("input") : null, cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();
                    tool.outputPreview = redactionService.boundedPreview(payload.getOrDefault("result", payload.get("output")), cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();
                }
                tool.sourceStandard = "studio_native";
                spans.add(tool);
            } else if ("session.run_finished".equals(evType) || "run.completed".equals(evType) || "run.failed".equals(evType)) {
                rootEnd = Math.max(rootEnd, ts);
                rootOutput = payload.getOrDefault("output", payload.get("text"));
                if ("run.failed".equals(evType) || payload.get("error") != null) {
                    rootStatus = "error";
                    rootError = asStr(payload.get("error"));
                }
            }
        }

        SpanData root = new SpanData();
        root.spanId = rootSpanId;
        root.traceId = traceId;
        root.name = "invoke_agent " + firstNonBlank(appName, appId, "Agent");
        root.kind = "agent";
        root.operationName = "invoke_agent";
        root.serviceName = serviceName;
        root.agentId = appId;
        root.agentName = appName;
        root.sessionId = sessionId;
        root.runId = runId;
        root.status = rootStatus;
        root.statusMessage = rootError;
        root.startTimeMs = rootStart;
        root.endTimeMs = Math.max(rootStart, rootEnd);
        root.durationMs = Math.max(0.0, (double) (root.endTimeMs - root.startTimeMs));
        if (cfg.isCaptureContent()) {
            root.inputPreview = redactionService.boundedPreview(rootInput, cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();
            root.outputPreview = redactionService.boundedPreview(rootOutput, cfg.getMaxPayloadChars(), cfg.isRedactPii()).value();
        }
        root.sourceStandard = "studio_native";
        spans.add(0, root);
        return spans;
    }
}
