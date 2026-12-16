package io.agentstudio.agent.runtime.pi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pi Agent Runtime engine for studio-agent-java.
 * Coexists with AgentScope and Google ADK while enforcing Studio's pinned model, skill, and MCP
 * security boundaries.
 */
public final class PiRuntimeEngine implements AgentRuntimeEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final PinnedModelResolver modelResolver;
    private final PiAgentLoop agentLoop;
    private final Path sessionStorageDir;
    private final PiDatabase database;
    private final ExecutorService executor;
    private final Map<String, RuntimeAgentSpec> agents = new ConcurrentHashMap<>();
    private final Map<String, PiSessionTree> sessionTrees = new ConcurrentHashMap<>();
    private final Map<String, ConcurrentLinkedQueue<String>> steeringQueues =
            new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> activeRuns = new ConcurrentHashMap<>();

    public PiRuntimeEngine(PinnedModelResolver modelResolver, Path sessionStorageDir) {
        this(
                modelResolver,
                new OpenAiCompatibleClient(),
                new StudioMcpToolClient(),
                List.of(),
                sessionStorageDir);
    }

    public PiRuntimeEngine(
            PinnedModelResolver modelResolver,
            OpenAiCompatibleClient llmClient,
            StudioMcpToolClient mcpClient,
            List<PiToolHook> hooks,
            Path sessionStorageDir) {
        this(modelResolver, llmClient, mcpClient, hooks, sessionStorageDir, null);
    }

    public PiRuntimeEngine(
            PinnedModelResolver modelResolver,
            OpenAiCompatibleClient llmClient,
            StudioMcpToolClient mcpClient,
            List<PiToolHook> hooks,
            Path sessionStorageDir,
            PiDatabase database) {
        this(
                modelResolver,
                (model, messages, tools, cancelled, listener) ->
                        llmClient.complete(model, messages, tools, true, cancelled, listener),
                mcpClient,
                hooks,
                sessionStorageDir,
                database);
    }

    public PiRuntimeEngine(
            PinnedModelResolver modelResolver,
            PiAgentLoop.ModelInvoker modelInvoker,
            StudioMcpToolClient mcpClient,
            List<PiToolHook> hooks,
            Path sessionStorageDir) {
        this(modelResolver, modelInvoker, mcpClient, hooks, sessionStorageDir, null);
    }

    PiRuntimeEngine(
            PinnedModelResolver modelResolver,
            PiAgentLoop.ModelInvoker modelInvoker,
            StudioMcpToolClient mcpClient,
            List<PiToolHook> hooks,
            Path sessionStorageDir,
            PiDatabase database) {
        this.modelResolver = modelResolver;
        this.agentLoop = new PiAgentLoop(modelInvoker, mcpClient, hooks);
        this.sessionStorageDir = sessionStorageDir;
        this.database = database;
        this.executor =
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r, "studio-pi-runtime");
                            t.setDaemon(true);
                            return t;
                        });
    }

    @Override
    public RuntimeKind kind() {
        return RuntimeKind.PI;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String availabilityDetail() {
        String mode = database != null ? "MySQL" : sessionStorageDir != null ? "JSONL" : "in-memory";
        return "Pi Agent Loop ready (session tree + tool hooks, " + mode + ")";
    }

    @Override
    public JsonNode registerAgent(String tenant, String namespace, RuntimeAgentSpec spec) {
        agents.put(scopedKey(tenant, namespace, spec.id()), spec);
        return agentResponse(tenant, namespace, spec);
    }

    @Override
    public JsonNode getAgent(String tenant, String namespace, String agentId) {
        RuntimeAgentSpec spec = agents.get(scopedKey(tenant, namespace, agentId));
        if (spec == null) {
            return null;
        }
        return agentResponse(tenant, namespace, spec);
    }

    @Override
    public RuntimeChatSession createChat(
            String tenant, String namespace, RuntimeAgentSpec spec, String title) {
        String chatId = "pi_chat_" + UUID.randomUUID();
        String sessionId = "pi_sess_" + UUID.randomUUID();
        String runtimeSessionId = sessionId;
        sessionTrees.put(sessionId, database == null ? new PiSessionTree(sessionId, sessionStorageDir)
                : new PiSessionTree(database, new PiDatabase.Owner(sessionId, tenant, namespace, spec.id()), true));
        steeringQueues.put(sessionId, new ConcurrentLinkedQueue<>());
        return new RuntimeChatSession(
                chatId,
                sessionId,
                runtimeSessionId,
                spec.id(),
                tenant,
                namespace,
                title == null || title.isBlank() ? spec.displayName() : title,
                RuntimeKind.PI,
                Instant.now());
    }

    @Override
    public JsonNode submitTurn(
            RuntimeChatSession session,
            RuntimeAgentSpec spec,
            String message,
            RuntimeEventSink sink) {
        if (session.runtimeKind() != RuntimeKind.PI || !session.agentId().equals(spec.id()))
            throw new IllegalArgumentException("Pi runtime or Agent mismatch");
        var owner = new PiDatabase.Owner(session.sessionId(), session.tenant(), session.namespace(), spec.id());
        PiSessionTree tree =
                sessionTrees.computeIfAbsent(
                        session.sessionId(), id -> database == null ? new PiSessionTree(id, sessionStorageDir)
                                : new PiSessionTree(database, owner, false));
        if (database != null) tree.requireOwner(owner);
        RuntimeModelConfig model = modelResolver.resolve(spec.modelId());
        ConcurrentLinkedQueue<String> steering =
                steeringQueues.computeIfAbsent(
                        session.sessionId(), id -> new ConcurrentLinkedQueue<>());
        String runId = UUID.randomUUID().toString();
        AtomicBoolean cancelled = new AtomicBoolean(false);
        activeRuns.put(runId, cancelled);

        executor.submit(
                () -> {
                    try {
                        agentLoop.executeTurn(
                                session, spec, model, tree, runId, message, steering, cancelled, sink);
                    } finally {
                        activeRuns.remove(runId);
                    }
                });

        ObjectNode receipt = JSON.createObjectNode();
        receipt.put("accepted", true);
        receipt.put("chatId", session.chatId());
        receipt.put("sessionId", session.sessionId());
        receipt.put("runId", runId);
        receipt.put("runtime", RuntimeKind.PI.id());
        receipt.put("engine", RuntimeKind.PI.engineId());
        return receipt;
    }

    /** Enqueues a Pi steering message to be injected before the next iteration of a running turn. */
    public void steer(String sessionId, String steeringMessage) {
        ConcurrentLinkedQueue<String> queue = steeringQueues.get(sessionId);
        if (queue != null && steeringMessage != null && !steeringMessage.isBlank()) {
            queue.offer(steeringMessage);
        }
    }

    public PiSessionTree sessionTree(String sessionId) {
        return sessionTrees.get(sessionId);
    }

    @Override
    public JsonNode interrupt(RuntimeChatSession session, String runId, RuntimeEventSink sink) {
        AtomicBoolean flag = activeRuns.get(runId);
        boolean found = flag != null;
        if (found) {
            flag.set(true);
        }
        ObjectNode ack = JSON.createObjectNode();
        ack.put("accepted", true);
        ack.put("runId", runId);
        ack.put("active", found);
        ack.put("runtime", RuntimeKind.PI.id());
        return ack;
    }

    @Override
    public JsonNode listEvents(
            RuntimeChatSession session, long after, int limit, RuntimeEventSink sink) {
        ObjectNode out = JSON.createObjectNode();
        ArrayNode events = out.putArray("events");
        for (var event : sink.list(session.sessionId(), after, limit)) {
            events.add(InMemoryEventStore.toControlPlaneJson(event));
        }
        return out;
    }

    @Override
    public JsonNode listRuntimeEvents(
            RuntimeChatSession session, long after, RuntimeEventSink sink) {
        return InMemoryEventStore.toRuntimeEventArray(sink.list(session.sessionId(), after, 1000));
    }

    @Override
    public void close() {
        executor.shutdownNow();
        if (database != null) database.close();
    }

    private static String scopedKey(String tenant, String namespace, String id) {
        return tenant + "/" + namespace + "/" + id;
    }

    private static ObjectNode agentResponse(
            String tenant, String namespace, RuntimeAgentSpec spec) {
        ObjectNode root = JSON.createObjectNode();
        ObjectNode agent = root.putObject("agent");
        agent.put("id", spec.id());
        agent.put("tenant", tenant);
        agent.put("namespace", namespace);
        agent.put("agentKey", spec.agentKey());
        agent.put("displayName", spec.displayName());
        agent.put("status", "active");
        agent.put("runtime", RuntimeKind.PI.id());
        agent.put("engine", RuntimeKind.PI.engineId());
        ObjectNode def =
                spec.rawDefinition() != null && spec.rawDefinition().isObject()
                        ? (ObjectNode) spec.rawDefinition().deepCopy()
                        : JSON.createObjectNode();
        if (!def.has("version")) {
            def.put("version", 1);
        }
        root.set("definition", def);
        return root;
    }
}
