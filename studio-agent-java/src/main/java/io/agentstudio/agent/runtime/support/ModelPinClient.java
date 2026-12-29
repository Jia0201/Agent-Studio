package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.function.Function;

/** Single read path for AgentScope and alternative runtimes. No credentials or pins are cached. */
public final class ModelPinClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PIN = 65_536;
    private final Function<String, String> env;
    private final Sender sender;
    private final SessionCall transport;
    private final long deadline;
    private final Connections connections;

    // The startup configuration and the connection pool may be shared. Request state never is.
    private static final class Connections {
        private HttpClient client;

        synchronized HttpClient get(int connectMs) {
            if (client == null) {
                client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(Duration.ofMillis(connectMs))
                        .followRedirects(HttpClient.Redirect.NEVER).build();
            }
            return client;
        }
    }

    @FunctionalInterface
    interface Sender {
        byte[] send(HttpRequest request, int maximum) throws Exception;
    }

    public ModelPinClient(Function<String, String> env) {
        this(env, null);
    }

    ModelPinClient(Function<String, String> env, Sender sender) {
        this.env = env;
        this.sender = sender;
        this.connections = new Connections();
        this.transport = null;
        this.deadline = Long.MAX_VALUE;
    }

    private ModelPinClient(ModelPinClient owner, SessionCall transport, long deadline) {
        env = owner.env;
        sender = owner.sender;
        connections = owner.connections;
        this.transport = transport;
        this.deadline = deadline == 0 ? Long.MAX_VALUE : deadline;
    }

    ModelPinClient scoped(SessionCall transport, long deadline) {
        if (transport == null) return this;
        transport.attachment(ModelPinClient.class, () -> this, ignored -> {});
        return new ModelPinClient(this, transport, deadline);
    }

    /** Knowledge expansion reuses the session's configured broker, including external YAML overrides. */
    public static ModelPinClient forCall(SessionCall transport, long deadline) {
        var owner = transport.attachment(ModelPinClient.class, () -> new ModelPinClient(System::getenv), ignored -> {});
        return new ModelPinClient(owner, transport, deadline);
    }

    private int timeoutMs(String suffix) {
        String key = "STUDIO_MODEL_PIN_" + suffix + "_TIMEOUT_MS";
        String value = env.apply(key);
        if (value == null) value = RuntimeDefaults.value(key, "");
        if (value.matches("[0-9]{1,6}")) {
            int millis = Integer.parseInt(value);
            if (millis > 0 && millis <= 600000) return millis;
        }
        throw new IllegalArgumentException("Invalid " + key);
    }

    public static URI resolverOrigin(String configured, String trustedOrigin) {
        URI base = URI.create(configured);
        if (base.getHost() == null || !Set.of("http", "https").contains(base.getScheme())
                || base.getRawUserInfo() != null || base.getRawQuery() != null
                || base.getRawFragment() != null || !Set.of("", "/").contains(base.getRawPath())
                || base.getPort() == 0 || base.getPort() > 65535)
            throw new IllegalArgumentException("Invalid platform model resolver");
        if (!Set.of("127.0.0.1", "localhost").contains(base.getHost())
                && (trustedOrigin == null || !base.equals(URI.create(trustedOrigin))))
            throw new IllegalArgumentException("Unapproved platform model resolver");
        return base;
    }

    private static void validFingerprint(String fingerprint) {
        if (!fingerprint.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid pinned model identifier");
    }

    public JsonNode read(String fingerprint) throws Exception {
        validFingerprint(fingerprint);
        return verify(fingerprint, request(fingerprint, "/pin", MAX_PIN));
    }

    static JsonNode registered(String fingerprint, JsonNode pins) throws Exception {
        validFingerprint(fingerprint);
        String raw = pins.path(fingerprint).textValue();
        if (!pins.isObject() || raw == null || raw.length() > MAX_PIN)
            throw new IllegalArgumentException("Missing registered model pin");
        return verify(fingerprint, raw.getBytes(StandardCharsets.UTF_8));
    }

    private static JsonNode verify(String fingerprint, byte[] bytes) throws Exception {
        if (bytes.length > MAX_PIN || !fingerprint.equals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))))
            throw new IllegalArgumentException("Model pin fingerprint mismatch");
        var config = JSON.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        if (config == null || !config.isObject() || config.has("apiKey") || config.has("_studioModelPins"))
            throw new IllegalArgumentException("Invalid model pin");
        return config;
    }

    public String credential(String fingerprint) throws Exception {
        return credential(fingerprint, false);
    }

    String credential(String fingerprint, boolean registered) throws Exception {
        validFingerprint(fingerprint);
        var payload = JSON.readTree(request(fingerprint, registered ? "/credential" : "", 16_384));
        if (!fingerprint.equals(payload.path("fingerprint").asText()))
            throw new IllegalArgumentException("Platform credential fingerprint mismatch");
        return checkedHeader(payload.path("apiKey").textValue());
    }

    String workspaceTools(String fingerprint, JsonNode body) throws Exception {
        var result = JSON.readTree(request(fingerprint, "/workspace-tools", 65_536, JSON.writeValueAsBytes(body)));
        if (!result.path("items").isArray() || !result.path("total").isIntegralNumber())
            throw new SecurityException();
        return result.toString();
    }

    public String knowledge(String fingerprint, String turnId, String questionSha256) throws Exception {
        validFingerprint(fingerprint);
        var body = JSON.createObjectNode().put("turnId", turnId).put("questionSha256", questionSha256);
        var payload = JSON.readTree(request(fingerprint, "/knowledge", 131072, JSON.writeValueAsBytes(body)));
        String context = knowledgeContext(payload);
        if (payload.path("retrySuggested").isBoolean() && payload.path("retrySuggested").booleanValue()) {
            // Only a broker-proven empty result can offer one narrower search on the same pinned turn.
            body.put("retry", true);
            return knowledgeContext(JSON.readTree(request(fingerprint, "/knowledge", 131072,
                    JSON.writeValueAsBytes(body), Duration.ofMillis(timeoutMs("KNOWLEDGE_RETRY")))));
        }
        return context;
    }

    private static String knowledgeContext(JsonNode payload) {
        String context = payload == null ? null : payload.path("context").textValue();
        if (context == null || context.isBlank() || context.length() > 32768)
            throw new IllegalArgumentException("Invalid model context");
        return context;
    }

    private static String checkedHeader(String value) {
        if (value == null || !value.matches("[!-~]{1,8192}"))
            throw new IllegalArgumentException("Model credential unavailable");
        return value;
    }

    /** Environment pins are distinct from broker pins and may never select arbitrary process variables. */
    public String resolveCredential(String fingerprint, String reference, String endpoint,
            Set<String> allowedEndpoints) throws Exception {
        validFingerprint(fingerprint);
        if ("platform-version".equals(reference)) return credential(fingerprint);
        if (!allowedEndpoints.contains(endpoint) || !reference.matches("[A-Z][A-Z0-9_]{0,63}"))
            throw new IllegalArgumentException("Model credential not authorized");
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException("Invalid model endpoint");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !uri.equals(uri.normalize())
                || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme())
                    && Set.of("127.0.0.1", "localhost").contains(uri.getHost())))
            throw new IllegalArgumentException("Invalid model endpoint");
        if ("CONTROLLED_MODEL_KEY".equals(reference)
                && "http://127.0.0.1:18107/v1".equals(endpoint)) {
            String profile = env.apply("STUDIO_ENV");
            if (profile == null || Set.of("development", "test", "dev", "local").contains(profile))
                return checkedHeader(env.apply("CONTROLLED_MODEL_KEY"));
        }
        if (!endpoint.equals(env.apply("STUDIO_MODEL_APPROVED_" + reference + "_ENDPOINT")))
            throw new IllegalArgumentException("Model credential not authorized");
        return checkedHeader(env.apply("STUDIO_MODEL_UPSTREAM_" + reference));
    }

    private byte[] request(String fingerprint, String suffix, int maximum) throws Exception {
        return request(fingerprint, suffix, maximum, null);
    }

    private byte[] request(String fingerprint, String suffix, int maximum, byte[] body) throws Exception {
        return request(fingerprint, suffix, maximum, body, Duration.ofMillis(timeoutMs("REQUEST")));
    }

    private byte[] request(String fingerprint, String suffix, int maximum, byte[] body, Duration timeout)
            throws Exception {
        String configured = env.apply("STUDIO_PLATFORM_RESOURCE_URL");
        String token = env.apply("STUDIO_PLATFORM_RESOURCE_TOKEN");
        if (configured == null || token == null || token.length() < 32 || !token.matches("[!-~]{32,8192}"))
            throw new IllegalArgumentException("Platform model resolver unavailable");
        URI base = resolverOrigin(configured, env.apply("STUDIO_TRUSTED_PLATFORM_ORIGIN"));
        long end = Math.min(deadline, System.nanoTime() + timeout.toNanos());
        var request = HttpRequest.newBuilder(base.resolve("/internal/agent-models/" + fingerprint + suffix))
                .timeout(Duration.ofNanos(remaining(end)))
                .header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        var built = request.build();
        if (sender != null) return sender.send(built, maximum);
        var client = connections.get(timeoutMs("CONNECT"));
        remaining(end);
        var rpc = client.sendAsync(built, info -> new BoundedBody(maximum));
        try (var registration = transport == null ? null : transport.onCancel(() -> rpc.cancel(true))) {
            var response = rpc.get(remaining(end), TimeUnit.NANOSECONDS);
            remaining(end);
            if (response.statusCode() != 200)
                throw new IllegalArgumentException("Platform model resolver unavailable");
            return response.body();
        } catch (TimeoutException timeoutError) {
            throw new InterruptedIOException("Platform model resolver timeout");
        } catch (CancellationException cancelled) {
            throw new InterruptedException("Model resolution cancelled");
        } catch (ExecutionException failure) {
            if (transport != null && transport.cancelled().get())
                throw new InterruptedException("Model resolution cancelled");
            if (failure.getCause() instanceof java.net.http.HttpTimeoutException)
                throw new InterruptedIOException("Platform model resolver timeout");
            throw new IOException("Platform model resolver unavailable");
        } finally {
            if (!rpc.isDone()) rpc.cancel(true);
        }
    }

    private long remaining(long end) throws InterruptedException, InterruptedIOException {
        if (Thread.currentThread().isInterrupted() || transport != null && transport.cancelled().get())
            throw new InterruptedException("Model resolution cancelled");
        long left = end - System.nanoTime();
        if (transport != null) left = Math.min(left, transport.remainingNanos());
        if (left <= 0) throw new InterruptedIOException("Platform model resolver timeout");
        return left;
    }

    /** Completion means the entire bounded body was received, not just the HTTP headers. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining;
        BoundedBody(int maximum) { remaining = maximum; }
        public CompletionStage<byte[]> getBody() { return body.getBody(); }
        public void onSubscribe(Flow.Subscription sub) { subscription = sub; body.onSubscribe(sub); }
        public void onNext(List<ByteBuffer> chunk) {
            for (var buffer : chunk) {
                if (buffer.remaining() > remaining) {
                    subscription.cancel();
                    body.onError(new IOException("Invalid model resolver response"));
                    return;
                }
                remaining -= buffer.remaining();
            }
            body.onNext(chunk);
        }
        public void onError(Throwable failure) { body.onError(failure); }
        public void onComplete() { body.onComplete(); }
    }
}
