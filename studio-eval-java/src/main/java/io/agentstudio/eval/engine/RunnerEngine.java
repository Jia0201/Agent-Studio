package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.contracts.ContractValidator;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.security.SecretScrubber;

import java.util.Locale;
import java.util.UUID;

/** Offline experiments only. Real target runs arrive as authenticated, platform-judged evidence. */
public class RunnerEngine {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ContractValidator OFFLINE_TARGET =
            new ContractValidator("evaluation-agent.v1.schema.json", "offline_target");

    private final TelemetryEmitter telemetry;

    public RunnerEngine(TelemetryEmitter telemetry) {
        this.telemetry = telemetry;
    }

    enum Runner { LOCAL_SIMULATOR, TRACE_REPLAY }

    static Runner validateTarget(JsonNode target) {
        if (!OFFLINE_TARGET.valid(target))
            throw new EvalApiException(400, "INVALID_EVALUATION_TARGET", "Invalid offline evaluation target");
        return Runner.valueOf(target.get("runner").textValue().toUpperCase(Locale.ROOT));
    }

    public ObjectNode runTrial(
            EvalScope scope, JsonNode evalCase, JsonNode targetConfig, int trialIndex) {
        return switch (validateTarget(targetConfig)) {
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

    private static String shortId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }
}
