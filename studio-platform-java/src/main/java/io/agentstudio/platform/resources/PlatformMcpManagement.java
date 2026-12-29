package io.agentstudio.platform.resources;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.identity.Accounts;
import io.agentstudio.platform.persistence.ConfigurationStore;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** Management service credentials and test-only consumer capabilities never reach a browser. */
public final class PlatformMcpManagement {
    private final URI base;
    private final String token;
    private final HttpClient http;
    private final Duration timeout;

    public PlatformMcpManagement(URI base, String token) {
        this(base, token, Duration.ofSeconds(40));
    }

    PlatformMcpManagement(URI base, String token, Duration timeout) {
        this(base, token, timeout, new ServiceOrigins(Map.of()));
    }

    public PlatformMcpManagement(URI base, String token, Duration timeout, ServiceOrigins origins) {
        if (timeout.isNegative()
                || timeout.isZero()
                || timeout.compareTo(Duration.ofSeconds(40)) > 0)
            throw new IllegalArgumentException("Invalid MCP timeout");
        this.timeout = timeout;
        if (token == null || token.length() < 32)
            throw new IllegalArgumentException("Internal MCP configuration invalid");
        this.base = origins.mcp(base);
        this.token = token;
        http =
                HttpClient.newBuilder()
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(Duration.ofSeconds(3))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    URI bindingUrl(String path) {
        return base.resolve(path);
    }

    ObjectNode scope(Accounts.Actor actor, JsonNode resource) {
        return ConfigurationStore.JSON
                .createObjectNode()
                .put("tenantId", actor.tenantId())
                .put("workspaceId", actor.spaceId())
                .put("actorId", actor.userId())
                .put("resourceId", resource.path("id").asText())
                .put("revision", resource.path("revision").asText())
                .put("purpose", "management-test");
    }

    private ObjectNode binding(Accounts.Actor actor, JsonNode resource) {
        var out = ConfigurationStore.JSON.createObjectNode();
        out.set("scope", scope(actor, resource));
        out.put("endpoint", resource.at("/manifest/url").asText());
        out.set("approvedReadOnlyTools", resource.at("/manifest/allowedTools"));
        return out;
    }

    JsonNode discover(Accounts.Actor actor, JsonNode resource) throws Exception {
        return request("/internal/v1/management/discover", token, binding(actor, resource), false);
    }

    JsonNode call(Accounts.Actor actor, JsonNode resource, String operation, JsonNode input)
            throws Exception {
        var body = binding(actor, resource);
        body.set("catalogHash", input.path("catalogHash"));
        var registered = request("/internal/v1/management/test-bindings", token, body, false);
        String id = registered.path("bindingId").asText(),
                capability = registered.path("consumerToken").asText(),
                path = "/v1/management-tests/" + id + "/calls";
        var wanted = new HashSet<String>();
        resource.at("/manifest/allowedTools").forEach(t -> wanted.add(t.asText()));
        var actual = new HashSet<String>();
        registered.path("tools").forEach(t -> actual.add(t.asText()));
        if (!id.matches("[a-f0-9]{64}")
                || !path.equals(registered.path("path").asText())
                || !capability.startsWith("mcptest1.")
                || !body.path("scope").equals(registered.path("scope"))
                || !input.path("catalogHash").equals(registered.path("catalogHash"))
                || !actual.equals(wanted))
            throw new ConfigurationStore.Failure(502, "MCP_GATEWAY_INVALID_RESPONSE");
        var request = ConfigurationStore.JSON.createObjectNode().put("operationId", operation);
        request.set("tool", input.path("tool"));
        request.set("arguments", input.path("arguments"));
        return request(path, capability, request, true);
    }

    JsonNode audit(
            Accounts.Actor actor, JsonNode resource, String operation, String cursor, int limit)
            throws Exception {
        var query = ConfigurationStore.JSON.createObjectNode();
        query.set("scope", scope(actor, resource));
        if (operation != null) query.put("operationId", operation);
        else query.put("cursor", cursor).put("limit", limit);
        return request("/internal/v1/management/audit", token, query, false);
    }

    JsonNode internal(String path, JsonNode body) throws Exception {
        return request(path, token, body, false);
    }

    /** Both management paths are fixed. Never forward browser headers to the gateway. */
    JsonNode policy(JsonNode update) {
        try {
            String path = update == null ? "/internal/v1/management/policy" : "/internal/v1/management/rate-limit";
            var request = HttpRequest.newBuilder(base.resolve(path))
                    .timeout(timeout.compareTo(Duration.ofSeconds(5)) < 0 ? timeout : Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + token);
            if (update != null) request.header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(update.toString()));
            var response = send(request.build(), false);
            if (update != null && response.statusCode() == 409)
                throw new ConfigurationStore.Failure(409, "MCP_RATE_LIMIT_CONFLICT");
            if (response.statusCode() == 200) {
                JsonNode value = ConfigurationStore.JSON.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readValue(response.body());
                if (value.isObject() && !value.toString().contains(token)) return value;
            }
        } catch (ConfigurationStore.Failure known) {
            throw known;
        } catch (Exception unavailable) {
            // Never expose a gateway error body, parser diagnostics, or request headers.
        }
        throw new ConfigurationStore.Failure(503, "MCP_GATEWAY_UNAVAILABLE");
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final java.util.concurrent.CompletableFuture<byte[]> complete =
                new java.util.concurrent.CompletableFuture<>();
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private java.util.concurrent.Flow.Subscription subscription;

        public java.util.concurrent.CompletionStage<byte[]> getBody() {
            return complete;
        }

        public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
            subscription = s;
            s.request(1);
        }

