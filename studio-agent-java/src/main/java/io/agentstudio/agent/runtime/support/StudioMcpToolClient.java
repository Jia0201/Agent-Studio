package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;

import java.nio.ByteBuffer;
import java.util.concurrent.Flow;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;

/**
 * Controlled HTTP JSON-RPC MCP client enforcing each server's declared enableTools allowlist.
 */
public final class StudioMcpToolClient implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record DiscoveredTool(
            RuntimeAgentSpec.McpServerSpec server,
            String name,
            String description,
            JsonNode inputSchema, boolean readOnly) {
        public DiscoveredTool(RuntimeAgentSpec.McpServerSpec server, String name, String description, JsonNode schema) {
            this(server, name, description, schema, false);
        }
    }

    // Shared by the SDKs on this gateway. Under pressure use the caller, never an unbounded queue.
    private final ThreadPoolExecutor discovery;
    private final int defaultMs, maximumMs, responseBytes;
    private final HttpClient http;
    private final URI origin;
    private final List<DiscoveredTool> isolatedTools;
    private final BiFunction<String, JsonNode, String> callback;

    /** Worker-only callback with a fixed tool catalog and no HTTP transport. */
    public static StudioMcpToolClient isolated(List<OpenAiCompatibleClient.ToolDefinition> tools,
            BiFunction<String, JsonNode, String> callback) {
        return new StudioMcpToolClient(tools, callback);
    }

    private StudioMcpToolClient(List<OpenAiCompatibleClient.ToolDefinition> tools,
            BiFunction<String, JsonNode, String> callback) {
        this.callback = java.util.Objects.requireNonNull(callback);
        http = null;
        discovery = null;
        defaultMs = maximumMs = responseBytes = 0;
        origin = null;
        var names = tools.stream().map(OpenAiCompatibleClient.ToolDefinition::name).toList();
        if (Set.copyOf(names).size() != names.size()) throw new SecurityException("MCP_TOOL_NAME_CONFLICT");
        var server = new RuntimeAgentSpec.McpServerSpec("isolated", "", names, Map.of(), "");
        isolatedTools = tools.stream().map(tool -> new DiscoveredTool(server, tool.name(),
                tool.description(), tool.parametersSchema().deepCopy())).toList();
    }

    public StudioMcpToolClient() {
        this(RuntimeDefaults.value("STUDIO_TRUSTED_MCP_ORIGIN", "http://127.0.0.1:18105"));
    }

    public StudioMcpToolClient(String trustedOrigin) {
        this(trustedOrigin, Map.of());
    }

    public StudioMcpToolClient(String trustedOrigin, Map<String, String> env) {
        isolatedTools = List.of();
        callback = null;
        try {
            origin = URI.create(trustedOrigin);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid MCP origin");
        }
        if (origin.getHost() == null || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null || !Set.of("", "/").contains(origin.getRawPath())
                || origin.getPort() == 0 || origin.getPort() > 65535
                || !("https".equals(origin.getScheme()) || ("http".equals(origin.getScheme())
                    && Set.of("127.0.0.1", "localhost").contains(origin.getHost())))) {
            throw new IllegalArgumentException("Invalid MCP origin");
        }
        maximumMs = RuntimeDefaults.number(env, "STUDIO_RUNTIME_MCP_MAX_TIMEOUT_MS", 1, 30_000);
        defaultMs = RuntimeDefaults.number(env, "STUDIO_RUNTIME_MCP_DEFAULT_TIMEOUT_MS", 1, maximumMs);
        responseBytes = RuntimeDefaults.number(env, "STUDIO_RUNTIME_MCP_RESPONSE_BYTES", 1, 1 << 20);
        int width = RuntimeDefaults.number(env, "STUDIO_RUNTIME_MCP_DISCOVERY_THREADS", 1, 32);
        int idle = RuntimeDefaults.number(env, "STUDIO_RUNTIME_MCP_DISCOVERY_IDLE_SECONDS", 1, 3600);
        discovery = new ThreadPoolExecutor(0, width, idle, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
            var worker = new Thread(null, task, "studio-mcp-discovery", 0, false);
            worker.setDaemon(true);
            return worker;
        }, (task, pool) -> {
            if (pool.isShutdown()) throw new java.util.concurrent.RejectedExecutionException();
            task.run();
        });
        this.http =
                HttpClient.newBuilder()
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .connectTimeout(Duration.ofMillis(RuntimeDefaults.number(
                                env, "STUDIO_RUNTIME_MCP_CONNECT_TIMEOUT_MS", 1, 30_000)))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    @Override public void close() {
        if (discovery != null) discovery.shutdownNow();
    }

    public List<DiscoveredTool> discoverTools(List<RuntimeAgentSpec.McpServerSpec> servers) {
        return discoverTools(servers, null);
    }

    public List<DiscoveredTool> discoverTools(List<RuntimeAgentSpec.McpServerSpec> servers, SessionCall transport) {
        if (callback != null) {
            if (!servers.isEmpty()) throw new SecurityException("MCP_ENDPOINT_NOT_ALLOWED");
            return isolatedTools;
        }
        List<DiscoveredTool> result = new ArrayList<>();
        if (servers == null) {
            return result;
        }
        Set<String> names = new HashSet<>();
        for (RuntimeAgentSpec.McpServerSpec server : servers) {
            for (String name : server.enableTools()) {
                if (name.isBlank() || name.equals(SkillCatalogSupport.LOAD_SKILL_TOOL_NAME)
                        || !names.add(name)) {
                    throw new SecurityException("MCP_TOOL_NAME_CONFLICT");
                }
            }
            if (!server.enableTools().isEmpty()) endpoint(server);
        }
        // Validate every binding before starting any network request. Merge in configuration
        // order, regardless of response order, and never return a partial catalogue.
        var enabled = servers.stream().filter(server -> !server.enableTools().isEmpty()).toList();
        if (enabled.size() == 1) return discover(enabled.get(0), transport);
        for (int i = 0; i < enabled.size(); i += discovery.getMaximumPoolSize()) {
            var tasks = new ArrayList<Future<List<DiscoveredTool>>>();
            try {
                for (var server : enabled.subList(i, Math.min(i + discovery.getMaximumPoolSize(), enabled.size())))
                    tasks.add(discovery.submit(() -> discover(server, transport)));
                for (var task : tasks) {
                    long wait = TimeUnit.MILLISECONDS.toNanos(maximumMs);
                    if (transport != null) wait = Math.min(wait, transport.remainingNanos());
                    result.addAll(task.get(wait, TimeUnit.NANOSECONDS));
                }
            } catch (TimeoutException timedOut) {
                throw new IllegalStateException("MCP_DISCOVERY_FAILED");
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("MCP_DISCOVERY_FAILED");
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof IllegalStateException rejected) throw rejected;
                throw new IllegalStateException("MCP_DISCOVERY_FAILED");
            } finally {
                for (var task : tasks) task.cancel(true);
            }
        }
        return result;
    }

    private List<DiscoveredTool> discover(RuntimeAgentSpec.McpServerSpec server, SessionCall transport) {
        var tools = rpc(server, "tools/list", JSON.createObjectNode(), transport).path("result").path("tools");
        if (!tools.isArray()) throw new IllegalStateException("MCP_INVALID_CATALOG");
        var pending = new HashSet<>(server.enableTools());
        var result = new ArrayList<DiscoveredTool>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText("");
            if (!server.enableTools().contains(name)) continue;
            if (!pending.remove(name) || !tool.path("inputSchema").isObject())
                throw new IllegalStateException("MCP_INVALID_CATALOG");
            result.add(new DiscoveredTool(server, name, tool.path("description").asText(""),
                    tool.path("inputSchema"), tool.at("/annotations/readOnlyHint").booleanValue()));
        }
        if (!pending.isEmpty()) throw new IllegalStateException("MCP_CATALOG_DRIFT");
        return result;
    }

    public String callTool(
            RuntimeAgentSpec.McpServerSpec server, String toolName, JsonNode arguments)
            throws Exception {
        return callTool(server, toolName, arguments, null);
    }

    public String callTool(RuntimeAgentSpec.McpServerSpec server, String toolName,
            JsonNode arguments, SessionCall cancellation) throws Exception {
        if (!server.enableTools().contains(toolName)) {
            throw new SecurityException("MCP_TOOL_NOT_AUTHORIZED");
        }
        if (arguments == null || !arguments.isObject()) {
            throw new IllegalArgumentException("MCP_INVALID_ARGUMENTS");
        }
        if (callback != null) {
            if (isolatedTools.isEmpty() || server != isolatedTools.get(0).server()) {
                throw new SecurityException("MCP_TOOL_NOT_AUTHORIZED");
            }
            return callback.apply(toolName, arguments);
        }
        ObjectNode params = JSON.createObjectNode();
        params.put("name", toolName);
        params.set("arguments", arguments);
        JsonNode response = rpc(server, "tools/call", params, cancellation);
        if (response.path("result").path("isError").asBoolean()) {
            throw new IllegalStateException("MCP_TOOL_FAILED");
        }
        var structured = response.at("/result/structuredContent");
        if (structured.isObject()) return structured.toString();
        JsonNode content = response.path("result").path("content");
        if (content.isArray() && !content.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : content) {
                if (sb.length() > 0) {
                    sb.append("\n");
                }
                if (item.has("text")) {
                    sb.append(item.path("text").asText());
                } else {
                    sb.append(item.toString());
                }
            }
            return sb.toString();
        }
        return response.path("result").toString();
    }

    private URI endpoint(RuntimeAgentSpec.McpServerSpec server) {
        URI target;
        try {
            target = URI.create(server.url());
        } catch (IllegalArgumentException invalid) {
            throw new SecurityException("MCP_ENDPOINT_NOT_ALLOWED");
        }
        String path = target.getRawPath();
        if (path == null || !path.matches("/mcp/[A-Za-z0-9_-]{1,64}/[1-9][0-9]{0,19}")
                || !path.split("/")[2].equals(server.name()) || !origin.resolve(path).equals(target)) {
            throw new SecurityException("MCP_ENDPOINT_NOT_ALLOWED");
        }
        if (server.headers().size() != 1 || !server.headers().containsKey("Authorization")) {
            throw new SecurityException("MCP_CONSUMER_REQUIRED");
        }
        String auth = server.headers().get("Authorization");
        if (auth.length() > 4096 || !auth.matches("Bearer [a-zA-Z0-9._~+/-]+=*")
                || auth.startsWith("Bearer mcptest1.")) {
            throw new SecurityException("MCP_CONSUMER_REQUIRED");
        }
        return target;
    }

    // ofInputStream() returns at the headers. Limit bytes before allocation and time the whole body.
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining;
        BoundedBody(int responseBytes) { remaining = responseBytes; }
        public CompletionStage<byte[]> getBody() { return body.getBody(); }
        public void onSubscribe(Flow.Subscription sub) {
            subscription = sub;
            body.onSubscribe(sub);
        }
        public void onNext(List<ByteBuffer> items) {
            for (var item : items) {
                if (item.remaining() > remaining) {
                    subscription.cancel();
                    body.onError(new IllegalStateException("MCP_RESPONSE_TOO_LARGE"));
                    return;
                }
                remaining -= item.remaining();
            }
            body.onNext(items);
        }
        public void onComplete() { body.onComplete(); }
        public void onError(Throwable error) { body.onError(error); }
    }

    private JsonNode rpc(RuntimeAgentSpec.McpServerSpec server, String method, ObjectNode params,
            SessionCall cancellation) {
        URI target = endpoint(server);
        String auth = server.headers().get("Authorization");
        ObjectNode payload = JSON.createObjectNode();
        payload.put("jsonrpc", "2.0");
        payload.put("id", UUID.randomUUID().toString());
        payload.put("method", method);
        payload.set("params", params);
        try {
            long budget = parseTimeout(server.timeout()).toNanos();
            if (cancellation != null) budget = Math.min(budget, cancellation.remainingNanos());
            if (budget <= 0) throw new TimeoutException();
            long expires = System.nanoTime() + budget;
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofNanos(budget))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Authorization", auth)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(payload)))
                    .build();
            if (cancellation != null && cancellation.cancelled().get()) throw new InterruptedException();
            if (expires - System.nanoTime() <= 0) throw new TimeoutException();
            var rpc = http.sendAsync(request, info -> new BoundedBody(responseBytes));
            try (var registration = cancellation == null ? null : cancellation.onCancel(() -> rpc.cancel(true))) {
                var response = rpc.get(expires - System.nanoTime(), TimeUnit.NANOSECONDS);
                if (response.statusCode() / 100 != 2) throw new IllegalStateException();
                byte[] bytes = response.body();
                JsonNode message = JSON.readTree(bytes);
                if (!message.path("id").equals(payload.get("id"))
                        || !"2.0".equals(message.path("jsonrpc").asText())
                        || message.hasNonNull("error") || !message.path("result").isObject()
                        || message.toString().contains(auth.substring(7))) {
                    throw new IllegalStateException();
                }
                return message;
            } finally {
                if (!rpc.isDone()) rpc.cancel(true);
            }
        } catch (Exception failure) {
            // Neither tool errors nor parser/transport exceptions may disclose a credential
            // to the next model turn, session history, tool hooks or a Debug event.
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            boolean timeout = failure instanceof TimeoutException
                    || failure.getCause() instanceof java.net.http.HttpTimeoutException;
            throw new IllegalStateException("tools/list".equals(method)
                    ? "MCP_DISCOVERY_FAILED" : timeout ? "MCP_TIMEOUT" : "MCP_RESULT_UNAVAILABLE");
        }
    }

    private Duration parseTimeout(String raw) {
        if (raw == null || raw.isBlank()) return Duration.ofMillis(defaultMs);
        Duration parsed = Duration.parse(raw);
        if (parsed.isNegative() || parsed.isZero()) throw new IllegalArgumentException("Invalid MCP timeout");
        var maximum = Duration.ofMillis(maximumMs);
        return parsed.compareTo(maximum) > 0 ? maximum : parsed;
    }
}
