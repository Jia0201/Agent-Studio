package io.agentstudio.observability.service;

import io.agentstudio.observability.config.ObservabilityProperties;
import io.agentstudio.observability.persistence.ObsMappers.ObsAnomalyMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsEvaluationMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsSpanStatMapper;
import io.agentstudio.observability.persistence.ObsMappers.ObsTraceMapper;
import io.agentstudio.observability.security.RequestScope;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.apache.ibatis.session.SqlSession;

/** SQL-backed aggregation queries for observability overview metrics and pipeline status. */
final class OverviewMetricsQuery {
    private final ObservabilityProperties properties;
    private final RedactionService redactionService;

    OverviewMetricsQuery(ObservabilityProperties properties, RedactionService redactionService) {
        this.properties = properties;
        this.redactionService = redactionService;
    }

    Map<String, Object> pipelineStatus(SqlSession session, RequestScope scope) {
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
    }

    Map<String, Object> overviewMetrics(SqlSession session, RequestScope scope) {
        ObsTraceMapper traceMapper = session.getMapper(ObsTraceMapper.class);
        ObsAnomalyMapper anomalyMapper = session.getMapper(ObsAnomalyMapper.class);
        ObsEvaluationMapper evalMapper = session.getMapper(ObsEvaluationMapper.class);
        ObsSpanStatMapper statMapper = session.getMapper(ObsSpanStatMapper.class);

        // Projection query skips MEDIUMTEXT input/output preview columns.
        List<Map<String, Object>> traces = traceMapper.overviewTraceMetrics(scope.tenantId(), scope.workspaceId());

        int count = traces.size();
        long totalSpans = 0, totalLlms = 0, totalTools = 0, errorTraces = 0;
        long inTok = 0, outTok = 0, cacheTok = 0, reasTok = 0, totTok = 0;
        double totalCost = 0.0, totalDuration = 0.0;
        List<Double> durations = new ArrayList<>(count);
        Map<LocalDate, DailyBucket> dailyMap = new TreeMap<>();

        for (Map<String, Object> t : traces) {
            totalSpans += longVal(t, "span_count");
            totalLlms += longVal(t, "llm_call_count");
            totalTools += longVal(t, "tool_call_count");
            boolean isErr = "error".equals(strVal(t, "status"));
            if (isErr) errorTraces++;
            inTok += longVal(t, "input_tokens");
            outTok += longVal(t, "output_tokens");
            cacheTok += longVal(t, "cache_read_tokens");
            reasTok += longVal(t, "reasoning_tokens");
            long traceTokens = longVal(t, "total_tokens");
            totTok += traceTokens;
            double c = dblVal(t, "cost_usd");
            double d = dblVal(t, "duration_ms");
            totalCost += c;
            totalDuration += d;
            durations.add(d);

            LocalDate day = Instant.ofEpochMilli(longVal(t, "start_time_ms")).atZone(ZoneOffset.UTC).toLocalDate();
            DailyBucket bucket = dailyMap.computeIfAbsent(day, k -> new DailyBucket());
            bucket.traces++;
            if (isErr) bucket.errors++;
            bucket.totalTokens += traceTokens;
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

        long crit = 0, warn = 0, info = 0, totalAnomalies = 0;
        for (Map<String, Object> row : anomalyMapper.severityCounts(scope.tenantId(), scope.workspaceId())) {
            String sev = strVal(row, "severity");
            long cnt = longVal(row, "cnt");
            totalAnomalies += cnt;
            if ("critical".equals(sev)) crit = cnt;
            else if ("warning".equals(sev)) warn = cnt;
            else if ("info".equals(sev)) info = cnt;
        }
        Map<String, Object> anomaliesSummary = new LinkedHashMap<>();
        anomaliesSummary.put("critical", crit);
        anomaliesSummary.put("warning", warn);
        anomaliesSummary.put("info", info);
        anomaliesSummary.put("total", totalAnomalies);

        Map<String, Object> evalAgg = evalMapper.evaluationSummary(scope.tenantId(), scope.workspaceId());
        long evalTotal = evalAgg == null ? 0L : longVal(evalAgg, "total");
        long scoreCnt = evalAgg == null ? 0L : longVal(evalAgg, "score_cnt");
        long passCnt = evalAgg == null ? 0L : longVal(evalAgg, "pass_cnt");
        Double avgScore = scoreCnt > 0 ? round4(dblVal(evalAgg, "score_sum") / scoreCnt) : null;
        Double passRate = passCnt > 0 ? round4((double) longVal(evalAgg, "pass_sum") / passCnt) : null;
        Map<String, Object> evalSummary = new LinkedHashMap<>();
        evalSummary.put("total", evalTotal);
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
