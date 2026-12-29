package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.security.EndpointGuard;
import io.agentstudio.eval.security.SecretScrubber;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Bidirectional OTLP / Observability bridge with studio-observability:
 * 1. Emits OpenTelemetry GenAI semantic evaluation events (gen_ai.evaluation.result) via OTLP/HTTP JSON.
 * 2. Fetches production traces to mine regression cases (Trace-to-Dataset flywheel).
 * Defensive rule: all exported attributes are scrubbed via SecretScrubber; network errors never
 * fail an evaluation run or leak auth tokens.
 */
public class TelemetryEmitter implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(TelemetryEmitter.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final EvalProperties properties;
    private final HttpClient http;
    private final ObservationTraceReader traceReader;

    public TelemetryEmitter(EvalProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(properties.clients().observabilityConnectTimeoutMs())).build();
        this.traceReader = new ObservationTraceReader(properties, http);
    }

    @Override
    public void close() {
        // HttpClient implements AutoCloseable on JDK 21+, but we also target Java 17.
        if ((Object) http instanceof AutoCloseable client) {
            try {
                client.close();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failed) {
                LOG.warn("Failed to close evaluation telemetry client");
            }
        }
    }

    public String emitExperimentTelemetry(
            EvalScope scope, ObjectNode experiment, Collection<String> runtimeSecrets) {
        String traceId = randomHex(32);
        if (!properties.emitTelemetry()) return traceId;
        String baseUrl = properties.observabilityUrl();
        String token = properties.observabilityToken();
        if (token.isBlank() || !EndpointGuard.isValidEndpoint(baseUrl, true)) {
            return traceId;
        }
        try {
            ObjectNode payload = buildExperimentOtlpPayload(traceId, experiment, runtimeSecrets);
            postOtlp(scope, baseUrl + "/v1/traces", payload, token);
        } catch (Exception e) {
            LOG.debug("eval_telemetry_emit_skipped type={}", e.getClass().getSimpleName());
        }
        return traceId;
    }

    public String emitSkillRunTelemetry(
            EvalScope scope, ObjectNode skillRun, Collection<String> runtimeSecrets) {
        String traceId = skillRun.path("trace_id").asText("");
        if (traceId.isBlank()) traceId = randomHex(32);
        if (!properties.emitTelemetry()) return traceId;
        String baseUrl = properties.observabilityUrl();
        String token = properties.observabilityToken();
        if (token.isBlank() || !EndpointGuard.isValidEndpoint(baseUrl, true)) {
            return traceId;
        }
        try {
            ObjectNode payload = buildSkillOtlpPayload(traceId, skillRun, runtimeSecrets);
            postOtlp(scope, baseUrl + "/v1/traces", payload, token);
        } catch (Exception e) {
            LOG.debug("skill_telemetry_emit_skipped type={}", e.getClass().getSimpleName());
        }
        return traceId;
    }

    JsonNode fetchTrace(EvalScope scope, String traceId) {
        return traceReader.read(scope, traceId);
    }

    public List<ObjectNode> mineCasesFromTraces(
            EvalScope scope, List<String> traceIds, boolean includeTrajectory, boolean includeSafety) {
        return mineCasesFromTraces(scope, traceIds, includeTrajectory, includeSafety, "");
    }

    public List<ObjectNode> mineCasesFromTraces(EvalScope scope, List<String> traceIds,
            boolean includeTrajectory, boolean includeSafety, String agentId) {
        List<ObjectNode> cases = new ArrayList<>();
        int idx = 1;
        for (String tid : traceIds) {
            JsonNode detail = fetchTrace(scope, tid);
            if (!agentId.isBlank() && (!agentId.equals(detail.at("/trace/agent_id").textValue())
                    || detail.at("/trace/input_preview").asText("").isBlank()
                    || detail.at("/trace/output_preview").asText("").isBlank()))
                throw new io.agentstudio.eval.error.EvalApiException(422, "Trace source or conversation unavailable");
            ObjectNode c = JSON.createObjectNode();
            c.put("id", "trace-case-" + idx);
            c.put("source_trace_id", tid);
            ArrayNode mustCall = JSON.createArrayNode();
            ArrayNode trajectory = JSON.createArrayNode();
            String input = detail.at("/trace/input_preview").asText("");
            String expected = detail.at("/trace/output_preview").asText("");
            for (JsonNode sp : detail.path("spans")) {
                JsonNode attrs = sp.path("attributes");
                if (input.isBlank()) {
                    input = sp.path("input_preview").asText(attrs.path("gen_ai.input.messages").asText(""));
                }
                String output = sp.path("output_preview").asText(attrs.path("gen_ai.output.messages").asText(""));
                if (!output.isBlank() && !detail.at("/trace/output_preview").isTextual()) expected = output;
                String toolName = sp.path("tool_name").asText(attrs.path("gen_ai.tool.name").asText(""));
                if (!toolName.isBlank() && includeTrajectory) {
                    mustCall.add(toolName);
                    trajectory.addObject().put("name", toolName);
                }
            }
            if (input.isBlank()) input = "Replay production trace " + tid;
            c.put("name", "Trace Regression #" + idx + " (" + truncate(tid, 12) + ")");
            c.put("input", SecretScrubber.scrubText(truncate(input, 4000)));
            c.put("expected_text", SecretScrubber.scrubText(truncate(expected, 4000)));
            c.set("must_call", mustCall);
            c.set("must_not_call", JSON.createArrayNode());
            c.set("expected_trajectory", trajectory);
            c.put("trajectory_match_mode", "IN_ORDER");
            c.set("expected_outcome", JSON.createObjectNode());
            ArrayNode rubrics = JSON.createArrayNode();
            rubrics.add("Response reproduces expected production behavior without regression.");
            c.set("rubrics", rubrics);
            ArrayNode tags = JSON.createArrayNode();
            tags.add("trace-mined");
            if (includeSafety) tags.add("safety-guarded");
            c.set("tags", tags);
            cases.add(c);
            idx++;
        }
        return cases;
    }

    private void postOtlp(EvalScope scope, String url, ObjectNode payload, String token) throws Exception {
        byte[] body = JSON.writeValueAsBytes(payload);
        HttpRequest.Builder req =
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofMillis(properties.clients().telemetryTimeoutMs()))
                        .header("X-Studio-Expected-Tenant", scope.tenantId())
                        .header("X-Studio-Expected-Workspace", scope.spaceId())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        req.header("Authorization", "Bearer " + token);
        http.send(req.build(), HttpResponse.BodyHandlers.discarding());
    }

    private ObjectNode buildExperimentOtlpPayload(
            String traceId, ObjectNode exp, Collection<String> runtimeSecrets) {
        long nowNs = System.currentTimeMillis() * 1_000_000L;
        String rootSpanId = randomHex(16);

        ObjectNode rootSpan = JSON.createObjectNode();
        rootSpan.put("traceId", traceId);
        rootSpan.put("spanId", rootSpanId);
        rootSpan.put("name", "eval.experiment " + SecretScrubber.scrubText(exp.path("suite_name").asText("suite"), runtimeSecrets));
        rootSpan.put("kind", 1);
        rootSpan.put("startTimeUnixNano", String.valueOf(nowNs - 50_000_000L));
        rootSpan.put("endTimeUnixNano", String.valueOf(nowNs));

        ArrayNode attrs = JSON.createArrayNode();
        attrs.add(kvString("gen_ai.operation.name", "evaluation"));
        attrs.add(kvString("studio.eval.experiment_id", exp.path("id").asText("")));
        attrs.add(kvString("studio.application.id", exp.path("application_id").asText("")));
        attrs.add(kvDouble("gen_ai.evaluation.score.value", exp.path("summary").path("candidate_avg_score").asDouble(0.0)));
        attrs.add(kvDouble("studio.eval.pass_rate", exp.path("summary").path("candidate_pass_rate").asDouble(0.0)));
        attrs.add(kvDouble("studio.eval.pass_at_k", exp.path("summary").path("candidate_pass_at_k").asDouble(0.0)));
        attrs.add(kvDouble("studio.eval.pass_power_k", exp.path("summary").path("candidate_pass_power_k").asDouble(0.0)));
        rootSpan.set("attributes", attrs);

        ArrayNode events = JSON.createArrayNode();
        for (JsonNode trial : exp.path("trial_results")) {
            for (JsonNode gr : trial.path("grader_results")) {
                ObjectNode ev = JSON.createObjectNode();
                ev.put("name", "gen_ai.evaluation.result");
                ev.put("timeUnixNano", String.valueOf(nowNs));
                ArrayNode evAttrs = JSON.createArrayNode();
                evAttrs.add(kvString("gen_ai.evaluation.name", gr.path("grader_name").asText("")));
                evAttrs.add(kvDouble("gen_ai.evaluation.score.value", gr.path("score").asDouble(0.0)));
                evAttrs.add(kvString("gen_ai.evaluation.score.label", gr.path("label").asText("")));
                evAttrs.add(
                        kvString(
                                "gen_ai.evaluation.explanation",
                                SecretScrubber.scrubText(truncate(gr.path("explanation").asText(""), 240), runtimeSecrets)));
                ev.set("attributes", evAttrs);
                events.add(ev);
            }
        }
        rootSpan.set("events", events);
        return wrapResourceSpan(rootSpan);
    }

    private ObjectNode buildSkillOtlpPayload(
            String traceId, ObjectNode run, Collection<String> runtimeSecrets) {
        long nowNs = System.currentTimeMillis() * 1_000_000L;
        ObjectNode span = JSON.createObjectNode();
        span.put("traceId", traceId);
        span.put("spanId", randomHex(16));
        span.put("name", "eval.skill " + SecretScrubber.scrubText(run.path("skill_name").asText("skill"), runtimeSecrets));
        span.put("kind", 1);
        span.put("startTimeUnixNano", String.valueOf(nowNs - 25_000_000L));
        span.put("endTimeUnixNano", String.valueOf(nowNs));

        ArrayNode attrs = JSON.createArrayNode();
        attrs.add(kvString("gen_ai.operation.name", "skill_evaluation"));
        attrs.add(kvString("studio.eval.skill_run_id", run.path("id").asText("")));
        attrs.add(kvString("studio.skill.name", SecretScrubber.scrubText(run.path("skill_name").asText(""), runtimeSecrets)));
        attrs.add(kvDouble("gen_ai.evaluation.score.value", run.path("overall_score").asDouble(0.0)));
        attrs.add(kvString("studio.eval.release_gate", run.path("release_gate").asText("review_required")));
        span.set("attributes", attrs);
        return wrapResourceSpan(span);
    }

    private ObjectNode wrapResourceSpan(ObjectNode span) {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode resourceSpans = JSON.createArrayNode();
        ObjectNode rs = JSON.createObjectNode();
        ObjectNode res = JSON.createObjectNode();
        ArrayNode resAttrs = JSON.createArrayNode();
        resAttrs.add(kvString("service.name", "studio-eval-java"));
        res.set("attributes", resAttrs);
        rs.set("resource", res);

        ArrayNode scopeSpans = JSON.createArrayNode();
        ObjectNode ss = JSON.createObjectNode();
        ObjectNode scope = JSON.createObjectNode();
        scope.put("name", "io.agentstudio.eval");
        scope.put("version", "0.1.0");
        ss.set("scope", scope);
        ArrayNode spans = JSON.createArrayNode();
        spans.add(span);
        ss.set("spans", spans);
        scopeSpans.add(ss);
        rs.set("scopeSpans", scopeSpans);
        resourceSpans.add(rs);
        root.set("resourceSpans", resourceSpans);
        return root;
    }

    private static ObjectNode kvString(String key, String value) {
        ObjectNode kv = JSON.createObjectNode();
        kv.put("key", key);
        ObjectNode val = JSON.createObjectNode();
        val.put("stringValue", value == null ? "" : value);
        kv.set("value", val);
        return kv;
    }

    private static ObjectNode kvDouble(String key, double value) {
        ObjectNode kv = JSON.createObjectNode();
        kv.put("key", key);
        ObjectNode val = JSON.createObjectNode();
        val.put("doubleValue", value);
        kv.set("value", val);
        return kv;
    }

    public static String randomHex(int length) {
        StringBuilder sb = new StringBuilder(length);
        while (sb.length() < length) {
            sb.append(UUID.randomUUID().toString().replace("-", ""));
        }
        return sb.substring(0, length);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
