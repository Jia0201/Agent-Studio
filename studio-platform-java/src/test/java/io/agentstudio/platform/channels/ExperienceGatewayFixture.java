package io.agentstudio.platform.channels;

import static io.agentstudio.platform.persistence.ConfigurationStore.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.agentstudio.platform.config.ServiceOrigins;
import io.agentstudio.platform.execution.OfficialServiceClient;

import org.java_websocket.WebSocket;
import org.java_websocket.exceptions.WebsocketNotConnectedException;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Controlled AgentScope execution gateway. No native service route or model connection. */
final class ExperienceGatewayFixture implements AutoCloseable {
    private static final String ROOT = "/internal/isolated/api/";
    private static final String ENGINE = "agentscope-service-java-2.0.5";
    private record Chat(String runtime, String agent, String subject) {}
    private record Follow(String runtime, long cursor) {}

    HttpServer server;
    final Map<String, JsonNode> agents = new ConcurrentHashMap<>();
    final Map<String, ArrayNode> events = new ConcurrentHashMap<>();
    final Map<String, String> identities = new ConcurrentHashMap<>();
    final AtomicInteger requests = new AtomicInteger();
    final AtomicInteger refReads = new AtomicInteger();
    final AtomicInteger catalogReads = new AtomicInteger();
    final AtomicInteger chats = new AtomicInteger();
    final java.util.Set<String> creationKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    final AtomicInteger turns = new AtomicInteger();
    final AtomicInteger httpTurns = new AtomicInteger();
    final AtomicInteger subscriptions = new AtomicInteger();
    final List<Long> subscribeAfter = new CopyOnWriteArrayList<>();
    final AtomicInteger cancels = new AtomicInteger();
    final List<String> eventQueries = new CopyOnWriteArrayList<>();
    volatile boolean failChat, failRegistration, failCancel;
    private final Map<String, Chat> sessions = new ConcurrentHashMap<>();
    private final Map<WebSocket, Follow> followers = new ConcurrentHashMap<>();
    private final String controlToken = UUID.randomUUID().toString();
    private final String epoch = UUID.randomUUID().toString();
    private final String runtimeToken = UUID.randomUUID().toString();
    private final EventPort socket = new EventPort();

    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", x -> {
            requests.incrementAndGet();
            try (x) {
                String path = x.getRequestURI().getPath();
                if (!path.startsWith(ROOT)) reply(x, 404, Map.of());
                else handle(x, path.substring(ROOT.length()));
            }
        });
        server.start();
        socket.start();
        try {
            if (socket.ready.await(10, TimeUnit.SECONDS) && socket.getPort() > 0) return;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        close();
        throw new IOException("Test execution gateway WebSocket did not start");
    }

    @Override
    public void close() {
        if (server != null) server.stop(0);
        try {
            for (var connection : socket.getConnections()) connection.closeConnection(1001, "test ended");
            socket.stop(1000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    URI endpoint() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    OfficialServiceClient client() {
        return client("execution", JSON.createArrayNode());
    }

    OfficialServiceClient client(String mode, JsonNode scopes) {
        return withoutPush(mode, scopes).eventPort(socket.getPort());
    }

    OfficialServiceClient withoutPush(String mode, JsonNode scopes) {
        return new OfficialServiceClient(endpoint(), controlToken, scopes, 8,
                new ServiceOrigins(Map.of("STUDIO_SESSION_SANDBOX_MODE", mode)))
                .dynamicScopes("test").runtime(endpoint(), runtimeToken);
    }

    static void add(ArrayNode raw, String type, Map<String, Object> payload) {
        int sequence = raw.size() + 1;
        String now = java.time.Instant.now().toString();
        var event = raw.addObject().put("id", UUID.randomUUID().toString()).put("type", type)
                .put("seq", sequence).put("createdAt", now).put("occurredAt", now);
        event.set("payload", JSON.valueToTree(payload));
        if (payload.get("run_id") instanceof String run) event.put("run_id", run).put("runId", run);
        if (payload.get("reply_id") instanceof String reply) event.put("reply_id", reply);
    }

    private void handle(HttpExchange x, String path) throws IOException {
        if (path.equals("v1/runtimes")) {
            catalogReads.incrementAndGet();
            reply(x, 200, Map.of("registrationEpoch", epoch, "sessionIsolation", "execution", "runtimes", List.of(Map.of(
                    "id", "agentscope", "engineId", ENGINE, "runner", "harness", "available", true,
                    "enabled", true, "capabilities", List.of("execution-isolation")))));
        } else if (path.startsWith("v1/namespaces")) {
            reply(x, 200, Map.of("name", "controlled"));
        } else if (path.equals("v1/agents")) {
            register(x, JSON.readTree(x.getRequestBody()));
        } else if (path.startsWith("v1/agents/")) {
            var stored = agents.get(path.split("/")[2]);
            if (stored == null) reply(x, 404, Map.of());
            else if (x.getRequestURI().getQuery().contains("registrationOnly=true")) {
                refReads.incrementAndGet();
                var receipt = (ObjectNode) stored.deepCopy();
                receipt.remove("definition");
                reply(x, 200, receipt.put("registrationEpoch", epoch));
            } else reply(x, 200, stored);
        } else if (path.equals("v1/chats") || path.equals("v1/chats/registered")) {
            open(x, JSON.readTree(x.getRequestBody()));
        } else if (path.startsWith("v1/chats/") && path.endsWith("/turns")) {
            httpTurns.incrementAndGet();
            reply(x, 405, Map.of());
        } else if (path.startsWith("sessions/") && path.endsWith("/events")) {
            history(x, path.split("/")[1]);
        } else if (path.startsWith("v1/sessions/") && path.endsWith("/events")) {
            reply(x, 200, Map.of("events", List.of()));
        } else if (path.startsWith("v1/sessions/") && path.endsWith("/cursor")) {
            String runtime = path.split("/")[2];
            reply(x, 200, Map.of("sessionId", runtime, "lastSequence", events.get(runtime).size()));
        } else {
            reply(x, 404, Map.of());
        }
    }

    private void register(HttpExchange x, JsonNode body) throws IOException {
        if (failRegistration) {
            reply(x, 503, Map.of());
            return;
        }
        var entry = JSON.createObjectNode().put("registrationRef", UUID.randomUUID().toString());
        var agent = entry.putObject("agent").put("status", "active").put("runtime", "agentscope")
                .put("engine", ENGINE);
        for (String key : List.of("id", "tenant", "namespace", "agentKey")) agent.set(key, body.get(key));
        entry.set("definition", ((ObjectNode) body.get("definition")).put("version", 1));
        agents.put(agent.get("id").asText(), entry);
        reply(x, 200, entry);
    }

    private static ObjectNode receipt(String runtime) {
        return JSON.createObjectNode().put("sessionId", runtime).put("runtimeSessionId", runtime)
                .put("runtime", "agentscope").put("engine", ENGINE).put("runner", "harness")
                .put("isolation", "execution");
    }

    String subject(String chatId) {
        return sessions.get(chatId).subject();
    }

    private static boolean validRegistration(JsonNode registered, JsonNode body) {
        var owner = registered.at("/agent/namespace");
        if (owner.equals(body.get("namespace")))
            return !body.has("registrationNamespace") && !body.has("registrationRef");
        return owner.equals(body.get("registrationNamespace"))
                && registered.path("registrationRef").equals(body.get("registrationRef"));
    }

    private void open(HttpExchange x, JsonNode body) throws IOException {
        String subject = x.getRequestHeaders().getFirst("X-Studio-Owner");
        String agent = body.path("agentId").asText();
        var registered = agents.get(agent);
        if (subject == null || registered == null
                || !registered.at("/agent/tenant").equals(body.get("tenant"))
                || !epoch.equals(body.path("registrationEpoch").asText())
                || !validRegistration(registered, body)) {
            reply(x, 403, Map.of());
            return;
        }
        if (body.has("creationKey") && !creationKeys.add(subject + "/" + body.get("creationKey").asText())) {
            reply(x, 409, Map.of("error", "SESSION_ALREADY_CREATED"));
            return;
        }
        chats.incrementAndGet();
        String runtime = "exec_" + UUID.randomUUID().toString().replace("-", "");
        String id = UUID.randomUUID().toString();
        sessions.put(id, new Chat(runtime, agent, subject));
        identities.put(runtime, "namespace:" + body.path("tenant").asText() + ":" + body.path("namespace").asText());
        events.put(runtime, JSON.createArrayNode());
        var result = JSON.createObjectNode();
        result.set("chat", receipt(runtime).put("id", id).put("agentId", agent));
        if (body.has("definitionVersion")) result.set("definitionVersion", body.get("definitionVersion"));
        reply(x, failChat ? 503 : 200, result);
    }

    private final class EventPort extends WebSocketServer {
        private final CountDownLatch ready = new CountDownLatch(1);

        EventPort() {
            super(new InetSocketAddress("127.0.0.1", 0), 1);
            setDaemon(true);
            setTcpNoDelay(true);
        }

        @Override public void onStart() { ready.countDown(); }

        @Override public void onOpen(WebSocket ws, ClientHandshake headers) {
            requests.incrementAndGet();
            if (!(ROOT + "turns/ws").equals(headers.getResourceDescriptor())
                    || !runtimeToken.equals(headers.getFieldValue("X-Builder-Internal-Token"))) {
                ws.close(1008);
                return;
            }
            ws.setAttachment(headers);
        }

        @Override public void onMessage(WebSocket ws, String text) {
            ClientHandshake headers = ws.getAttachment();
            ws.setAttachment(null);
            try {
                if (headers == null || !command(ws, headers, JSON.readTree(text))) ws.close(1008);
            } catch (IOException | RuntimeException error) {
                ws.close(1011);
            }
        }

        @Override public void onClose(WebSocket ws, int code, String reason, boolean remote) {
            followers.remove(ws);
        }

        @Override public void onError(WebSocket ws, Exception error) {
            if (ws != null) ws.close(1011);
        }
    }

    private synchronized boolean command(WebSocket ws, ClientHandshake headers, JsonNode command) {
        boolean submit = "submit".equals(command.path("op").textValue());
        String id = command.path(submit ? "chatId" : "sessionId").asText();
        Chat chat = submit ? sessions.get(id) : sessions.values().stream()
                .filter(session -> session.runtime().equals(id)).findFirst().orElse(null);
        if (chat == null || command.size() != 3
                || !chat.subject().equals(headers.getFieldValue("X-Studio-Owner"))
                || !identities.get(chat.runtime()).equals(headers.getFieldValue("X-Builder-Internal-User")))
            return false;
        long cursor;
        if (submit) {
            JsonNode body = command.path("turn");
            if (!("Bearer " + controlToken).equals(headers.getFieldValue("Authorization"))
                    || !chat.agent().equals(body.path("expectedAgentId").textValue())) return false;
            turns.incrementAndGet();
            String message = body.path("message").asText();
            if ("unknown".equals(message)) {
                ws.close(1011);
                return true;
            }
            String run = body.at("/fileContext/runId").asText(UUID.randomUUID().toString());
            var raw = events.get(chat.runtime());
            cursor = raw.size();
            add(raw, "user.message", Map.of("text", message, "run_id", run));
            add(raw, "session.run_started", Map.of("run_id", run));
            ws.send(receipt(chat.runtime()).put("accepted", true).put("chatId", id).put("runId", run)
                    .put("inputEventSeq", cursor + 1).put("privateReceipt", "PRIVATE_RECEIPT").toString());
        } else {
            if (!"subscribe".equals(command.path("op").textValue()) || headers.hasFieldValue("Authorization")
                    || !command.path("after").asText().matches("[0-9]{1,18}")) return false;
            cursor = command.path("after").asLong();
            subscribeAfter.add(cursor);
            subscriptions.incrementAndGet();
        }
        followers.put(ws, new Follow(chat.runtime(), cursor));
        flush(chat.runtime());
        return true;
    }

    synchronized void push(String runtime, String type, Map<String, Object> payload) {
        add(events.get(runtime), type, payload);
        flush(runtime);
    }

    /** Publish staged events only after the test has filled in all source and reply metadata. */
    synchronized void flush(String runtime) {
        followers.forEach((ws, follow) -> {
            if (!runtime.equals(follow.runtime()) || !ws.isOpen()) return;
            long cursor = follow.cursor();
            for (var event : events.get(runtime)) {
                if (event.path("seq").asLong() <= cursor) continue;
                try {
                    ws.send(event.toString());
                } catch (WebsocketNotConnectedException disconnected) {
                    followers.remove(ws);
                    return;
                }
                cursor = event.get("seq").asLong();
            }
            followers.replace(ws, follow, new Follow(runtime, cursor));
        });
    }

    synchronized void disconnect(String runtime) {
        followers.forEach((ws, follow) -> {
            if (runtime.equals(follow.runtime())) ws.close(1011);
        });
    }

    private void history(HttpExchange x, String runtime) throws IOException {
        String identity = identities.get(runtime);
        if (identity == null || !identity.equals(x.getRequestHeaders().getFirst("X-Builder-Internal-User"))) {
            reply(x, 403, Map.of());
            return;
        }
        if ("POST".equals(x.getRequestMethod())) {
            var interrupt = JSON.readTree(x.getRequestBody()).at("/events/0");
            if (!"user.interrupt".equals(interrupt.path("type").asText())
                    || interrupt.at("/payload/run_id").asText().isBlank()) {
                reply(x, 400, Map.of());
                return;
            }
            cancels.incrementAndGet();
            reply(x, failCancel ? 503 : 200, Map.of("accepted", !failCancel));
            return;
        }
        String query = x.getRequestURI().getQuery();
        eventQueries.add(query);
        long after = Long.parseLong(query.split("&")[0].substring("after=".length()));
        reply(x, 200, page(runtime, after, query.contains("reply_preview=true")));
    }

    ArrayNode page(String runtime, long after, boolean preview) {
        var page = JSON.createArrayNode();
        for (var event : events.get(runtime)) {
            if (event.path("seq").asLong() <= after) continue;
            if (!preview && "agent.output.delta".equals(event.path("type").asText())) continue;
            page.add(event);
        }
        return page;
    }

    private static void reply(HttpExchange x, int status, Object body) throws IOException {
        byte[] data = JSON.writeValueAsBytes(body);
        x.sendResponseHeaders(status, data.length);
        x.getResponseBody().write(data);
    }
}
