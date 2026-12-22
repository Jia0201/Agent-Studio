package io.agentstudio.agent.runtime.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;

import java.io.InputStream;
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
public final class StudioMcpToolClient {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record DiscoveredTool(
            RuntimeAgentSpec.McpServerSpec server,
            String name,
            String description,
            JsonNode inputSchema) {}

    private static final int MAX_RESPONSE = 1_048_576;
    // Extra workers are bounded across sessions. Saturation falls back to the requesting
    // thread without queuing other users' connection settings. Never parallelize tools/call.
    private static final int DISCOVERY_WIDTH = 4;
    private static final ThreadPoolExecutor DISCOVERY = new ThreadPoolExecutor(
            0, DISCOVERY_WIDTH, 15, TimeUnit.SECONDS, new SynchronousQueue<>(), task -> {
                var worker = new Thread(null, task, "studio-mcp-discovery", 0, false);
                worker.setDaemon(true);
                return worker;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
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
        origin = null;
        var names = tools.stream().map(OpenAiCompatibleClient.ToolDefinition::name).toList();
        if (Set.copyOf(names).size() != names.size()) throw new SecurityException("MCP_TOOL_NAME_CONFLICT");
        var server = new RuntimeAgentSpec.McpServerSpec("isolated", "", names, Map.of(), "");
        isolatedTools = tools.stream().map(tool -> new DiscoveredTool(server, tool.name(),
                tool.description(), tool.parametersSchema().deepCopy())).toList();
    }

    public StudioMcpToolClient() {
        this(System.getenv().getOrDefault("STUDIO_TRUSTED_MCP_ORIGIN", "http://127.0.0.1:18105"));
    }

    public StudioMcpToolClient(String trustedOrigin) {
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
        this.http =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    public List<DiscoveredTool> discoverTools(List<RuntimeAgentSpec.McpServerSpec> servers) {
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
        if (enabled.size() == 1) return discover(enabled.get(0));
        for (int i = 0; i < enabled.size(); i += DISCOVERY_WIDTH) {
            var tasks = new ArrayList<Future<List<DiscoveredTool>>>();
            try {
                for (var server : enabled.subList(i, Math.min(i + DISCOVERY_WIDTH, enabled.size())))
                    tasks.add(DISCOVERY.submit(() -> discover(server)));
                for (var task : tasks) result.addAll(task.get());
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

    private List<DiscoveredTool> discover(RuntimeAgentSpec.McpServerSpec server) {
        var tools = rpc(server, "tools/list", JSON.createObjectNode()).path("result").path("tools");
        if (!tools.isArray()) throw new IllegalStateException("MCP_INVALID_CATALOG");
        var pending = new HashSet<>(server.enableTools());
        var result = new ArrayList<DiscoveredTool>();
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText("");
            if (!server.enableTools().contains(name)) continue;
            if (!pending.remove(name) || !tool.path("inputSchema").isObject())
                throw new IllegalStateException("MCP_INVALID_CATALOG");
            result.add(new DiscoveredTool(server, name, tool.path("description").asText(""),
                    tool.path("inputSchema")));
        }
        if (!pending.isEmpty()) throw new IllegalStateException("MCP_CATALOG_DRIFT");
        return result;
    }

    public String callTool(
            RuntimeAgentSpec.McpServerSpec server, String toolName, JsonNode arguments)
            throws Exception {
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
        JsonNode response = rpc(server, "tools/call", params);
        if (response.path("result").path("isError").asBoolean()) {
            throw new IllegalStateException("MCP_TOOL_FAILED");
        }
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

    private JsonNode rpc(RuntimeAgentSpec.McpServerSpec server, String method, ObjectNode params) {
        URI target = endpoint(server);
        String auth = server.headers().get("Authorization");
        ObjectNode payload = JSON.createObjectNode();
        payload.put("jsonrpc", "2.0");
        payload.put("id", UUID.randomUUID().toString());
        payload.put("method", method);
        payload.set("params", params);
        try {
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(parseTimeout(server.timeout()))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("Authorization", auth)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(payload)))
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                if (response.statusCode() / 100 != 2) throw new IllegalStateException();
                byte[] bytes = stream.readNBytes(MAX_RESPONSE + 1);
                if (bytes.length > MAX_RESPONSE) throw new IllegalStateException();
                JsonNode message = JSON.readTree(bytes);
                if (!message.path("id").equals(payload.get("id"))
                        || !"2.0".equals(message.path("jsonrpc").asText())
                        || message.hasNonNull("error") || !message.path("result").isObject()
                        || message.toString().contains(auth.substring(7))) {
                    throw new IllegalStateException();
                }
                return message;
            }
        } catch (Exception failure) {
            // Neither tool errors nor parser/transport exceptions may disclose a credential
            // to the next model turn, session history, tool hooks or a Debug event.
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("tools/list".equals(method)
                    ? "MCP_DISCOVERY_FAILED" : "MCP_RESULT_UNAVAILABLE");
        }
    }

    private static Duration parseTimeout(String raw) {
        if (raw == null || raw.isBlank()) {
            return Duration.ofSeconds(15);
        }
        try {
            Duration parsed = Duration.parse(raw);
            if (!parsed.isNegative() && !parsed.isZero() && parsed.compareTo(Duration.ofSeconds(30)) <= 0) return parsed;
            return Duration.ofSeconds(15);
        } catch (Exception ignored) {
            return Duration.ofSeconds(15);
        }
    }
}