        public void onNext(List<java.nio.ByteBuffer> chunks) {
            try {
                for (var chunk : chunks) {
                    if (bytes.size() + chunk.remaining() > 1_048_576)
                        throw new java.io.IOException("MCP response too large");
                    byte[] copy = new byte[chunk.remaining()];
                    chunk.get(copy);
                    bytes.write(copy);
                }
                subscription.request(1);
            } catch (Exception e) {
                subscription.cancel();
                complete.completeExceptionally(e);
            }
        }

        public void onError(Throwable error) {
            complete.completeExceptionally(error);
        }

        public void onComplete() {
            complete.complete(bytes.toByteArray());
        }
    }

    private HttpResponse<byte[]> send(HttpRequest request, boolean executes) {
        var pending = http.sendAsync(request, ignored -> new BoundedBody());
        try {
            return pending.get(request.timeout().orElse(timeout).toMillis(),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException
                | java.util.concurrent.TimeoutException
                | InterruptedException e) {
            pending.cancel(true);
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ConfigurationStore.Failure(
                    executes ? 409 : 503,
                    executes ? "TOOL_RESULT_UNKNOWN" : "MCP_GATEWAY_UNAVAILABLE");
        }
    }

    JsonNode request(String path, String credential, JsonNode body, boolean executes)
            throws Exception {
        var response = send(HttpRequest.newBuilder(base.resolve(path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + credential)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(), executes);
        JsonNode result;
        try {
            result = ConfigurationStore.JSON.readTree(response.body());
            if (result == null || !result.isObject()) throw new IllegalArgumentException();
        } catch (Exception e) {
            throw new ConfigurationStore.Failure(
                    executes ? 409 : 502,
                    executes ? "TOOL_RESULT_UNKNOWN" : "MCP_GATEWAY_INVALID_RESPONSE");
        }
        if (response.statusCode() != 200) {
            String code = result.path("error").asText();
            if (response.statusCode() == 429 && "MCP_RATE_LIMITED".equals(code))
                throw new ConfigurationStore.Failure(429, code);
            if (!Set.of(
                            "MCP_GATEWAY_APPROVAL_REQUIRED",
                            "HTTP_TOOL_APPROVAL_REQUIRED",
                            "CREDENTIAL_UNAVAILABLE",
                            "CREDENTIAL_REVOKED",
                            "CREDENTIAL_BINDING_CONFLICT",
                            "CREDENTIAL_CAPACITY",
                            "INVALID_MCP_SOURCE",
                            "INVALID_HTTP_TOOL",
                            "INVALID_HTTP_SCHEMA",
                            "INVALID_HTTP_MAPPING",
                            "HTTP_SUCCESS_POLICY_REQUIRED",
                            "ENDPOINT_NOT_ALLOWED",
                            "CATALOG_DRIFT",
                            "BINDING_VERSION_EXISTS",
                            "TOOL_NOT_IN_CATALOG",
                            "TOOL_NOT_AUTHORIZED",
                            "INVALID_TOOL_ARGUMENTS",
                            "IDEMPOTENCY_CONFLICT",
                            "TOOL_RESULT_UNKNOWN",
                            "OPERATION_NOT_FOUND",
                            "INVALID_CURSOR",
                            "INVALID_LIMIT",
                            "MCP_CONNECT_FAILED",
                            "JOURNAL_UNAVAILABLE")
                    .contains(code))
                code = executes ? "TOOL_RESULT_UNKNOWN" : "MCP_GATEWAY_UNAVAILABLE";
            int status =
                    code.equals("TOOL_RESULT_UNKNOWN")
                            ? 409
                            : Set.of(400, 403, 404, 409).contains(response.statusCode())
                                    ? response.statusCode()
                                    : 503;
            throw new ConfigurationStore.Failure(status, code);
        }
        // Public projection is selected by the API, never return service credentials from this
        // response.
        return result;
    }
}
