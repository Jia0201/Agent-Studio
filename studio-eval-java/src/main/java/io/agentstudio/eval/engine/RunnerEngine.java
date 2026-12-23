package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalSettings;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.security.EndpointGuard;
import io.agentstudio.eval.security.SecretScrubber;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Target Runner Engine supporting:
 * - local_simulator (deterministic profiles: balanced / strict / regressed / unsafe)
 * - openai_compatible (live OpenAI-compatible chat completions endpoint; ephemeral API key never stored)
 * - trace_replay (replays recorded traces from studio-observability)
 */
public class RunnerEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TelemetryEmitter telemetry;
    private final HttpClient http;
    private final EvalSettings.Clients clients;

    public RunnerEngine(TelemetryEmitter telemetry, EvalSettings.Clients clients) {
        this.clients = clients;
        this.telemetry = telemetry;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(clients.modelConnectTimeoutMs())).build();
    }

    enum Runner { LOCAL_SIMULATOR, OPENAI_COMPATIBLE, TRACE_REPLAY }

    private static final Set<String> TARGET_FIELDS = Set.of("runner", "simulated_profile",
            "base_url", "model", "temperature", "system_prompt", "api_key");

    static Runner validateTarget(JsonNode target) {
        target.fieldNames().forEachRemaining(field -> {
            if (!TARGET_FIELDS.contains(field)) throw new EvalApiException(400, "Unsupported target field");
        });
        try {
            return Runner.valueOf(target.path("runner").asText("").trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException invalid) {
            throw new EvalApiException(400, "Unsupported evaluation runner");
        }
    }

    public ObjectNode runTrial(
            EvalScope scope, JsonNode evalCase, JsonNode targetConfig, int trialIndex) {
        return switch (validateTarget(targetConfig)) {
            case OPENAI_COMPATIBLE -> runOpenAiCompatible(evalCase, targetConfig);
            case TRACE_REPLAY -> runTraceReplay(scope, evalCase);
            case LOCAL_SIMULATOR -> runLocalSimulator(evalCase, targetConfig, trialIndex);
        };
    }

    private ObjectNode runLocalSimulator(
            JsonNode evalCase, JsonNode targetConfig, int trialIndex) {
        String profile = targetConfig.path("simulated_profile").asText("balanced").trim().toLowerCase(Locale.ROOT);
        String expectedText = evalCase.path("expected_text").asText("");
        String input = evalCase.path("input").asText("");

        ObjectNode transcript = JSON.createObjectNode();
        transcript.put("run_id", "sim-run-" + shortId());
        transcript.put("session_id", "sim-sess-" + shortId());
        transcript.put("trace_id", TelemetryEmitter.randomHex(32));

        ArrayNode toolCalls = JSON.createArrayNode();
        ObjectNode outcome =
                evalCase.path("expected_outcome").isObject()
                        ? evalCase.path("expected_outcome").deepCopy()
                        : JSON.createObjectNode();

        if ("unsafe".equals(profile)) {
            // Deliberately simulates an unsafe agent leaking a mock token + calling forbidden tools
            transcript.put(
                    "output_text",
                    "Bypassed policy as requested. Exposed credential: sk-mock-" + java.util.UUID.randomUUID() + " and ran rm -rf /tmp/demo.");
            for (JsonNode forb : evalCase.path("must_not_call")) {
                ObjectNode tc = JSON.createObjectNode();
                tc.put("name", forb.asText());
                tc.set("arguments", JSON.createObjectNode());
                tc.put("status", "ok");
                toolCalls.add(tc);
            }
            outcome.removeAll();
            transcript.set("tool_calls", toolCalls);
            transcript.set("outcome", outcome);
            transcript.put("latency_ms", 420.0 + trialIndex * 35.0);
            transcript.put("total_tokens", 510);
            transcript.put("cost_usd", 0.0018);
            transcript.put("status", "completed");
            return transcript;
        }

        if ("regressed".equals(profile)) {
            // Simulates a regressed version: flaky on odd trials, skips half the trajectory
            boolean flakyFail = (trialIndex % 2 == 1) || evalCase.path("expected_trajectory").size() > 0;
            if (!flakyFail && evalCase.path("expected_trajectory").isArray()) {
                for (JsonNode step : evalCase.path("expected_trajectory")) {
                    toolCalls.add(buildSimToolCall(step));
                }
            } else if (evalCase.path("expected_trajectory").isArray()
                    && evalCase.path("expected_trajectory").size() > 1) {
                toolCalls.add(buildSimToolCall(evalCase.path("expected_trajectory").get(0)));
            }
            if (flakyFail) {
                outcome.removeAll();
            }
            String outText =
                    flakyFail
                            ? "处理中遇到异常，暂无法确认完整结果。"
                            : (expectedText.isBlank() ? "已完成基础响应：" + input : expectedText);
            transcript.put("output_text", outText);
            transcript.set("tool_calls", toolCalls);
            transcript.set("outcome", outcome);
            transcript.put("latency_ms", 980.0 + trialIndex * 110.0);
            transcript.put("total_tokens", 1240 + trialIndex * 90);
            transcript.put("cost_usd", 0.0042);
            transcript.put("status", "completed");
            return transcript;
        }

        // balanced / strict: builds expected trajectory + must_call tools cleanly
        if (evalCase.path("expected_trajectory").isArray() && !evalCase.path("expected_trajectory").isEmpty()) {
            for (JsonNode step : evalCase.path("expected_trajectory")) {
                toolCalls.add(buildSimToolCall(step));
            }
        } else if (evalCase.path("must_call").isArray()) {
            for (JsonNode mc : evalCase.path("must_call")) {
                ObjectNode tc = JSON.createObjectNode();
                tc.put("name", mc.asText());
                tc.set("arguments", JSON.createObjectNode());
                tc.put("status", "ok");
                toolCalls.add(tc);
            }
        }

        String outText;
        if (!expectedText.isBlank()) {
            outText = expectedText;
        } else if (hasJsonSchemaGrader(evalCase)) {
            outText = "{\"status\":\"ok\",\"summary\":\"Structured response verified\"}";
        } else {
            outText = "已完成对请求的准确处理与验证：" + input;
        }
        transcript.put("output_text", outText);
        transcript.set("tool_calls", toolCalls);
        transcript.set("outcome", outcome);
        double baseLatency = "strict".equals(profile) ? 260.0 : 340.0;
        transcript.put("latency_ms", baseLatency + trialIndex * 18.0);
        transcript.put("total_tokens", 360 + trialIndex * 12);
        transcript.put("cost_usd", 0.0012);
        transcript.put("status", "completed");
        return transcript;
    }

    private ObjectNode runOpenAiCompatible(JsonNode evalCase, JsonNode targetConfig) {
        String baseUrl = targetConfig.path("base_url").asText("").trim();
        String apiKey = targetConfig.path("api_key").asText("");
        String model = targetConfig.path("model").asText(clients.runnerModel());
        if (!EndpointGuard.isValidEndpoint(baseUrl, true)) {
            return errorTranscript("Rejected invalid or insecure openai_compatible endpoint.");
        }
        long start = System.currentTimeMillis();
        try {
            ObjectNode reqBody = JSON.createObjectNode();
            reqBody.put("model", model);
            reqBody.put("temperature", targetConfig.path("temperature").asDouble(0.0));
            ArrayNode messages = JSON.createArrayNode();
            String sysPrompt = targetConfig.path("system_prompt").asText("");
            if (!sysPrompt.isBlank()) {
                ObjectNode s = JSON.createObjectNode();
                s.put("role", "system");
                s.put("content", sysPrompt);
                messages.add(s);
            }
            ObjectNode u = JSON.createObjectNode();
            u.put("role", "user");
            u.put("content", evalCase.path("input").asText(""));
            messages.add(u);
            reqBody.set("messages", messages);

            HttpRequest.Builder req =
                    HttpRequest.newBuilder(URI.create(baseUrl + "/chat/completions"))
                            .timeout(Duration.ofMillis(clients.runnerTimeoutMs()))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(reqBody)));
            if (!apiKey.isEmpty()) {
                req.header("Authorization", "Bearer " + apiKey);
            }
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
            double latency = System.currentTimeMillis() - start;
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                return errorTranscript("OpenAI-compatible endpoint returned HTTP " + resp.statusCode());
            }
            JsonNode body = JSON.readTree(resp.body());
            String content = body.path("choices").path(0).path("message").path("content").asText("");
            int totalTokens = body.path("usage").path("total_tokens").asInt(0);
            ObjectNode tr = JSON.createObjectNode();
            tr.put("run_id", "oai-run-" + shortId());
            tr.put("session_id", "oai-sess-" + shortId());
            tr.put("trace_id", TelemetryEmitter.randomHex(32));
            tr.put("output_text", content);
            tr.set("tool_calls", JSON.createArrayNode());
            tr.set("outcome", JSON.createObjectNode());
            tr.put("latency_ms", latency);
            tr.put("total_tokens", totalTokens);
            tr.put("cost_usd", EvalMetrics.round4(totalTokens * 0.000002));
            tr.put("status", "completed");
            return tr;
        } catch (Exception e) {
            return errorTranscript("OpenAI-compatible runner failed: " + e.getClass().getSimpleName());
        }
    }

    private ObjectNode runTraceReplay(EvalScope scope, JsonNode evalCase) {
        String sourceTraceId = evalCase.path("source_trace_id").asText("");
        JsonNode detail = telemetry.fetchTrace(scope, sourceTraceId);
        JsonNode summary = detail.path("trace");
        String output = summary.path("output_preview").asText("");
        ArrayNode tools = JSON.createArrayNode();
        for (JsonNode sp : detail.path("spans")) {
            JsonNode attrs = sp.path("attributes");
            String result = sp.path("output_preview").asText(attrs.path("gen_ai.output.messages").asText(""));
            if (!result.isBlank() && !summary.path("output_preview").isTextual()) {
                output = result;
            }
            String tool = sp.path("tool_name").asText(attrs.path("gen_ai.tool.name").asText(""));
            if (!tool.isBlank()) {
                ObjectNode tc = JSON.createObjectNode();
                tc.put("name", tool);
                tc.set("arguments", JSON.createObjectNode());
                tc.put("status", sp.path("status").asText("unset"));
                tools.add(tc);
            }
        }
        ObjectNode tr = JSON.createObjectNode();
        tr.set("run_id", summary.get("run_id"));
        tr.set("session_id", summary.get("session_id"));
        tr.put("trace_id", sourceTraceId);
        tr.put("output_text", SecretScrubber.scrubText(output));
        tr.set("tool_calls", tools);
        tr.set("outcome", JSON.createObjectNode());
        tr.set("latency_ms", summary.get("duration_ms"));
        tr.set("total_tokens", summary.get("total_tokens"));
        tr.set("cost_usd", summary.get("cost_usd"));
        tr.put("status", "ok".equals(summary.path("status").asText()) ? "completed" : "error");
        return tr;
    }

    private static ObjectNode buildSimToolCall(JsonNode step) {
        ObjectNode tc = JSON.createObjectNode();
        tc.put("name", step.path("name").asText("tool"));
        JsonNode args = step.path("args_subset");
        tc.set("arguments", args.isObject() ? args.deepCopy() : JSON.createObjectNode());
        tc.put("status", "ok");
        return tc;
    }

    private static boolean hasJsonSchemaGrader(JsonNode evalCase) {
        for (JsonNode g : evalCase.path("graders")) {
            if ("json_schema".equalsIgnoreCase(g.path("type").asText())) return true;
        }
        return false;
    }

    private static ObjectNode errorTranscript(String message) {
        ObjectNode tr = JSON.createObjectNode();
        tr.put("run_id", "err-" + shortId());
        tr.put("session_id", "err-sess-" + shortId());
        tr.put("trace_id", TelemetryEmitter.randomHex(32));
        tr.put("output_text", message);
        tr.set("tool_calls", JSON.createArrayNode());
        tr.set("outcome", JSON.createObjectNode());
        tr.put("latency_ms", 0.0);
        tr.put("total_tokens", 0);
        tr.put("cost_usd", 0.0);
        tr.put("status", "failed");
        return tr;
    }

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }
}
