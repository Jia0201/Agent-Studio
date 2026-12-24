package io.agentstudio.eval.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.security.EndpointGuard;
import io.agentstudio.eval.security.SecretScrubber;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** OpenAI-compatible remote LLM rubric judge client with SSRF/TLS guard and secret scrubbing. */
final class GraderJudgeClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CODE_FENCE_JSON =
            Pattern.compile("```(?:json)?\\s*([\\s\\S]*?)```", Pattern.CASE_INSENSITIVE);

    private final EvalProperties properties;
    private final HttpClient http;

    GraderJudgeClient(EvalProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.clients().modelConnectTimeoutMs()))
                .build();
    }

    ObjectNode evaluate(
            String name,
            JsonNode evalCase,
            JsonNode transcript,
            List<String> rubrics,
            double threshold) {
        String judgeUrl = properties.judgeBaseUrl();
        String judgeKey = properties.judgeApiKey();
        if (judgeUrl.isEmpty() || judgeKey.isEmpty() || !EndpointGuard.isValidEndpoint(judgeUrl, true)) {
            return null;
        }
        try {
            ObjectNode reqBody = JSON.createObjectNode();
            reqBody.put("model", properties.judgeModel());
            reqBody.put("temperature", 0.0);
            ArrayNode messages = JSON.createArrayNode();
            ObjectNode sys = JSON.createObjectNode();
            sys.put("role", "system");
            sys.put("content", properties.clients().rubricPrompt());
            messages.add(sys);
            ObjectNode usr = JSON.createObjectNode();
            usr.put("role", "user");
            usr.put(
                    "content",
                    "Input: "
                            + SecretScrubber.scrubText(evalCase.path("input").asText(""))
                            + "\nExpected: "
                            + SecretScrubber.scrubText(evalCase.path("expected_text").asText(""))
                            + "\nRubrics: "
                            + String.join("; ", rubrics)
                            + "\nCandidate Output: "
                            + SecretScrubber.scrubText(transcript.path("output_text").asText("")));
            messages.add(usr);
            reqBody.set("messages", messages);

            HttpRequest req =
                    HttpRequest.newBuilder(URI.create(judgeUrl + "/chat/completions"))
                            .timeout(Duration.ofMillis(properties.clients().judgeTimeoutMs()))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + judgeKey)
                            .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(reqBody)))
                            .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) return null;
            JsonNode root = JSON.readTree(resp.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            Matcher m = CODE_FENCE_JSON.matcher(content);
            JsonNode parsed = JSON.readTree(m.find() ? m.group(1) : content);
            double score = EvalMetrics.round4(Math.max(0.0, Math.min(1.0, parsed.path("score").asDouble(0.5))));
            boolean passed = score >= threshold;
            String label = parsed.path("label").asText(passed ? "pass" : "fail");
            String exp = SecretScrubber.scrubText(parsed.path("explanation").asText("LLM Judge completed."));
            return GraderEngine.result(name, "llm_rubric", "model", score, threshold, passed, label, exp, "llm_judge");
        } catch (Exception ignored) {
            return null;
        }
    }
}
