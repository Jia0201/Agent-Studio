package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.Function;

/** Single read path for AgentScope and alternative runtimes. No credentials or pins are cached. */
public final class ModelPinClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_PIN = 65_536;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final Function<String, String> env;

    public ModelPinClient(Function<String, String> env) {
        this.env = env;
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
        byte[] bytes = request(fingerprint, "/pin", MAX_PIN);
        if (bytes.length > MAX_PIN || !fingerprint.equals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))))
            throw new IllegalArgumentException("Model pin fingerprint mismatch");
        return JSON.readTree(bytes);
    }

    public String credential(String fingerprint) throws Exception {
        validFingerprint(fingerprint);
        var payload = JSON.readTree(request(fingerprint, "", 16_384));
        if (!fingerprint.equals(payload.path("fingerprint").asText()))
            throw new IllegalArgumentException("Platform credential fingerprint mismatch");
        return checkedHeader(payload.path("apiKey").textValue());
    }

    public String knowledge(String fingerprint, String turnId, String questionSha256) throws Exception {
        validFingerprint(fingerprint);
        var body = JSON.createObjectNode().put("turnId", turnId).put("questionSha256", questionSha256);
        var payload = JSON.readTree(request(fingerprint, "/knowledge", 131072, JSON.writeValueAsBytes(body)));
        String context = payload.path("context").textValue();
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
        String configured = env.apply("STUDIO_PLATFORM_RESOURCE_URL");
        String token = env.apply("STUDIO_PLATFORM_RESOURCE_TOKEN");
        if (configured == null || token == null || token.length() < 32 || !token.matches("[!-~]{32,8192}"))
            throw new IllegalArgumentException("Platform model resolver unavailable");
        URI base = resolverOrigin(configured, env.apply("STUDIO_TRUSTED_PLATFORM_ORIGIN"));
        var request = HttpRequest.newBuilder(base.resolve("/internal/agent-models/" + fingerprint + suffix))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token);
        if (body != null) request.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() != 200)
                throw new IllegalArgumentException("Platform model resolver unavailable");
            var bytes = stream.readNBytes(maximum + 1);
            if (bytes.length > maximum)
                throw new IllegalArgumentException("Invalid model resolver response");
            return bytes;
        }
    }
}
