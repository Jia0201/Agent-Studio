package io.agentstudio.platform.observability;

import static io.agentstudio.platform.persistence.Jdbc.fail;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;

import io.agentstudio.platform.config.PlatformConfiguration;
import io.agentstudio.platform.context.WorkspacePrincipal;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** No browser credentials, system proxies, redirects, shared responses or automatic fallback. */
final class ObservabilityClient {
    private final Duration timeout;
    private final int maxBytes;
    private final URI origin;
    private final SecretKeySpec key;
    private final TurnAccess turns;
    private final HttpClient http;

    ObservabilityClient(PlatformConfiguration config) {
        try {
            origin = config.origins().observability(URI.create(config.required("STUDIO_OBS_URL")));
        } catch (IllegalArgumentException invalidOrigin) {
            throw new IllegalArgumentException("Invalid or unapproved STUDIO_OBS_URL");
        }
        String secret = config.required("STUDIO_OBS_PROXY_SECRET");
        if (secret.strip().getBytes(UTF_8).length < 32)
            throw new IllegalArgumentException("STUDIO_OBS_PROXY_SECRET requires 32 bytes");
        key = new SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256");
        turns = TurnAccess.from(config);
        var settings = config.settings();
        timeout = Duration.ofMillis(settings.obsTimeoutMs());
        maxBytes = settings.obsMaxResponseBytes();
        http =
                HttpClient.newBuilder()
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(Duration.ofMillis(settings.obsConnectTimeoutMs()))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    HttpRequest sign(URI route, WorkspacePrincipal scope, long seconds, UUID nonce) {
        if (route.isAbsolute()
                || route.getRawAuthority() != null
                || !route.getPath().startsWith("/v1/"))
            throw fail(400, "INVALID_OBSERVABILITY_ROUTE");
        URI target = URI.create(origin.resolve(route).toASCIIString());
        String timestamp = Long.toString(seconds);
        String canonical =
                String.join(
                        "\n",
                        "GET",
                        target.getRawPath(),
                        Objects.toString(target.getRawQuery(), ""),
                        scope.tenantId(),
                        scope.workspaceId(),
                        scope.userId(),
                        timestamp,
                        nonce.toString());
        try {
            Mac mac = Mac.getInstance(key.getAlgorithm());
            mac.init(key);
            String signature = HexFormat.of().formatHex(
                    mac.doFinal(("studio-obs-v1\n" + canonical).getBytes(UTF_8)));
            var request = HttpRequest.newBuilder(target)
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .header("X-Studio-Tenant", scope.tenantId())
                    .header("X-Studio-Workspace", scope.workspaceId())
                    .header("X-Studio-Subject", scope.userId())
                    .header("X-Studio-Timestamp", timestamp)
                    .header("X-Studio-Nonce", nonce.toString())
                    .header("X-Studio-Signature", signature);
            if (turns.enabled()) request.header(TurnAccess.HEADER, turns.sign(canonical));
            return request.GET().build();
        } catch (java.security.GeneralSecurityException unavailable) {
            throw fail(503, "OBSERVABILITY_SIGNATURE_UNAVAILABLE");
        }
    }

    JsonNode read(URI route, WorkspacePrincipal scope) {
        HttpRequest request = sign(route, scope, Instant.now().getEpochSecond(), UUID.randomUUID());
        var bytes = new ByteArrayOutputStream();
        var pending =
                http.sendAsync(
                        request,
                        HttpResponse.BodyHandlers.ofByteArrayConsumer(
                                part ->
                                        part.ifPresent(
                                                chunk -> {
                                                    if (chunk.length > maxBytes - bytes.size())
                                                        throw new IllegalStateException(
                                                                "Response too large");
                                                    bytes.writeBytes(chunk);
                                                })));
        try {
            HttpResponse<Void> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            var headers = response.headers();
            if (!headers.allValues("X-Studio-Tenant").equals(List.of(scope.tenantId()))
                    || !headers.allValues("X-Studio-Workspace").equals(List.of(scope.workspaceId()))
                    || !headers.allValues("X-Studio-Read-Only").equals(List.of("1")))
                throw fail(502, "OBSERVABILITY_SCOPE_MISMATCH");
            switch (response.statusCode()) {
                case 200 -> {}
                case 404 -> throw fail(404, "TRACE_NOT_FOUND");
                case 422 -> throw fail(400, "INVALID_OBSERVABILITY_QUERY");
                case 429 -> throw fail(429, "RATE_LIMITED");
                default -> throw fail(502, "OBSERVABILITY_UNAVAILABLE");
            }
            String type = headers.firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (!"application/json".equalsIgnoreCase(type))
                throw fail(502, "INVALID_OBSERVABILITY_RESPONSE");
            JsonNode body =
                    ConfigurationStore.JSON
                            .reader()
                            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readTree(bytes.toByteArray());
            if (body == null || !body.isObject()) throw fail(502, "INVALID_OBSERVABILITY_RESPONSE");
            return body;
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw fail(504, "OBSERVABILITY_TIMEOUT");
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw fail(503, "OBSERVABILITY_UNAVAILABLE");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof java.net.http.HttpTimeoutException)
                throw fail(504, "OBSERVABILITY_TIMEOUT");
            throw fail(502, "OBSERVABILITY_UNAVAILABLE");
        } catch (IOException e) {
            throw fail(502, "INVALID_OBSERVABILITY_RESPONSE");
        }
    }
}
