package io.agentstudio.eval.engine;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentstudio.eval.config.EvalProperties;
import io.agentstudio.eval.context.EvalScope;
import io.agentstudio.eval.error.EvalApiException;
import io.agentstudio.eval.security.EndpointGuard;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** studio-obs-v1 signed GET. Never forward the caller's headers or fall back to the ingestion token. */
final class ObservationTraceReader {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final int maxBytes;
    private final Duration readTimeout;
    private final HttpClient http;
    private final URI origin;
    private final SecretKeySpec key;

    ObservationTraceReader(EvalProperties properties, HttpClient http) {
        this.maxBytes = properties.clients().traceMaxBytes();
        this.readTimeout = Duration.ofMillis(properties.clients().traceTimeoutMs());
        this.http = http;
        String secret = properties.observationReadSecret();
        if (secret.isEmpty()) {
            origin = null;
            key = null;
            return;
        }
        String url = properties.observabilityUrl();
        if (!properties.authTokenSha256().matches("[a-fA-F0-9]{64}")
                || secret.strip().getBytes(UTF_8).length < 32 || secret.equals(properties.observabilityToken())
                || !EndpointGuard.isValidEndpoint(url, true) || !URI.create(url).getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Invalid scoped observability settings");
        }
        origin = URI.create(url);
        key = new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256");
    }

    private HttpRequest request(EvalScope scope, String traceId) {
        if (key == null) throw new EvalApiException(503, "Observation trace access not configured");
        if (scope == null || traceId == null || !traceId.matches("[A-Za-z0-9_-]{8,64}"))
            throw new EvalApiException(400, "Invalid trace request");
        URI target = origin.resolve("/v1/traces/" + traceId);
        String timestamp = Long.toString(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString();
        String message = String.join("\n", "studio-obs-v1", "GET", target.getRawPath(), "",
                scope.tenantId(), scope.spaceId(), scope.userId(), timestamp, nonce);
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            return HttpRequest.newBuilder(target).GET().timeout(readTimeout)
                    .header("Accept", "application/json")
                    .header("X-Studio-Tenant", scope.tenantId())
                    .header("X-Studio-Workspace", scope.spaceId())
                    .header("X-Studio-Subject", scope.userId())
                    .header("X-Studio-Timestamp", timestamp)
                    .header("X-Studio-Nonce", nonce)
                    .header("X-Studio-Signature", HexFormat.of().formatHex(mac.doFinal(message.getBytes(UTF_8))))
                    .build();
        } catch (GeneralSecurityException failure) {
            throw new EvalApiException(503, "Observation signing unavailable");
        }
    }

    JsonNode read(EvalScope scope, String traceId) {
        var bytes = new ByteArrayOutputStream();
        var pending = http.sendAsync(request(scope, traceId), HttpResponse.BodyHandlers.ofByteArrayConsumer(
                part -> part.ifPresent(chunk -> {
                    if (chunk.length > maxBytes - bytes.size()) throw new IllegalStateException("Response too large");
                    bytes.writeBytes(chunk);
                })));
        try {
            var response = pending.get(readTimeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 404) throw new EvalApiException(404, "Trace not found");
            var headers = response.headers();
            var types = headers.allValues("Content-Type");
            if (response.statusCode() != 200 || types.size() != 1
                    || !"application/json".equalsIgnoreCase(types.get(0).split(";", 2)[0].trim())
                    || !headers.allValues("X-Studio-Tenant").equals(List.of(scope.tenantId()))
                    || !headers.allValues("X-Studio-Workspace").equals(List.of(scope.spaceId()))
                    || !headers.allValues("X-Studio-Read-Only").equals(List.of("1"))) {
                throw new EvalApiException(502, "Unverified observation response");
            }
            JsonNode detail = JSON.readTree(bytes.toByteArray());
            if (detail == null || !traceId.equals(detail.at("/trace/trace_id").textValue())
                    || !detail.path("spans").isArray() || detail.path("spans").isEmpty()) {
                throw new EvalApiException(502, "Invalid observation trace");
            }
            for (JsonNode span : detail.path("spans")) {
                if (!traceId.equals(span.path("trace_id").textValue()))
                    throw new EvalApiException(502, "Invalid observation span");
            }
            return detail;
        } catch (InterruptedException cancelled) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new EvalApiException(503, "Trace request interrupted");
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw new EvalApiException(504, "Trace request timed out");
        } catch (ExecutionException | IOException failed) {
            throw new EvalApiException(502, "Observation trace unavailable");
        }
    }
}
