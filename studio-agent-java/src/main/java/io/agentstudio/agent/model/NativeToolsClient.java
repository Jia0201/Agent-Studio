package io.agentstudio.agent.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.support.ModelPinClient;
import io.agentstudio.agent.runtime.support.SessionCall;
import java.io.IOException;
import java.net.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Uses the authenticated data-plane callback, never a model- or user-supplied destination. */
final class NativeToolsClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).connectTimeout(Duration.ofSeconds(5))
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .readTimeout(Duration.ofSeconds(295)).build();
    private final Function<String, String> env;

    NativeToolsClient(Function<String, String> env) { this.env = env; }

    Mono<JsonNode> open(String session, String grant) {
        return post(JSON.createObjectNode().put("action", "open").put("sessionId", session)
                .put("grantId", grant), 45, 12 << 20);
    }

    Mono<JsonNode> invoke(String session, String grant, String run, String name, Map<String, Object> arguments) {
        var body = JSON.createObjectNode().put("action", "invoke").put("sessionId", session)
                .put("grantId", grant).put("runId", run).put("toolName", name)
                .put("operationId", UUID.randomUUID().toString());
        body.set("arguments", JSON.valueToTree(arguments));
        return post(body, 295, 1 << 20).map(reply -> {
            if (!reply.has("result")) throw new IllegalStateException("NATIVE_TOOL_RESULT_UNKNOWN");
            return reply.get("result");
        });
    }

    private Mono<JsonNode> post(ObjectNode body, int timeoutSeconds, int limit) {
        var transport = new SessionCall();
        return Mono.fromCallable(() -> {
            var base = ModelPinClient.resolverOrigin(env.apply("STUDIO_PLATFORM_RESOURCE_URL"),
                    env.apply("STUDIO_TRUSTED_PLATFORM_ORIGIN"));
            String token = env.apply("STUDIO_PLATFORM_RESOURCE_TOKEN");
            if (token == null || !token.matches("[!-~]{32,8192}")) throw new SecurityException();
            byte[] data = JSON.writeValueAsBytes(body);
            if (data.length > 131072) throw new IOException();
            var request = new Request.Builder().url(base.resolve("/internal/agent-models/native-tools").toString())
                    .header("Authorization", "Bearer " + token).post(SessionCall.once(data)).build();
            var call = HTTP.newCall(request);
            call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS);
            transport.watch(call);
            try (var response = call.execute()) {
                if (response.code() != 200 || response.body() == null) throw new IOException();
                byte[] bytes = response.body().byteStream().readNBytes(limit + 1);
                if (bytes.length > limit) throw new IOException();
                JsonNode result = JSON.readTree(bytes);
                if (result == null || !result.isObject()) throw new IOException();
                return result;
            }
        }).subscribeOn(Schedulers.boundedElastic()).doOnCancel(transport::cancel)
                .onErrorMap(error -> new IllegalStateException("open".equals(body.path("action").textValue())
                        ? "NATIVE_TOOL_GRANT_UNAVAILABLE" : "NATIVE_TOOL_RESULT_UNKNOWN"));
    }
}
