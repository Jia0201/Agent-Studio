package io.agentstudio.platform.execution;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;
import static io.agentstudio.platform.persistence.Jdbc.id;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentstudio.platform.config.EvaluationConfiguration;
import io.agentstudio.platform.config.SessionMode;

import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** The control plane creates a chat. Only the turn socket may admit a message. */
class EvaluationGatewayFixture {
    private static final String PREFIX = "/internal/isolated";
    static final String ENGINE = ApplicationRuntime.AGENTSCOPE.engine;
    final EvaluationConfiguration evaluation = EvaluationConfiguration.from(Map.of(
            "STUDIO_EVAL_SEED_PROMPT", "seed override", "STUDIO_EVAL_JUDGE_PROMPT", "judge override"));
    final Map<String,JsonNode> registered = new ConcurrentHashMap<>();
    final Map<String,JsonNode> history = new ConcurrentHashMap<>();
    final Map<String,String> systems = new ConcurrentHashMap<>();
    final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();
    final CopyOnWriteArrayList<String> turnSessions = new CopyOnWriteArrayList<>();
    final CopyOnWriteArrayList<String> violations = new CopyOnWriteArrayList<>();
    final CopyOnWriteArrayList<String> closed = new CopyOnWriteArrayList<>();

    final Map<String, String> sessions = new ConcurrentHashMap<>();
    public volatile boolean failObservation;

    /** Retain the gateway's sequence across turns. Each submit socket only emits its own suffix. */
    void appendTurn(String session, ArrayNode events) {
        var all = (ArrayNode) history.get(session);
        turnSessions.add(session);
        for (var event : events) {
            ((ObjectNode) event).put("seq", all.size() + 1);
            all.add(event);
        }
    }

    HttpServer gateway(SessionMode mode, String owner) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            try (x) {
                String path = x.getRequestURI().getPath();
                if (!path.equals("/api/v1/runtimes") && !path.startsWith(PREFIX + "/api/")) {
                    violations.add(path);
                    x.sendResponseHeaders(403, -1);
                    return;
                }
                if (path.startsWith(PREFIX)) path = path.substring(PREFIX.length());
                if (!path.startsWith("/api/v1/namespaces/") && !path.equals("/api/v1/runtimes")
                        && !List.of(owner).equals(x.getRequestHeaders().get("X-Studio-Owner"))) violations.add(path);
                if (path.endsWith("/turns")) {
                    violations.add(path);
                    x.sendResponseHeaders(405, -1);
                    return;
                }
                var data = JSON.readTree(x.getRequestBody());
                var input = data instanceof ObjectNode n ? n : JSON.createObjectNode();
                JsonNode answer = respond(mode, path, input);
                byte[] bytes = JSON.writeValueAsBytes(answer);
                x.sendResponseHeaders(answer == null ? 404 : 200, bytes.length);
                x.getResponseBody().write(bytes);
            }
        });
        server.start();
        return server;
    }

    private JsonNode respond(SessionMode mode, String path, ObjectNode input) throws java.io.IOException {
        var response = JSON.createObjectNode();
        if (path.equals("/api/v1/runtimes")) {
            response.put("sessionIsolation", mode.setting).putArray("runtimes").addObject()
                    .put("id", "agentscope").put("engineId", ENGINE).put("runner", "harness")
                    .put("enabled", true).put("available", true)
                    .putArray("capabilities").add(mode.isolation + "-isolation");
            return response;
        }
        if (path.startsWith("/api/v1/sessions/")) {
            closed.add(path);
            return response.put("status", "closed");
        }
        if (path.equals("/api/workspaces")) return response.put("id","test-workspace");
        if (path.endsWith("/publish")) return response.put("version",1).put("digest","test-digest");
        if (path.startsWith("/api/v1/agents/")) return registered.get(path.substring("/api/v1/agents/".length()));
        if (path.equals("/api/v1/agents")) {
            var definition = (ObjectNode) input.remove("definition");
            response.set("agent",input.put("status","active").put("runtime", "agentscope").put("engine", ENGINE));
            response.set("definition",definition.put("version",1));
            if (registered.putIfAbsent(input.get("id").asText(), response) != null)
                violations.add("duplicate registration");
        } else if (path.equals("/api/v1/chats")) {
            String session = (mode == SessionMode.EXECUTION ? "exec_" : "sbx_") + id().replace("-", "");
            var system = registered.get(input.get("agentId").asText()).at("/definition/system").asText();
            String chat = id();
            sessions.put(chat, session);
            systems.put(session, system);
            history.put(session, JSON.createArrayNode());
            response.set("chat", input.put("id",chat).put("sessionId",session).put("runtimeSessionId",session)
                    .put("runtime","agentscope").put("engine",ENGINE).put("runner","harness").put("isolation",mode.isolation));
        } else if (path.endsWith("/events")) {
            String session = path.split("/")[3];
            if (!history.get(session).isEmpty()) violations.add(path);
            if (failObservation) return null;
            return history.get(session);
        }
        return response;
    }

    static void awaitClientClose(SkillTurnSocketFixture.Connection connection) throws java.io.IOException {
        // GatewayTurnSocket sends a masked Close with code 1000 and an empty reason.
        var in = new DataInputStream(connection.socket().getInputStream());
        assertEquals(0x88, in.readUnsignedByte());
        assertEquals(0x82, in.readUnsignedByte());
        int statusMask = in.readUnsignedShort();
        in.readUnsignedShort(); // Remaining two mask bytes are unused for a two-byte payload.
        assertEquals(WebSocket.NORMAL_CLOSURE, in.readUnsignedShort() ^ statusMask);
        connection.disconnect();
    }
}
