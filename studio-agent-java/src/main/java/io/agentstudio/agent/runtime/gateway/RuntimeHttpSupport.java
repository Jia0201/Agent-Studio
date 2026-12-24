package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import io.agentstudio.agent.runtime.agentscope.AgentScopeProxyEngine;
import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** HTTP/SSE codec, agent-spec parsing, and compaction hook helpers for MultiRuntimeHttpServer. */
final class RuntimeHttpSupport {
    static final ObjectMapper JSON = new ObjectMapper();

    private RuntimeHttpSupport() {}

    static void streamEvents(
            RuntimeRegistry registry, HttpExchange exchange, RuntimeChatSession session, long after)
            throws Exception {
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        if (session.runtimeKind() == RuntimeKind.AGENTSCOPE) {
            AgentRuntimeEngine engine = registry.engine(RuntimeKind.AGENTSCOPE);
            if (engine instanceof AgentScopeProxyEngine proxy) {
                String upstreamPath =
                        "/api/v1/sessions/"
                                + session.sessionId()
                                + "/events/stream?after="
                                + after
                                + "&tenant="
                                + session.tenant()
                                + "&namespace="
                                + session.namespace();
                try (InputStream in = proxy.openEventStream(upstreamPath, null)) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.sendResponseHeaders(200, 0);
                    try (var out = exchange.getResponseBody()) {
                        byte[] buffer = new byte[8192];
                        for (int count; (count = in.read(buffer)) != -1; ) {
                            out.write(buffer, 0, count);
                            out.flush();
                        }
                    }
                    return;
                }
            }
        }

        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, 0);

        BlockingQueue<RuntimeEvent> queue = new LinkedBlockingQueue<>(64);
        var overflow = new java.util.concurrent.atomic.AtomicBoolean();
        try (AutoCloseable sub =
                        registry.eventStore().subscribe(session.sessionId(), after, e -> {
                            if (!overflow.get() && !queue.offer(e)) overflow.set(true);
                        });
                OutputStream out = exchange.getResponseBody()) {
            long idleChecks = 0;
            while (idleChecks < 600 && !(overflow.get() && queue.isEmpty())) {
                RuntimeEvent event = queue.poll(500, TimeUnit.MILLISECONDS);
                if (event == null) {
                    if (sub instanceof GatewayPersistence.Cursor cursor && cursor.closed()) break;
                    idleChecks++;
                    continue;
                }
                idleChecks = 0;
                String frame =
                        "id: "
                                + event.seq()
                                + "\nevent: "
                                + event.type()
                                + "\ndata: "
                                + JSON.writeValueAsString(InMemoryEventStore.toControlPlaneJson(event))
                                + "\n\n";
                out.write(frame.getBytes(StandardCharsets.UTF_8));
                out.flush();
                if (event.type().equals("session.run_finished")
                        || event.type().equals("session.run_failed")
                        || event.type().equals("session.run_cancelled")) {
                    break;
                }
            }
        } catch (IOException disconnected) {
            // Client closed SSE stream; running execution continues cleanly.
        }
    }

    static RuntimeAgentSpec parseAgentSpec(
            RuntimeRegistry registry, String tenant, String namespace, JsonNode body) {
        JsonNode def = body.path("definition");
        String id = body.path("id").asText("");
        if (id.isBlank()) id = UUID.randomUUID().toString();
        String agentKey = body.path("agentKey").asText(id);
        String displayName =
                firstNonBlank(body.path("displayName").asText(""), def.path("name").asText("Agent"));
        String workspaceId = def.path("workspaceId").asText("");
        if (!workspaceId.isBlank() && !def.path("definitionFiles").isEmpty())
            throw new IllegalArgumentException("Ambiguous workspace");
        Map<String, String> files = new LinkedHashMap<>(registry.workspaceFiles(
                tenant, namespace, workspaceId, def.path("workspaceBinding")));
        return pinnedSpec(tenant, namespace, id, agentKey, displayName, def, files);
    }

    static RuntimeAgentSpec pinnedSpec(String tenant, String namespace, String id, String agentKey,
            String displayName, JsonNode def, Map<String, String> files) {
        String modelId = def.path("model").asText("");
        String systemPrompt = def.path("system").asText("");
        int maxIters = def.path("maxIters").asInt(8);
        String workspaceId = def.path("workspaceId").asText("");

        List<RuntimeAgentSpec.SkillSpec> skills = new ArrayList<>();
        for (JsonNode s : def.path("skills")) {
            skills.add(new RuntimeAgentSpec.SkillSpec(
                    s.path("id").asText(""), s.path("name").asText(""), s.path("version").asText("1")));
        }

        List<RuntimeAgentSpec.McpServerSpec> mcpServers = new ArrayList<>();
        for (JsonNode m : def.path("mcpServers")) {
            List<String> enabledTools = new ArrayList<>();
            for (JsonNode t : m.path("enableTools")) enabledTools.add(t.asText());
            Map<String, String> headers = new LinkedHashMap<>();
            if (m.path("headers").isObject()) {
                m.path("headers").fields().forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
            }
            mcpServers.add(new RuntimeAgentSpec.McpServerSpec(
                    m.path("name").asText(""),
                    m.path("url").asText(""),
                    enabledTools,
                    headers,
                    m.path("timeout").asText("PT15S")));
        }

        if (def.path("definitionFiles").isObject()) {
            def.path("definitionFiles").fields().forEachRemaining(e -> files.put(e.getKey(), e.getValue().asText()));
        }

        return new RuntimeAgentSpec(
                id, tenant, namespace, agentKey, displayName, modelId, systemPrompt,
                maxIters, workspaceId, skills, mcpServers, files, def);
    }

    static void compactionHook(
            RuntimeRegistry registry, HttpExchange exchange, String method, String owner) throws IOException {
        if (!"execution".equals(registry.sessionMode()) || owner == null) {
            safeError(exchange, 503, "HOOK_RUNTIME_UNAVAILABLE");
            return;
        }
        if (!registry.durable()) {
            safeError(exchange, 503, "HOOK_STORAGE_UNAVAILABLE");
            return;
        }
        if (exchange.getRequestURI().getRawQuery() != null || !("GET".equals(method) || "PUT".equals(method))) {
            safeError(exchange, 400, "HOOK_CONFIG_INVALID");
            return;
        }
        JsonNode update = null;
        try {
            byte[] raw = exchange.getRequestBody().readNBytes(1025);
            if ("PUT".equals(method)) {
                if (raw.length == 0 || raw.length > 1024) throw new IllegalArgumentException();
                update = SessionNode.JSON.readTree(raw);
                if (!update.isObject() || update.size() != 2 || !update.path("enabled").isBoolean()
                        || !update.path("revision").isIntegralNumber() || !update.path("revision").canConvertToLong()
                        || update.path("revision").longValue() < 0
                        || update.path("revision").longValue() > 9007199254740991L)
                    throw new IllegalArgumentException();
            } else if (raw.length != 0) throw new IllegalArgumentException();
        } catch (IOException | IllegalArgumentException invalid) {
            safeError(exchange, 400, "HOOK_CONFIG_INVALID");
            return;
        }
        JsonNode result;
        try {
            var store = registry.historyStore();
            result = update == null ? store.compactionHook(owner) :
                    store.setCompactionHook(owner, update.get("enabled").booleanValue(), update.get("revision").longValue());
        } catch (IllegalStateException rejected) {
            if ("HOOK_REVISION_CONFLICT".equals(rejected.getMessage()))
                safeError(exchange, 409, "HOOK_REVISION_CONFLICT");
            else safeError(exchange, 503, "HOOK_STORAGE_UNAVAILABLE");
            return;
        }
        writeJson(exchange, 200, result);
    }

    static JsonNode readJson(RuntimeRegistry registry, HttpExchange exchange) throws IOException {
        int limit = GatewayPolicy.SCOPED_JSON_MAX_BYTES;
        byte[] raw = registry.scopedSessions() ? exchange.getRequestBody().readNBytes(limit + 1)
                : exchange.getRequestBody().readAllBytes();
        if (registry.scopedSessions() && raw.length > limit) throw new IllegalArgumentException();
        if (raw.length == 0) return JSON.createObjectNode();
        return (registry.scopedSessions() ? SessionNode.JSON : JSON).readTree(raw);
    }

    static void writeJson(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    static void safeError(HttpExchange exchange, int status, String message) {
        try {
            writeJson(
                    exchange,
                    status,
                    JSON.createObjectNode()
                            .put("error", message == null || message.isBlank() ? "ERROR" : message));
        } catch (IOException ignored) {
            // Connection already closed.
        }
    }

    static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) return map;
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            String name = URLDecoder.decode(idx < 0 ? pair : pair.substring(0, idx), StandardCharsets.UTF_8);
            String value = idx < 0 ? "" : URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            if (map.putIfAbsent(name, value) != null) throw new IllegalArgumentException("Duplicate query");
        }
        return map;
    }

    static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    static long parseLong(String raw, long fallback) {
        try {
            return Long.parseLong(raw.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
