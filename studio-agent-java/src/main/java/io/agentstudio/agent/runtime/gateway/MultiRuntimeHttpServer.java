package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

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
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Unified HTTP/SSE server exposing:
 * 1. Runtime discovery & selection API (/api/v1/runtimes) for frontend switching.
 * 2. Studio Control Plane & Dataplane protocol compatible with studio-platform-java so AgentScope,
 *    Pi, and Google ADK coexist transparently behind a single endpoint.
 */
public final class MultiRuntimeHttpServer implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMPACTION_HOOK = "/api/v1/hooks/context-compaction";
    private static final String GATEWAY_POLICY = "/api/v1/gateway-policy";

    private final HttpServer server;
    private final ThreadPoolExecutor executor;
    private final RuntimeRegistry registry;
    private final RuntimeAccess access;
    private final GatewayPolicy policy;

    public MultiRuntimeHttpServer(String host, int port, RuntimeRegistry registry) throws IOException {
        this(host, port, registry, RuntimeAccess.load(host, Map.of()));
    }

    MultiRuntimeHttpServer(String host, int port, RuntimeRegistry registry, RuntimeAccess access)
            throws IOException {
        this(host, port, registry, access, new GatewayPolicy(Set.of()));
    }

    MultiRuntimeHttpServer(String host, int port, RuntimeRegistry registry, RuntimeAccess access,
            GatewayPolicy policy) throws IOException {
        this.registry = registry;
        this.access = access;
        this.policy = policy;
        this.server = HttpServer.create(new InetSocketAddress(host, port), GatewayPolicy.HTTP_BACKLOG);
        this.executor =
                new ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS,
                        new java.util.concurrent.SynchronousQueue<>(),
                        r -> {
                            Thread t = new Thread(r, "studio-multi-runtime-http");
                            t.setDaemon(true);
                            return t;
                        });
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) {
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String prefix = GatewayPolicy.SCOPED_PREFIX;
            boolean scopedPath = path.startsWith(prefix + "/api/");
            // Settings always use the scoped control plane, even with session isolation off.
            String route = scopedPath ? path.substring(prefix.length()) : path;
            boolean scopedSessions = registry.scopedSessions() || COMPACTION_HOOK.equals(route)
                    || GATEWAY_POLICY.equals(route);
            if (scopedSessions) path = route;

            if (GatewayPolicy.HEALTH.equals(path) && "GET".equals(method)) {
                ObjectNode health = JSON.createObjectNode();
                health.put("status", "up");
                health.put("service", "studio-agent-java-runtime");
                health.put("sessionIsolation", registry.sessionMode());
                if (registry.durable()) health.put("sessionStorage", "mysql")
                        .put("eventNotifications", registry.notificationsReady() ? "redis" : "degraded");
                health.put("activeRuntime", registry.activeRuntime().id());
                health.put("startupDefaultRuntime", registry.startupDefaultRuntime().id());
                writeJson(exchange, 200, health);
                return;
            }

            if (GatewayPolicy.CATALOGUE.equals(path) && "GET".equals(method)) {
                writeJson(exchange, 200, registry.publicCatalog());
                return;
            }
            boolean pythonPreview = path.matches("/api/sessions/[A-Za-z0-9_-]{1,128}/python-approvals/[^/]+");
            boolean internal = pythonPreview || path.matches("/api/sessions/[^/]+/events(?:/stream)?");
            if (scopedSessions != scopedPath) {
                safeError(exchange, 403, "ISOLATION_ROUTE_MISMATCH");
                return;
            }
            if (!access.authorized(exchange.getRequestHeaders(), internal)) {
                safeError(exchange, 401, "RUNTIME_AUTH_REQUIRED");
                return;
            }
            String owner = null;
            if (scopedSessions && !path.startsWith("/api/v1/namespaces")) {
                var owners = exchange.getRequestHeaders().get("X-Studio-Owner");
                if (owners == null || owners.size() != 1 ||
                        !owners.get(0).matches("[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}")) {
                    safeError(exchange, 403, "SESSION_OWNER_REQUIRED");
                    return;
                }
                owner = owners.get(0);
            }
            if (GATEWAY_POLICY.equals(path)) {
                if (!"GET".equals(method)) {
                    exchange.getResponseHeaders().set("Allow", "GET");
                    safeError(exchange, 405, "METHOD_NOT_ALLOWED");
                } else if (exchange.getRequestURI().getRawQuery() != null || exchange.getRequestBody().read() != -1) {
                    safeError(exchange, 400, "INVALID_RUNTIME_REQUEST");
                } else {
                    writeJson(exchange, 200, policy.snapshot(server.getAddress(), executor.getMaximumPoolSize(), registry));
                }
                return;
            }
            if (COMPACTION_HOOK.equals(path)) {
                compactionHook(exchange, method, owner);
                return;
            }
            Map<String, String> query = parseQuery(exchange.getRequestURI().getRawQuery());
            if ((path.startsWith("/api/v1/agents") || path.startsWith("/api/v1/chats")
                    || path.startsWith("/api/v1/sessions") || path.startsWith("/api/workspaces"))
                    && !RuntimeAccess.validScope(query)) {
                safeError(exchange, 403, "RUNTIME_SCOPE_REQUIRED");
                return;
            }

            if (registry.durable() && "GET".equals(method)
                    && path.matches("/api/(v1/)?sessions/[^/]+/(events|messages|cursor)")
                    && (path.startsWith("/api/v1/") || path.endsWith("/events"))) {
                readHistory(exchange, path, owner, query, internal);
                return;
            }

            if ("/api/v1/runtimes/active".equals(path) && "PUT".equals(method)) {
                JsonNode body = readJson(exchange);
                RuntimeKind next = RuntimeKind.parse(body.path("runtimeId").asText(""));
                registry.selectActiveRuntime(next);
                writeJson(exchange, 200, registry.runtimesPayload());
                return;
            }

            if (path.startsWith("/api/v1/runtimes/bindings/")) {
                String agentId =
                        URLDecoder.decode(
                                path.substring("/api/v1/runtimes/bindings/".length()),
                                StandardCharsets.UTF_8);
                if ("PUT".equals(method)) {
                    JsonNode body = readJson(exchange);
                    RuntimeKind next = RuntimeKind.parse(body.path("runtimeId").asText(""));
                    registry.bindAgentRuntime(agentId, next);
                    writeJson(exchange, 200, registry.runtimesPayload());
                    return;
                }
                if ("DELETE".equals(method)) {
                    registry.unbindAgentRuntime(agentId);
                    writeJson(exchange, 200, registry.runtimesPayload());
                    return;
                }
            }

            if (path.equals("/api/v1/namespaces") && "POST".equals(method)) {
                JsonNode body = readJson(exchange);
                String ns = body.path("name").asText("default");
                registry.createNamespace(ns);
                forwardAgentScopeIfOnline("POST", path, body);
                writeJson(exchange, 201, JSON.createObjectNode().put("name", ns));
                return;
            }
            if (path.startsWith("/api/v1/namespaces/") && "GET".equals(method)) {
                String ns = path.substring("/api/v1/namespaces/".length());
                if (registry.hasNamespace(ns)) {
                    writeJson(exchange, 200, JSON.createObjectNode().put("name", ns));
                } else {
                    writeJson(exchange, 404, JSON.createObjectNode().put("error", "NAMESPACE_NOT_FOUND"));
                }
                return;
            }

            if (!scopedSessions && path.startsWith("/api/workspaces")
                    && "agentscope".equals(exchange.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"))
                    && (("POST".equals(method) && (path.equals("/api/workspaces")
                            || path.matches("/api/workspaces/[A-Za-z0-9_-]{1,128}/publish")))
                        || ("PUT".equals(method) && path.matches("/api/workspaces/[A-Za-z0-9_-]{1,128}/file")))) {
                officialWorkspace(exchange, path, query.get("tenant"), query.get("namespace"));
                return;
            }
            if ("/api/workspaces".equals(path) && "POST".equals(method)) {
                String id = registry.createWorkspace(query.get("tenant"), query.get("namespace"), owner);
                writeJson(exchange, 201, JSON.createObjectNode().put("id", id));
                return;
            }
            if (path.matches("/api/workspaces/[A-Za-z0-9_-]+/file") && "PUT".equals(method)) {
                String wsId = path.split("/")[3];
                registry.checkWorkspace(query.get("tenant"), query.get("namespace"), wsId, owner);
                JsonNode body = readJson(exchange);
                registry.putWorkspaceFile(
                        query.get("tenant"), query.get("namespace"), wsId, body.path("path").asText(""), body.path("content").asText(""));
                writeJson(exchange, 200, JSON.createObjectNode().put("ok", true));
                return;
            }
            if (path.matches("/api/workspaces/[A-Za-z0-9_-]+/publish") && "POST".equals(method)) {
                String wsId = path.split("/")[3];
                registry.checkWorkspace(query.get("tenant"), query.get("namespace"), wsId, owner);
                writeJson(exchange, 200, registry.publishWorkspace(query.get("tenant"), query.get("namespace"), wsId));
                return;
            }

            if ("/api/v1/agents".equals(path) && "POST".equals(method)) {
                JsonNode body = readJson(exchange);
                String tenant = query.getOrDefault("tenant", body.path("tenant").asText("default"));
                String namespace =
                        query.getOrDefault("namespace", body.path("namespace").asText("default"));
                registry.checkWorkspace(tenant, namespace, body.at("/definition/workspaceId").asText(""), owner);
                RuntimeAgentSpec spec = parseAgentSpec(tenant, namespace, body);
                String explicit =
                        firstNonBlank(
                                exchange.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"),
                                body.path("runtime").asText(""));
                JsonNode registered = registry.registerAgent(tenant, namespace, spec, explicit, owner);
                writeJson(exchange, 201, registered);
                return;
            }

            if (path.matches("/api/v1/agents/[A-Za-z0-9_-]+(/definition)?") && "GET".equals(method)) {
                String[] parts = path.split("/");
                String agentId = parts[4];
                String tenant = query.getOrDefault("tenant", "default");
                String namespace = query.getOrDefault("namespace", "default");
                RuntimeAgentSpec spec = registry.findAgentSpec(tenant, namespace, agentId);
                RuntimeKind target = registry.registeredRuntime(tenant, namespace, agentId, owner);
                if (spec == null || target == null) {
                    writeJson(exchange, 404, JSON.createObjectNode().put("error", "AGENT_NOT_FOUND"));
                    return;
                }
                ObjectNode def =
                        spec.rawDefinition() != null && spec.rawDefinition().isObject()
                                ? (ObjectNode) spec.rawDefinition().deepCopy()
                                : JSON.createObjectNode();
                if (scopedSessions) def = IsolatedRuntimeEngine.receipt(spec);
                if (!def.has("version")) {
                    def.put("version", 1);
                }
                if (parts.length == 6 && "definition".equals(parts[5])) {
                    ObjectNode out = JSON.createObjectNode();
                    out.set("definition", def);
                    writeJson(exchange, 200, out);
                    return;
                }
                ObjectNode out = JSON.createObjectNode();
                ObjectNode agent = out.putObject("agent");
                agent.put("id", spec.id());
                agent.put("tenant", tenant);
                agent.put("namespace", namespace);
                agent.put("agentKey", spec.agentKey());
                agent.put("displayName", spec.displayName());
                agent.put("status", "active");
                agent.put("runtime", target.id());
                agent.put("engine", registry.engineId(target));
                out.set("definition", def);
                writeJson(exchange, 200, out);
                return;
            }

            if ("/api/v1/chats".equals(path) && "POST".equals(method)) {
                JsonNode body = readJson(exchange);
                if (scopedSessions && body.has("registrationEpoch")
                        && !registry.registrationEpoch().equals(body.path("registrationEpoch").textValue())) {
                    safeError(exchange, 409, "REGISTRATION_EPOCH_CHANGED");
                    return;
                }
                String tenant = query.getOrDefault("tenant", body.path("tenant").asText("default"));
                String namespace =
                        query.getOrDefault("namespace", body.path("namespace").asText("default"));
                String agentId = body.path("agentId").asText("");
                String title = body.path("title").asText("");
                String explicit =
                        firstNonBlank(
                                exchange.getRequestHeaders().getFirst("X-Studio-Agent-Runtime"),
                                body.path("runtime").asText(""));
                RuntimeChatSession session =
                        registry.createChat(tenant, namespace, agentId, title, explicit, owner);
                ObjectNode out = JSON.createObjectNode();
                ObjectNode chat = out.putObject("chat");
                chat.put("id", session.chatId());
                chat.put("sessionId", session.sessionId());
                chat.put("runtimeSessionId", session.runtimeSessionId());
                chat.put("agentId", session.agentId());
                chat.put("tenant", session.tenant());
                chat.put("namespace", session.namespace());
                chat.put("title", session.title());
                chat.put("runtime", session.runtimeKind().id());
                chat.put("engine", session.engineId());
                if (registry.engine(session.runtimeKind()) instanceof IsolatedRuntimeEngine scopedEngine)
                    chat.put("isolation", scopedEngine.isolation()).put("runner",
                        session.runtimeKind() == RuntimeKind.AGENTSCOPE ? "harness" : session.runtimeKind().id());
                writeJson(exchange, 201, out);
                return;
            }

            if (path.matches("/api/v1/chats/[^/]+/configuration") && "POST".equals(method)) {
                var chat = registry.resolve(path.split("/")[4], owner, true);
                if (!registry.durable() || !RuntimeAccess.owns(chat, query) || !owns(chat, owner)) {
                    writeJson(exchange, 404, JSON.createObjectNode().put("error", "CHAT_NOT_FOUND"));
                    return;
                }
                var body = readJson(exchange);
                if (!body.isObject() || body.size() != 2) throw new IllegalArgumentException();
                var rebound = registry.rebind(chat.chatId(), owner,
                        body.path("previousAgentId").textValue(), body.path("agentId").textValue());
                writeJson(exchange, 200, JSON.createObjectNode().put("chatId", rebound.chatId())
                        .put("sessionId", rebound.sessionId()).put("agentId", rebound.agentId())
                        .put("runtime", rebound.runtimeKind().id()).put("engine", rebound.engineId()));
                return;
            }

            if (path.matches("/api/v1/chats/[^/]+/turns") && "POST".equals(method)) {
                String chatId = path.split("/")[4];
                RuntimeChatSession session = registry.resolve(chatId, owner, true);
                if (!RuntimeAccess.owns(session, query) || !owns(session, owner)) {
                    writeJson(exchange, 404, JSON.createObjectNode().put("error", "CHAT_NOT_FOUND"));
                    return;
                }
                JsonNode body = readJson(exchange);
                String expectedAgentId = body.path("expectedAgentId").textValue();
                String versionId = body.path("applicationVersionId").textValue();
                if (body.has("applicationVersionId") && (!"execution".equals(registry.sessionMode())
                        || expectedAgentId == null || expectedAgentId.isBlank() || versionId == null
                        || !UUID.fromString(versionId).toString().equals(versionId)))
                    throw new IllegalArgumentException();
                if (body.has("expectedAgentId") && !session.agentId().equals(expectedAgentId)) {
                    session = registry.refresh(session, owner);
                    if (!session.agentId().equals(expectedAgentId)) {
                        if (versionId != null) {
                            safeError(exchange, 409, "RUNTIME_BINDING_MISMATCH");
                            return;
                        }
                        throw new IllegalStateException("RUNTIME_BINDING_MISMATCH");
                    }
                }
                RuntimeAgentSpec spec = registry.sessionSpec(session);
                String message = body.path("message").asText("");
                AgentRuntimeEngine engine = registry.engine(session.runtimeKind());
                if ((body.has("fileContext") || body.has("scriptContext"))
                        && !(engine instanceof IsolatedRuntimeEngine))
                    throw new IllegalArgumentException();
                JsonNode receipt = engine instanceof IsolatedRuntimeEngine sandbox
                        ? sandbox.submitTurn(session, spec, message, registry.eventStore(),
                                body.get("fileContext"), body.get("scriptContext"), versionId)
                        : engine.submitTurn(session, spec, message, registry.eventStore());
                writeJson(exchange, 202, receipt);
                return;
            }

            if (scopedSessions && path.matches("/api/v1/sessions/[^/]+") && "DELETE".equals(method)) {
                var session = registry.resolve(path.split("/")[4], owner, false);
                if (!RuntimeAccess.owns(session, query) || !owns(session, owner)) {
                    safeError(exchange, 404, "SESSION_NOT_FOUND");
                    return;
                }
                registry.closeSession(session, owner);
                writeJson(exchange, 200, JSON.createObjectNode().put("status", "closed"));
                return;
            }

            if (path.matches("/api/v1/sessions/[^/]+/events/stream") && "GET".equals(method)) {
                String sessionId = path.split("/")[4];
                RuntimeChatSession session = registry.resolve(sessionId, owner, false);
                if (!RuntimeAccess.owns(session, query) || !owns(session, owner)) {
                    writeJson(
                            exchange, 404, JSON.createObjectNode().put("error", "SESSION_NOT_FOUND"));
                    return;
                }
                long after = parseLong(query.getOrDefault("after", "0"), 0L);
                streamEvents(exchange, session, after);
                return;
            }

            if (path.matches("/api/v1/sessions/[^/]+/events") && "GET".equals(method)) {
                String sessionId = path.split("/")[4];
                RuntimeChatSession session = registry.resolve(sessionId, owner, false);
                if (!RuntimeAccess.owns(session, query) || !owns(session, owner)) {
                    writeJson(
                            exchange, 404, JSON.createObjectNode().put("error", "SESSION_NOT_FOUND"));
                    return;
                }
                long after = parseLong(query.getOrDefault("after", "0"), 0L);
                int limit = (int) parseLong(query.getOrDefault("limit", "200"), 200L);
                AgentRuntimeEngine engine = registry.engine(session.runtimeKind());
                writeJson(
                        exchange,
                        200,
                        engine.listEvents(session, after, limit, registry.eventStore()));
                return;
            }

            if (scopedSessions && pythonPreview && "GET".equals(method)) {
                String[] parts = path.split("/");
                var session = registry.resolveRuntime(parts[3], owner);
                if (!RuntimeAccess.owns(session, exchange.getRequestHeaders()) || !owns(session, owner)
                        || query.size() != 1 || !query.containsKey("runId")) {
                    safeError(exchange, 404, "PYTHON_APPROVAL_NOT_FOUND");
                    return;
                }
                var engine = (IsolatedRuntimeEngine) registry.engine(session.runtimeKind());
                try {
                    writeJson(exchange, 200, engine.previewPython(session, owner, query.get("runId"), parts[5]));
                } catch (TurnPython.Stale stale) {
                    safeError(exchange, 404, "PYTHON_APPROVAL_NOT_FOUND");
                }
                return;
            }

            if (path.matches("/api/sessions/[A-Za-z0-9_-]{1,128}/events/stream")) {
                if (!"GET".equals(method)
                        || !query.equals(Map.of("after", "0", "event_deltas", "agent.message"))) {
                    safeError(exchange, 400, "INVALID_PREVIEW_REQUEST");
                    return;
                }
                var session = registry.resolveRuntime(path.split("/")[3], owner);
                if (!RuntimeAccess.owns(session, exchange.getRequestHeaders()) || !owns(session, owner)
                        || session.runtimeKind() != RuntimeKind.AGENTSCOPE) {
                    safeError(exchange, 404, "SESSION_NOT_FOUND");
                    return;
                }
                var spec = registry.sessionSpec(session);
                if (spec == null || spec.agentKey() == null
                        || !spec.agentKey().matches("studio-builder-[a-f0-9]{64}")) {
                    safeError(exchange, 404, "SESSION_NOT_FOUND");
                    return;
                }
                if (scopedSessions) BuilderPreviewRelay.isolated(exchange, session, registry.eventStore());
                else if (registry.engine(session.runtimeKind()) instanceof AgentScopeProxyEngine proxy)
                    BuilderPreviewRelay.stream(exchange, session, proxy);
                else safeError(exchange, 404, "SESSION_NOT_FOUND");
                return;
            }

            if (path.matches("/api/sessions/[^/]+/events")) {
                String runtimeSessionId = path.split("/")[3];
                RuntimeChatSession session = registry.resolveRuntime(runtimeSessionId, owner);
                if (!RuntimeAccess.owns(session, exchange.getRequestHeaders()) || !owns(session, owner)) {
                    writeJson(
                            exchange, 404, JSON.createObjectNode().put("error", "SESSION_NOT_FOUND"));
                    return;
                }
                AgentRuntimeEngine engine = registry.engine(session.runtimeKind());
                if ("GET".equals(method)) {
                    if (scopedSessions && "true".equals(query.get("reply_preview"))) {
                        long after = Long.parseLong(query.getOrDefault("after", "0"));
                        if (after < 0) throw new IllegalArgumentException();
                        var store = registry.eventStore();
                        var events = store.list(session.sessionId(), after, 1000);
                        boolean more = events.size() == 1000 && !store.list(session.sessionId(),
                                events.get(events.size() - 1).seq(), 1).isEmpty();
                        exchange.getResponseHeaders().set("Cache-Control", "no-store");
                        writeEventPage(exchange, events, more, true);
                        return;
                    }
                    long after = parseLong(query.getOrDefault("after", "0"), 0L);
                    writeJson(
                            exchange,
                            200,
                            engine.listRuntimeEvents(session, after, registry.eventStore()));
                    return;
                }
                if ("POST".equals(method)) {
                    JsonNode body = readJson(exchange);
                    if (engine instanceof IsolatedRuntimeEngine sandbox) {
                        var events = body.path("events");
                        if (body.size() != 1 || !events.isArray() || events.size() != 1)
                            throw new IllegalArgumentException();
                        var event = events.get(0);
                        if ("user.tool_confirmation".equals(event.path("type").textValue())) {
                            if (event.size() != 2) throw new IllegalArgumentException();
                            var receipt = sandbox.decide(session, owner, event.path("payload"), registry.eventStore());
                            writeJson(exchange, 200, receipt);
                            return;
                        }
                        if (!"user.interrupt".equals(event.path("type").textValue()))
                            throw new IllegalArgumentException();
                    }
                    String runId = "";
                    for (JsonNode ev : body.path("events")) {
                        if ("user.interrupt".equals(ev.path("type").asText())) {
                            runId = ev.path("payload").path("run_id").asText("");
                            break;
                        }
                    }
                    writeJson(
                            exchange,
                            200,
                            engine.interrupt(session, runId, registry.eventStore()));
                    return;
                }
            }

            writeJson(exchange, 404, JSON.createObjectNode().put("error", "NOT_FOUND"));
        } catch (TurnPython.Stale stale) {
            safeError(exchange, 409, "TOOL_CONFIRMATION_STALE");
        } catch (IsolatedRuntimeEngine.Unavailable failure) {
            safeError(exchange, 503, failure.getMessage());
        } catch (IllegalArgumentException badRequest) {
            safeError(exchange, 400, "INVALID_RUNTIME_REQUEST");
        } catch (Exception internal) {
            safeError(exchange, 502, "RUNTIME_UNAVAILABLE");
        }
    }

    // Reading immutable evidence must not allocate a worker or require a still-enabled engine.
    private void readHistory(HttpExchange exchange, String path, String owner,
            Map<String,String> query, boolean internal) throws IOException {
        String id = path.split("/")[internal ? 3 : 4];
        var store = registry.historyStore();
        var head = id.matches("exec_[a-f0-9]{32}") ? store.historyHead(id, owner) : null;
        var binding = head == null ? null : head.binding();
        if (binding == null || !(internal ? RuntimeAccess.owns(binding.chat(), exchange.getRequestHeaders())
                : RuntimeAccess.owns(binding.chat(), query))) {
            safeError(exchange, 404, "SESSION_NOT_FOUND");
            return;
        }
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        if (path.endsWith("/cursor")) {
            writeJson(exchange, 200, JSON.createObjectNode().put("sessionId", id)
                    .put("lastSequence", Long.toString(head.lastSequence())));
            return;
        }
        if (path.endsWith("/messages")) {
            long before = Long.parseLong(query.getOrDefault("before", "0"));
            int limit = Integer.parseInt(query.getOrDefault("limit", "50"));
            if (before < 0 || limit < 1 || limit > 200) throw new IllegalArgumentException();
            var page = store.messagePage(id, owner, before, limit);
            var body = JSON.createObjectNode();
            body.set("messages", InMemoryEventStore.toRuntimeEventArray(page.events()));
            if (page.more()) body.put("nextBefore", page.events().get(page.events().size()-1).seq());
            else body.putNull("nextBefore");
            writeJson(exchange, 200, body);
            return;
        }
        long after = Long.parseLong(query.getOrDefault("after", "0"));
        int limit = internal ? 1000 : Integer.parseInt(query.getOrDefault("limit", "200"));
        if (after < 0 || limit < 1) throw new IllegalArgumentException();
        // Keep the ordinary transcript compact. Debug previews share the original sequence and cursor.
        boolean transcript = internal && !(registry.scopedSessions() && "true".equals(query.get("reply_preview")));
        var page = store.page(id, after, limit, transcript);
        writeEventPage(exchange, page.events(), page.more(), internal);
    }

    private static void writeEventPage(HttpExchange exchange, List<RuntimeEvent> events,
            boolean more, boolean internal) throws IOException {
        if (more) exchange.getResponseHeaders().set("X-Studio-Next-After",
                Long.toString(events.get(events.size() - 1).seq()));
        var array = InMemoryEventStore.toRuntimeEventArray(events);
        writeJson(exchange, 200, internal ? array : JSON.createObjectNode().set("events", array));
    }

    private boolean owns(RuntimeChatSession session, String owner) {
        return !registry.scopedSessions()
                || ((IsolatedRuntimeEngine) registry.engine(session.runtimeKind())).owns(session, owner);
    }

    private void streamEvents(HttpExchange exchange, RuntimeChatSession session, long after)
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
                try (InputStream in =
                        proxy.openEventStream(
                                upstreamPath,
                                null)) {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.getResponseHeaders().set("Cache-Control", "no-store");
                    exchange.sendResponseHeaders(200, 0);
                    // The upstream may stay open between turns. Relay even very short frames.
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

    // Only authenticated, explicitly pinned AgentScope requests use the official workspace API.
    // Rebuild the query with the validated scope, never proxy inbound headers or arbitrary paths.
    private void officialWorkspace(HttpExchange exchange, String path, String tenant, String namespace)
            throws Exception {
        if (!(registry.engine(RuntimeKind.AGENTSCOPE) instanceof AgentScopeProxyEngine proxy))
            throw new IllegalStateException("AgentScope gateway not configured");
        boolean create = path.equals("/api/workspaces");
        String id = create ? "" : path.split("/")[3];
        if (!create) registry.requireOfficialWorkspace(tenant, namespace, id);
        var response = proxy.forwardGateway(exchange.getRequestMethod(),
                path + "?tenant=" + tenant + "&namespace=" + namespace, readJson(exchange), null);
        if (create) registry.rememberOfficialWorkspace(tenant, namespace, response.path("id").asText(""));
        else if (path.endsWith("/publish"))
            registry.rememberOfficialVersion(tenant, namespace, id, response);
        writeJson(exchange, create ? 201 : 200, response);
    }

    private void forwardAgentScopeIfOnline(
            String method, String path, JsonNode body) {
        try {
            AgentRuntimeEngine as = registry.engine(RuntimeKind.AGENTSCOPE);
            if (as instanceof AgentScopeProxyEngine proxy && proxy.isAvailable()) {
                proxy.forwardGateway(
                        method, path, body, null);
            }
        } catch (Exception ignored) {
            // AgentScope may be disabled or offline when running Pi / Google ADK standalone.
        }
    }

    private RuntimeAgentSpec parseAgentSpec(String tenant, String namespace, JsonNode body) {
        JsonNode def = body.path("definition");
        String id = body.path("id").asText("");
        if (id.isBlank()) {
            id = UUID.randomUUID().toString();
        }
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
            String displayName, JsonNode def, Map<String,String> files) {
        String modelId = def.path("model").asText("");
        String systemPrompt = def.path("system").asText("");
        int maxIters = def.path("maxIters").asInt(8);
        String workspaceId = def.path("workspaceId").asText("");

        List<RuntimeAgentSpec.SkillSpec> skills = new ArrayList<>();
        for (JsonNode s : def.path("skills")) {
            skills.add(
                    new RuntimeAgentSpec.SkillSpec(
                            s.path("id").asText(""),
                            s.path("name").asText(""),
                            s.path("version").asText("1")));
        }

        List<RuntimeAgentSpec.McpServerSpec> mcpServers = new ArrayList<>();
        for (JsonNode m : def.path("mcpServers")) {
            List<String> enabledTools = new ArrayList<>();
            for (JsonNode t : m.path("enableTools")) {
                enabledTools.add(t.asText());
            }
            Map<String, String> headers = new LinkedHashMap<>();
            if (m.path("headers").isObject()) {
                m.path("headers")
                        .fields()
                        .forEachRemaining(e -> headers.put(e.getKey(), e.getValue().asText()));
            }
            mcpServers.add(
                    new RuntimeAgentSpec.McpServerSpec(
                            m.path("name").asText(""),
                            m.path("url").asText(""),
                            enabledTools,
                            headers,
                            m.path("timeout").asText("PT15S")));
        }

        if (def.path("definitionFiles").isObject()) {
            def.path("definitionFiles")
                    .fields()
                    .forEachRemaining(e -> files.put(e.getKey(), e.getValue().asText()));
        }

        return new RuntimeAgentSpec(
                id,
                tenant,
                namespace,
                agentKey,
                displayName,
                modelId,
                systemPrompt,
                maxIters,
                workspaceId,
                skills,
                mcpServers,
                files,
                def);
    }

    private void compactionHook(HttpExchange exchange, String method, String owner) throws IOException {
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

    private JsonNode readJson(HttpExchange exchange) throws IOException {
        int limit = GatewayPolicy.SCOPED_JSON_MAX_BYTES;
        byte[] raw = registry.scopedSessions() ? exchange.getRequestBody().readNBytes(limit + 1)
                : exchange.getRequestBody().readAllBytes();
        if (registry.scopedSessions() && raw.length > limit) throw new IllegalArgumentException();
        if (raw.length == 0) {
            return JSON.createObjectNode();
        }
        return (registry.scopedSessions() ? SessionNode.JSON : JSON).readTree(raw);
    }

    private static void writeJson(HttpExchange exchange, int status, JsonNode body)
            throws IOException {
        byte[] bytes = JSON.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void safeError(HttpExchange exchange, int status, String message) {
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

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return map;
        }
        for (String pair : raw.split("&")) {
            int idx = pair.indexOf('=');
            String name = URLDecoder.decode(idx < 0 ? pair : pair.substring(0, idx), StandardCharsets.UTF_8);
            String value = idx < 0 ? "" : URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            if (map.putIfAbsent(name, value) != null) throw new IllegalArgumentException("Duplicate query");
        }
        return map;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : (b == null ? "" : b);
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return Long.parseLong(raw.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
        registry.close();
    }
}
