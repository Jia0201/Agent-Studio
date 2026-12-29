package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.model.ModelRequestPolicy;
import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import io.agentstudio.agent.runtime.support.SandboxReply;
import io.agentstudio.agent.runtime.support.SessionCall;
import okhttp3.OkHttpClient;
import okhttp3.Request;

/** Authenticated, bounded, single-attempt transport. No guest-supplied origins or headers. */
final class SessionNode implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private static final int LIMIT = 1 << 20;
    private static final String SKILL = "/internal/agent-skills/execute";
    private static final String PROGRAM = "/internal/agent-skills/python";
    private static final String CUSTOM = "/internal/agent-tools/execute";
    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1");
    private final OkHttpClient http;
    final TurnLimits limits;
    private final URI node;
    private final String token;
    private final URI platform;
    private final String scriptToken;
    private final String fileToken;
    private final String runtime;
    final ModelRequestPolicy modelPolicy;
    final LoopGuard.Policy loopPolicy;

    static String mode(Map<String,String> env) {
        return env.getOrDefault("STUDIO_SESSION_SANDBOX_MODE", "execution");
    }

    SessionNode(Map<String,String> env, String host) {
        limits = TurnLimits.from(env);
        http = new OkHttpClient.Builder()
                .connectionPool(new okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS))
                .proxy(Proxy.NO_PROXY).connectTimeout(Duration.ofMillis(limits.connectMs()))
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                // The call timeout below includes connection, request and the entire response body.
                .readTimeout(Duration.ZERO).build();
        modelPolicy = ModelRequestPolicy.from(env);
        loopPolicy = LoopGuard.Policy.from(env);
        boolean session = switch (mode(env)) {
            case "required" -> true;
            case "execution" -> false;
            default -> throw new IllegalArgumentException("Invalid session mode");
        };
        node = session ? origin(env.get("STUDIO_SESSION_SANDBOX_URL")) : null;
        token = session ? secret(env, "STUDIO_SESSION_SANDBOX_TOKEN") : null;
        boolean test = enabled(env, "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER");
        if (test && (!Set.of("test","development").contains(env.getOrDefault("STUDIO_ENV", ""))
                || !LOCAL.contains(host) || session && !LOCAL.contains(node.getHost())))
            throw new IllegalArgumentException("Local Docker requires a loopback test profile");
        runtime = test ? "runc" : "runsc";
        boolean scripts = enabled(env, "STUDIO_SKILL_SANDBOX_ENABLED");
        scriptToken = scripts ? secret(env, "STUDIO_SKILL_EXECUTION_TOKEN") : null;
        fileToken = env.get("STUDIO_PLATFORM_RESOURCE_TOKEN");
        platform = scripts || fileToken != null ? origin(env.get("STUDIO_PLATFORM_RESOURCE_URL")) : null;
        if (fileToken != null && (!fileToken.matches("[!-~]{32,8192}")
                || !LOCAL.contains(platform.getHost())
                    && !platform.toString().equals(env.get("STUDIO_TRUSTED_PLATFORM_ORIGIN"))))
            throw new IllegalArgumentException("Invalid file service configuration");
        if (scripts && (scriptToken.equals(token)
                || (!LOCAL.contains(platform.getHost())
                    && !platform.toString().equals(env.get("STUDIO_TRUSTED_PLATFORM_ORIGIN")))))
            throw new IllegalArgumentException("Invalid script service configuration");
    }

    private static URI origin(String address) {
        if (address == null) throw new IllegalArgumentException("Sandbox origin required");
        URI value = URI.create(address);
        if (value.getHost() == null || value.getRawUserInfo() != null || value.getRawQuery() != null
                || value.getFragment() != null || !Set.of("", "/").contains(value.getPath())
                || value.getPort() == 0 || value.getPort() > 65535
                || !("https".equals(value.getScheme())
                    || "http".equals(value.getScheme()) && LOCAL.contains(value.getHost())))
            throw new IllegalArgumentException("Invalid sandbox origin");
        return value;
    }

    private static boolean enabled(Map<String,String> env, String name) {
        return switch (env.getOrDefault(name, "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid sandbox switch");
        };
    }

    private static String secret(Map<String,String> env, String key) {
        String value = env.getOrDefault(key, "");
        if (!value.matches("[!-~]{32,4096}")) throw new IllegalArgumentException("Missing sandbox identity");
        for (String other : Set.of("STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN",
                "STUDIO_PLATFORM_RESOURCE_TOKEN", "SKILL_SANDBOX_AUTH_KEY")) {
            if (value.equals(env.get(other))) throw new IllegalArgumentException("Shared service credential");
        }
        return value;
    }

    boolean scriptsEnabled() { return scriptToken != null; }
    boolean filesEnabled() { return fileToken != null; }
    boolean customToolsEnabled() { return fileToken != null; }

    String customTool(ObjectNode request, SessionCall transport) throws IOException {
        if (!customToolsEnabled()) throw new IOException("Tool service unavailable");
        var result = exchange(platform.resolve(CUSTOM), fileToken,
                "POST", request, limits.customToolMs(), transport);
        if (!result.path("output").isTextual()) throw new IOException("Invalid tool response");
        return result.get("output").textValue();
    }

    JsonNode files(ObjectNode request, SessionCall transport) throws IOException {
        return files(request, transport, Long.MAX_VALUE);
    }

    JsonNode files(ObjectNode request, SessionCall transport, long deadline) throws IOException {
        if (!filesEnabled()) throw new IOException("File service unavailable");
        return exchange(platform.resolve("/internal/agent-session-files"), fileToken,
                "POST", request, limits.fileMs(), transport, deadline);
    }

    boolean executionOnly() { return node == null; }

    boolean ready() {
        if (executionOnly()) return true;
        try {
            var response = exchange(node.resolve("/internal/sandbox/ready"), token, "GET", null, limits.readyMs());
            return "ready".equals(response.path("status").textValue())
                    && runtime.equals(response.path("runtime").textValue());
        } catch (IOException failure) {
            return false;
        }
    }

    JsonNode step(String slot, ObjectNode request, SessionCall transport) throws IOException {
        if (executionOnly()) throw new IllegalStateException("No session container in execution mode");
        var result = exchange(node.resolve("/internal/sandbox/sessions/" + slot + "/step"),
                token, "POST", request, limits.stepMs(), transport);
        if (!result.isObject() || !request.get("id").equals(result.path("id")))
            throw new IOException("Invalid sandbox response");
        return result;
    }

    void destroy(String slot) throws IOException {
        if (executionOnly()) throw new IllegalStateException("No session container in execution mode");
        var result = exchange(node.resolve("/internal/sandbox/sessions/" + slot), token, "DELETE", null, limits.cleanupMs());
        if (!"closed".equals(result.path("status").textValue())) throw new IOException("Cleanup incomplete");
    }

    JsonNode python(ObjectNode request, SessionCall transport) throws IOException {
        if (!scriptsEnabled()) throw new IOException("Script tools disabled");
        // The default worker callback lease is 360s, including up to 180s waiting for approval.
        return exchange(platform.resolve(PROGRAM), scriptToken,
                "POST", request, limits.pythonMs(), transport);
    }

    JsonNode script(ObjectNode request, SessionCall transport) throws IOException {
        if (!scriptsEnabled()) throw new IOException("Script tools disabled");
        var result = exchange(platform.resolve(SKILL), scriptToken,
                "POST", request, limits.scriptMs(), transport);
        SandboxReply.validateSkill(result);
        return result;
    }

    private JsonNode exchange(URI uri, String secret, String method, ObjectNode payload, int timeout)
            throws IOException {
        return exchange(uri, secret, method, payload, timeout, null);
    }

    private JsonNode exchange(URI uri, String secret, String method, ObjectNode payload, int timeout,
            SessionCall transport) throws IOException {
        return exchange(uri, secret, method, payload, timeout, transport, Long.MAX_VALUE);
    }

    private JsonNode exchange(URI uri, String secret, String method, ObjectNode payload, int timeout,
            SessionCall transport, long deadline) throws IOException {
        byte[] data = payload == null ? null : JSON.writeValueAsBytes(payload);
        if (data != null && data.length > LIMIT) throw new IOException("Request too large");
        Request request = new Request.Builder().url(uri.toString())
                .header("Authorization", "Bearer " + secret)
                .header("X-Required-Runtime", runtime)
                .method(method, data == null ? null : SessionCall.once(data)).build();
        long budget = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeout);
        if (transport != null) budget = Math.min(budget, transport.remainingNanos());
        if (deadline != Long.MAX_VALUE) budget = Math.min(budget, deadline - System.nanoTime());
        if (budget <= 0 || transport != null && transport.cancelled().get())
            throw new java.io.InterruptedIOException("Tool deadline reached");
        var call = http.newCall(request);
        if (transport != null) transport.watch(call);
        call.timeout().timeout(budget, java.util.concurrent.TimeUnit.NANOSECONDS);
        try (var response = call.execute()) {
            String path = uri.getPath();
            if (response.code() == 503 && response.body() != null
                    && (SKILL.equals(path) || PROGRAM.equals(path) || CUSTOM.equals(path)))
                SandboxReply.checkBusy(response.body().byteStream(), CUSTOM.equals(path));
            if (response.code() != 200 || response.body() == null
                    || uri.getPath().endsWith("/step")
                            && !response.headers("X-Sandbox-Runtime").equals(java.util.List.of(runtime)))
                throw new IOException("Sandbox request rejected");
            int limit = switch (path) {
                case "/internal/agent-session-files" -> 4 * LIMIT;
                case SKILL -> SandboxReply.SKILL_RESPONSE_BYTES;
                default -> LIMIT;
            };
            byte[] raw = response.body().byteStream().readNBytes(limit + 1);
            if (raw.length > limit) throw new IOException("Response too large");
            return JSON.readTree(raw);
        }
    }

    @Override
    public void close() {
        http.dispatcher().cancelAll();
        http.connectionPool().evictAll();
        http.dispatcher().executorService().shutdown();
    }
}
