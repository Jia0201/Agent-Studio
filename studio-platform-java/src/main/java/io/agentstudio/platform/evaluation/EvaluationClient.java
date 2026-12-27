package io.agentstudio.platform.evaluation;

import static io.agentstudio.platform.persistence.Jdbc.fail;
import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.config.EvaluationOrigin;
import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.transport.HttpApi;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okio.BufferedSink;

/** Fixed origin, server-side credentials and an explicit one-shot body for each mutation. */
final class EvaluationClient {
    private final EvaluationConfiguration settings;
    private final String token;
    private final OkHttpClient http;

    static EvaluationClient configured(PlatformConfiguration config) {
        return new EvaluationClient(config.evaluation(), config.required("STUDIO_EVAL_SERVICE_TOKEN"));
    }

    EvaluationClient(int port, String token, int timeoutMillis) {
        this(EvaluationConfiguration.from(Map.of("STUDIO_EVAL_PORT", Integer.toString(port),
                "STUDIO_EVAL_PROXY_TIMEOUT_MS", Integer.toString(timeoutMillis))), token);
    }

    private EvaluationClient(EvaluationConfiguration settings, String token) {
        if (!token.matches("[a-zA-Z0-9._~+/-]{32,256}={0,2}"))
            throw new IllegalArgumentException("Invalid STUDIO_EVAL_SERVICE_TOKEN");
        this.token = token;
        this.settings = settings;
        http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .dns(EvaluationOrigin::lookup)
                .connectTimeout(settings.connectTimeoutMs(), TimeUnit.MILLISECONDS)
                .readTimeout(settings.proxyTimeoutMs(), TimeUnit.MILLISECONDS)
                .callTimeout(settings.proxyTimeoutMs(), TimeUnit.MILLISECONDS)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .build();
    }

    int reportBatchSize() { return settings.reportBatchSize(); }

    int maxRequestBytes() {
        return settings.maxRequestBytes();
    }

    HttpApi.Result forward(String method, URI route, WorkspacePrincipal scope, JsonNode payload,
            String key, String revision) throws IOException {
        if (route.isAbsolute() || route.getRawAuthority() != null || route.getRawFragment() != null
                || !route.getRawPath().startsWith("/v1/"))
            throw fail(400, "INVALID_EVALUATION_ROUTE");
        boolean read = method.equals("GET");
        var request = new Request.Builder().url(settings.url() + route.toASCIIString())
                .header("Authorization", "Bearer " + token)
                .header("X-Studio-Tenant-Id", scope.tenantId())
                .header("X-Studio-Space-Id", scope.workspaceId())
                .header("X-Studio-User-Id", scope.userId())
                .header("Accept", route.getPath().endsWith("/export") ? "text/yaml" : "application/json");
        if (key != null) request.header("Idempotency-Key", key);
        if (revision != null) request.header("If-Match", revision);
        request.method(method, read ? null : once(payload));
        try (var response = http.newCall(request.build()).execute()) {
            int status = response.code();
            // Never relay upstream error text, credentials, cookies or redirects.
            if (status >= 400 && status <= 599) return rejected(status, read);
            if ((status != 200 && status != 201) || response.body() == null)
                throw invalid(read);
            byte[] data = response.body().byteStream().readNBytes(settings.maxResponseBytes() + 1);
            if (data.length > settings.maxResponseBytes()) throw invalid(read);
            String type = response.header("Content-Type", "").split(";", 2)[0].strip();
            if (read && route.getPath().endsWith("/export") && type.equalsIgnoreCase("text/yaml")) {
                if (new String(data, StandardCharsets.UTF_8).contains(token)) throw invalid(true);
                return new HttpApi.Result(status, new HttpApi.Binary(data, "text/yaml; charset=utf-8"));
            }
            if (!type.equalsIgnoreCase("application/json")) throw invalid(read);
            JsonNode result = JSON.readerFor(JsonNode.class)
                    .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(data);
            if (!result.isObject() || result.toString().contains(token)) throw invalid(read);
            return new HttpApi.Result(status, result);
        } catch (InterruptedIOException timeout) {
            throw fail(504, read ? "EVALUATION_TIMEOUT" : "EVALUATION_RESULT_UNKNOWN");
        } catch (IOException failure) {
            throw invalid(read);
        }
    }

    private static RuntimeException invalid(boolean read) {
        return fail(502, read ? "EVALUATION_UNAVAILABLE" : "EVALUATION_RESULT_UNKNOWN");
    }

    private static HttpApi.Result rejected(int status, boolean read) {
        // Upstream authenticates this service. A rejected peer must not expire a user's session.
        if (status == 401 || status == 403) throw fail(503, "EVALUATION_SERVICE_UNAUTHORIZED");
        boolean unknown = !read && (status >= 500 || status == 408);
        String detail = unknown ? "评测请求结果未知，请先核对记录，未自动重试。" : switch (status) {
            case 409, 412 -> "评测内容或版本冲突，请刷新后核对修改。";
            case 404 -> "未找到评测资源。";
            case 413 -> "评测内容过大。";
            case 429 -> "评测请求过于频繁。";
            default -> "评测请求未成功，请核对配置。";
        };
        return new HttpApi.Result(status, Map.of(
                "code", unknown ? "EVALUATION_RESULT_UNKNOWN" : "EVALUATION_REJECTED",
                "message", detail, "detail", detail));
    }

    private static RequestBody once(JsonNode payload) throws IOException {
        byte[] bytes = payload == null ? new byte[0] : JSON.writeValueAsBytes(payload);
        return new RequestBody() {
            public boolean isOneShot() { return true; }
            public long contentLength() { return bytes.length; }
            public MediaType contentType() { return MediaType.get("application/json"); }
            public void writeTo(BufferedSink sink) throws IOException { sink.write(bytes); }
        };
    }
}
