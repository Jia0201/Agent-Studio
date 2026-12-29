package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.agentstudio.agent.runtime.spi.AgentRuntimeDescriptor;
import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Coordinates coexisting AgentScope, Pi, and Google ADK engines.
 * Allows selecting the active default runtime at startup or from the frontend, binding specific
 * agents to a runtime, and permanently pinning every created session to its creation-time engine.
 */
public final class RuntimeRegistry implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<RuntimeKind, AgentRuntimeEngine> engines;
    private final Set<RuntimeKind> enabledRuntimes;
    private final RuntimeKind startupDefaultRuntime;
    private final AtomicReference<RuntimeKind> activeRuntime;
    private final Map<String, RuntimeKind> agentBindings = new ConcurrentHashMap<>();
    private final Map<String, RuntimeAgentSpec> registeredAgents = new ConcurrentHashMap<>();
    private record IsolationBinding(String owner, RuntimeKind runtime, RuntimeAgentSpec spec, String ref) {
        @Override public String toString() { return "IsolationBinding[protected]"; }
    }
    private final Map<String, IsolationBinding> frozen = new ConcurrentHashMap<>();
    // Changes whenever the in-memory registry is replaced. No user or agent information.
    private final String registrationEpoch = UUID.randomUUID().toString();

    String registrationEpoch() { return registrationEpoch; }
    private record WorkspaceKey(String tenant, String namespace, String id) {}
    private record PublishedFiles(String digest, Map<String, String> files) {}
    private static final class Workspace {
        final boolean official;
        final String owner;
        final Map<String, String> draft = new LinkedHashMap<>();
        final Map<Integer, PublishedFiles> versions = new LinkedHashMap<>();

        Workspace(boolean official, String owner) {
            this.official = official;
            this.owner = owner;
        }
    }
    private final Map<WorkspaceKey, Workspace> workspaces = new ConcurrentHashMap<>();
    private final Map<String, Boolean> namespaces = new ConcurrentHashMap<>();
    private final Map<String, RuntimeChatSession> sessionsByChatId = new ConcurrentHashMap<>();
    private final Map<String, RuntimeChatSession> sessionsBySessionId = new ConcurrentHashMap<>();
    private final Map<String, RuntimeChatSession> sessionsByRuntimeSessionId =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper;
    private final RuntimeEventSink eventStore;
    private final GatewayPersistence persistence;
    private final StudioMcpToolClient mcp;

    public RuntimeRegistry(
            RuntimeKind startupDefaultRuntime,
            Set<RuntimeKind> enabledRuntimes,
            List<AgentRuntimeEngine> engineList) {
        this(startupDefaultRuntime, enabledRuntimes, engineList, null);
    }

    RuntimeRegistry(RuntimeKind startupDefaultRuntime, Set<RuntimeKind> enabledRuntimes,
            List<AgentRuntimeEngine> engineList, GatewayPersistence persistence) {
        this(startupDefaultRuntime, enabledRuntimes, engineList, persistence, null);
    }

    RuntimeRegistry(RuntimeKind startupDefaultRuntime, Set<RuntimeKind> enabledRuntimes,
            List<AgentRuntimeEngine> engineList, GatewayPersistence persistence, StudioMcpToolClient mcp) {
        this.mcp = mcp;
        this.persistence = persistence;
        this.eventStore = persistence == null ? new InMemoryEventStore() : persistence;
        this.startupDefaultRuntime = startupDefaultRuntime;
        this.enabledRuntimes = Set.copyOf(enabledRuntimes);
        this.activeRuntime = new AtomicReference<>(startupDefaultRuntime);
        Map<RuntimeKind, AgentRuntimeEngine> map = new EnumMap<>(RuntimeKind.class);
        for (AgentRuntimeEngine engine : engineList) {
            map.put(engine.kind(), engine);
        }
        if (!map.containsKey(startupDefaultRuntime)) {
            throw new IllegalArgumentException(
                    "Default runtime is not registered: " + startupDefaultRuntime.id());
        }
        this.engines = Map.copyOf(map);
        for (AgentRuntimeEngine engine : engines.values()) {
            String mode = engine instanceof IsolatedRuntimeEngine scoped ? scoped.sessionMode() : "off";
            if (!sessionMode().equals(mode)) throw new IllegalArgumentException("Inconsistent session mode");
        }
        if (engines.get(startupDefaultRuntime) instanceof IsolatedRuntimeEngine scoped
                && "execution".equals(scoped.sessionMode())) {
            reaper = Executors.newSingleThreadScheduledExecutor(task -> {
                var thread = new Thread(task, "studio-idle-conversations");
                thread.setDaemon(true);
                return thread;
            });
            int interval = scoped.sessionScanSeconds();
            reaper.scheduleWithFixedDelay(() -> expireIdle(System.nanoTime()), interval, interval, TimeUnit.SECONDS);
        } else reaper = null;
    }

    public RuntimeKind startupDefaultRuntime() {
        return startupDefaultRuntime;
    }

    String sessionMode() {
        return engines.get(startupDefaultRuntime) instanceof IsolatedRuntimeEngine scoped
                ? scoped.sessionMode() : "off";
    }

    boolean scopedSessions() {
        return engines.get(startupDefaultRuntime) instanceof IsolatedRuntimeEngine;
    }

    public RuntimeKind activeRuntime() {
        return activeRuntime.get();
    }

    public RuntimeKind selectActiveRuntime(RuntimeKind kind) {
        requireEnabled(kind);
        activeRuntime.set(kind);
        return kind;
    }

    public void bindAgentRuntime(String agentId, RuntimeKind kind) {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("Agent identifier is required");
        }
        requireEnabled(kind);
        agentBindings.put(agentId, kind);
    }

    public void unbindAgentRuntime(String agentId) {
        if (agentId != null) {
            agentBindings.remove(agentId);
        }
    }

    public RuntimeKind resolveRuntimeForAgent(String agentId, String explicitOverride) {
        if (explicitOverride != null && !explicitOverride.isBlank()) {
            RuntimeKind override = RuntimeKind.parse(explicitOverride);
            requireEnabled(override);
            return override;
        }
        if (agentId != null && agentBindings.containsKey(agentId)) {
            return agentBindings.get(agentId);
        }
        return activeRuntime.get();
    }

    public AgentRuntimeEngine engine(RuntimeKind kind) {
        requireEnabled(kind);
        AgentRuntimeEngine engine = engines.get(kind);
        if (engine == null) {
            throw new IllegalArgumentException("Runtime not registered: " + kind.id());
        }
        return engine;
    }

    public RuntimeEventSink eventStore() {
        return eventStore;
    }

    private final Map<RuntimeKind, Boolean> publicAvailability = new EnumMap<>(RuntimeKind.class);
    private long publicCheckedAt;

    private synchronized boolean publicReady(RuntimeKind kind) {
        // The local Pi handshake is an in-memory snapshot. Caching it can hide both
        // initial SDK readiness and a failed replacement for the full probe interval.
        if (kind == RuntimeKind.PI && engines.get(kind) instanceof IsolatedRuntimeEngine local
                && RuntimeKind.NATIVE_PI.equals(local.engineId())) return local.isAvailable();
        // Avoid letting repeated unauthenticated catalogue reads trigger a stream of health probes.
        long now = System.nanoTime();
        if (publicAvailability.isEmpty() || now - publicCheckedAt >= java.util.concurrent.TimeUnit.SECONDS.toNanos(5)) {
            for (var enabled : enabledRuntimes) {
                var engine = engines.get(enabled);
                publicAvailability.put(enabled, engine != null && engine.isAvailable());
            }
            publicCheckedAt = System.nanoTime();
        }
        return publicAvailability.getOrDefault(kind, false);
    }

    ObjectNode publicCatalog() {
        return runtimesPayload(true);
    }

    String engineId(RuntimeKind kind) {
        return engines.get(kind) instanceof IsolatedRuntimeEngine engine ? engine.engineId() : kind.engineId();
    }

    public ObjectNode runtimesPayload() {
        return runtimesPayload(false);
    }

    // Listing the configured allowlist must not probe engines or expose agent bindings.
    ArrayNode enabledRuntimeIds() {
        var ids = JSON.createArrayNode();
        for (RuntimeKind kind : RuntimeKind.values()) {
            if (enabledRuntimes.contains(kind)) ids.add(kind.id());
        }
        return ids;
    }

    private ObjectNode runtimesPayload(boolean publicView) {
        ObjectNode root = JSON.createObjectNode();
        RuntimeKind active = activeRuntime.get();
        root.put("activeRuntime", active.id());
        root.put("startupDefaultRuntime", startupDefaultRuntime.id());
        root.put("sessionIsolation", sessionMode());
        if (scopedSessions()) root.put("registrationEpoch", registrationEpoch);
        if (scopedSessions() && !enabledRuntimes.isEmpty() && enabledRuntimes.stream().allMatch(
                kind -> engines.get(kind) instanceof IsolatedRuntimeEngine sandbox && sandbox.pythonEnabled()))
            root.put("pythonAnalysis", true);
        root.set("enabledRuntimes", enabledRuntimeIds());
        ArrayNode list = root.putArray("runtimes");
        for (RuntimeKind kind : RuntimeKind.values()) {
            boolean enabled = enabledRuntimes.contains(kind);
            if (publicView) {
                boolean ready = enabled && publicReady(kind);
                String state = !enabled ? "disabled" : ready ? "ready" : "degraded";
                // Construct the response from fixed public metadata only, never private engine details.
                list.add(JSON.valueToTree(AgentRuntimeDescriptor.of(kind, enabled, ready, kind == active, state, state)));
                continue;
            }
            AgentRuntimeEngine engine = engines.get(kind);
            AgentRuntimeDescriptor desc =
                    engine != null
                            ? engine.descriptor(enabled, kind == active)
                            : AgentRuntimeDescriptor.of(
                                    kind,
                                    false,
                                    false,
                                    false,
                                    "disabled",
                                    "Disabled at startup");
            list.add(JSON.valueToTree(desc));
        }
        ObjectNode bindingsNode = root.putObject("bindings");
        if (scopedSessions()) for (JsonNode item : list) {
            ObjectNode entry = (ObjectNode) item;
            String id = item.path("id").asText();
            entry.put("runner", id.equals("agentscope") ? "harness" : id);
            var supported = entry.putArray("capabilities");
            boolean sdkPi = "pi".equals(id) && RuntimeKind.NATIVE_PI.equals(engineId(RuntimeKind.PI));
            if (sdkPi) {
                entry.put("engineId", RuntimeKind.NATIVE_PI).put("displayName", "Pi Coding Agent")
                        .put("version", RuntimeKind.PI_SDK_VERSION).put("upstreamUrl", "https://github.com/earendil-works/pi");
            }
            if (durable() && entry.path("available").asBoolean()) {
                supported.add("durable-history");
                if (sdkPi) supported.add("session-tree");
                if (sdkPi || !"pi".equals(id)) supported.add("native-compaction");
            }
            for (String capability : List.of("skills", "mcp", "streaming", "cancel",
                    "execution".equals(sessionMode()) ? "execution-isolation" : "session-isolation"))
                supported.add(capability);
        }
        if (!publicView) agentBindings.forEach((k, v) -> bindingsNode.put(k, v.id()));
        return root;
    }

    public boolean hasNamespace(String namespace) {
        return namespaces.containsKey(namespace);
    }

    public void createNamespace(String namespace) {
        namespaces.put(namespace, true);
    }

    String createWorkspace(String tenant, String namespace) {
        return createWorkspace(tenant, namespace, null);
    }

    String createWorkspace(String tenant, String namespace, String owner) {
        if (scopedSessions() && owner == null) throw new IllegalArgumentException();
        String id = "ws_" + UUID.randomUUID().toString().replace("-", "");
        workspaces.put(new WorkspaceKey(tenant, namespace, id), new Workspace(false, owner));
        return id;
    }

    void checkWorkspace(String tenant, String namespace, String id, String owner) {
        if (scopedSessions() && !id.isBlank() && (owner == null
                || !owner.equals(requireWorkspace(tenant, namespace, id).owner)))
            throw new IllegalArgumentException("Invalid workspace owner");
    }

    // Keep only the scoped official reference. Its files belong to AgentScope, not the other engines.
    void rememberOfficialWorkspace(String tenant, String namespace, String id) {
        if (!id.matches("[A-Za-z0-9_-]{1,128}")
                || workspaces.putIfAbsent(new WorkspaceKey(tenant, namespace, id), new Workspace(true, null)) != null)
            throw new IllegalStateException("Invalid official workspace");
    }

    void requireOfficialWorkspace(String tenant, String namespace, String id) {
        if (!requireWorkspace(tenant, namespace, id).official)
            throw new IllegalArgumentException("Invalid workspace origin");
    }

    void rememberOfficialVersion(String tenant, String namespace, String id, JsonNode published) {
        var workspace = requireWorkspace(tenant, namespace, id);
        int version = published.path("version").asInt();
        String digest = published.path("digest").asText("");
        if (!workspace.official || version < 1 || digest.isBlank())
            throw new IllegalStateException("Invalid official publication");
        synchronized (workspace) {
            var prior = workspace.versions.putIfAbsent(version, new PublishedFiles(digest, Map.of()));
            if (prior != null && !prior.digest().equals(digest))
                throw new IllegalStateException("Inconsistent official publication");
        }
    }

    private Workspace requireWorkspace(String tenant, String namespace, String id) {
        var workspace = workspaces.get(new WorkspaceKey(tenant, namespace, id));
        if (workspace == null) throw new IllegalArgumentException("Invalid workspace");
        return workspace;
    }

    void putWorkspaceFile(String tenant, String namespace, String id, String path, String content) {
        var workspace = requireWorkspace(tenant, namespace, id);
        if (workspace.official) throw new IllegalArgumentException("Not a local workspace");
        synchronized (workspace) {
            workspace.draft.put(path, content == null ? "" : content);
        }
    }

    ObjectNode publishWorkspace(String tenant, String namespace, String id) throws Exception {
        var workspace = requireWorkspace(tenant, namespace, id);
        if (workspace.official) throw new IllegalArgumentException("Not a local workspace");
        synchronized (workspace) {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            workspace.draft.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> {
                        sha.update(e.getKey().getBytes(StandardCharsets.UTF_8));
                        sha.update((byte) 0);
                        sha.update(e.getValue().getBytes(StandardCharsets.UTF_8));
                        sha.update((byte) 0);
                    });
            int version = workspace.versions.size() + 1;
            String digest = HexFormat.of().formatHex(sha.digest());
            workspace.versions.put(version, new PublishedFiles(digest, Map.copyOf(workspace.draft)));
            return JSON.createObjectNode().put("workspaceId", id).put("version", version).put("digest", digest);
        }
    }

    Map<String, String> workspaceFiles(String tenant, String namespace, String id, JsonNode binding) {
        if (id == null || id.isBlank()) {
            if (!binding.isMissingNode()) throw new IllegalArgumentException("Missing workspace");
            return Map.of();
        }
        var workspace = requireWorkspace(tenant, namespace, id);
        synchronized (workspace) {
            var saved = workspace.versions.get(binding.path("version").asInt());
            if (saved == null || !saved.digest().equals(binding.path("digest").asText()))
                throw new IllegalArgumentException("Invalid workspace revision");
            return saved.files();
        }
    }

    public JsonNode registerAgent(
            String tenant, String namespace, RuntimeAgentSpec spec, String explicitRuntime)
            throws Exception {
        return registerAgent(tenant, namespace, spec, explicitRuntime, null);
    }

    JsonNode registerAgent(String tenant, String namespace, RuntimeAgentSpec spec,
            String explicitRuntime, String owner) throws Exception {
        RuntimeKind target = resolveRuntimeForAgent(spec.id(), explicitRuntime);
        if (!scopedSessions() && SessionPermissions.modelPins(spec) != null)
            throw new IllegalArgumentException("Model pins require scoped registration");
        if (scopedSessions()) {
            if (owner == null || !spec.id().matches("[a-zA-Z0-9_-]{1,128}")
                    || explicitRuntime == null || explicitRuntime.isBlank())
                throw new IllegalArgumentException("Sandbox requires a fixed runtime");
            checkWorkspace(tenant, namespace, spec.workspaceId(), owner);
            var scoped = (IsolatedRuntimeEngine) engine(target);
            var result = (ObjectNode) scoped.registerAgent(tenant, namespace, spec);
            String key = agentScopeKey(tenant, namespace, spec.id());
            var binding = frozen.computeIfAbsent(key, ignored -> new IsolationBinding(owner, target, spec,
                    spec.agentKey().startsWith("studio-builder-") ? null : UUID.randomUUID().toString()));
            if (!binding.owner().equals(owner) || binding.runtime() != target || !binding.spec().equals(spec))
                throw new IllegalArgumentException("Cannot change a frozen agent");
            if (binding.ref() != null) result.put("registrationRef", binding.ref());
            return result;
        }
        // Explicitly pinned applications must reach their real control plane. Only unpinned
        // legacy registrations can use local metadata while the AgentScope service is offline.
        if (officialWorkspace(tenant, namespace, spec)
                || (target == RuntimeKind.AGENTSCOPE && explicitRuntime != null && !explicitRuntime.isBlank())) {
            if (target != RuntimeKind.AGENTSCOPE)
                throw new IllegalArgumentException("Workspace requires AgentScope");
            var registered = engine(target).registerAgent(tenant, namespace, spec);
            registeredAgents.put(agentScopeKey(tenant, namespace, spec.id()), spec);
            return registered;
        }
        registeredAgents.put(agentScopeKey(tenant, namespace, spec.id()), spec);
        // Register into all enabled local runtimes so sessions can be spawned on any coexisting
        // engine without re-uploading the definition.
        for (RuntimeKind kind : enabledRuntimes) {
            if (kind == RuntimeKind.AGENTSCOPE) {
                continue;
            }
            AgentRuntimeEngine engine = engines.get(kind);
            if (engine != null) {
                engine.registerAgent(tenant, namespace, spec);
            }
        }
        if (target == RuntimeKind.AGENTSCOPE) {
            AgentRuntimeEngine asEngine = engines.get(RuntimeKind.AGENTSCOPE);
            if (asEngine != null && asEngine.isAvailable()) {
                return asEngine.registerAgent(tenant, namespace, spec);
            }
        }
        AgentRuntimeEngine primary = engine(target);
        if (target == RuntimeKind.AGENTSCOPE) {
            // Return local active registration metadata even if AgentScope upstream is offline.
            ObjectNode root = JSON.createObjectNode();
            ObjectNode agent = root.putObject("agent");
            agent.put("id", spec.id());
            agent.put("tenant", tenant);
            agent.put("namespace", namespace);
            agent.put("agentKey", spec.agentKey());
            agent.put("displayName", spec.displayName());
            agent.put("status", "active");
            agent.put("runtime", target.id());
            agent.put("engine", target.engineId());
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
        return primary.registerAgent(tenant, namespace, spec);
    }

    private boolean officialWorkspace(String tenant, String namespace, RuntimeAgentSpec spec) {
        var workspace = workspaces.get(new WorkspaceKey(tenant, namespace, spec.workspaceId()));
        return workspace != null && workspace.official;
    }

    public RuntimeAgentSpec findAgentSpec(String tenant, String namespace, String agentId) {
        String key = agentScopeKey(tenant, namespace, agentId);
        if (!scopedSessions()) return registeredAgents.get(key);
        var binding = frozen.get(key);
        return binding == null ? null : binding.spec();
    }

    RuntimeKind registeredRuntime(String tenant, String namespace, String agentId, String owner) {
        if (!scopedSessions()) return resolveRuntimeForAgent(agentId, null);
        var binding = frozen.get(agentScopeKey(tenant, namespace, agentId));
        return binding != null && binding.owner().equals(owner) ? binding.runtime() : null;
    }

    String registrationRef(String tenant, String namespace, String agentId, String owner) {
        var binding = frozen.get(agentScopeKey(tenant, namespace, agentId));
        return binding != null && binding.owner().equals(owner) ? binding.ref() : null;
    }

    public RuntimeChatSession createChat(
            String tenant,
            String namespace,
            String agentId,
            String title,
            String explicitRuntime)
            throws Exception {
        return createChat(tenant, namespace, agentId, title, explicitRuntime, null);
    }

    RuntimeChatSession createChat(String tenant, String namespace, String agentId,
            String title, String explicitRuntime, String owner) throws Exception {
        return createChat(tenant, namespace, agentId, title, explicitRuntime, owner, null);
    }

    static final class DuplicateChat extends IllegalStateException {}

    RuntimeChatSession createChat(String tenant, String namespace, String agentId,
            String title, String explicitRuntime, String owner, JsonNode registration) throws Exception {
        RuntimeKind chosen = resolveRuntimeForAgent(agentId, explicitRuntime);
        RuntimeAgentSpec spec;
        if (registration != null) {
            spec = sharedSpec(tenant, namespace, agentId, owner, chosen, registration);
        } else {
            spec = findAgentSpec(tenant, namespace, agentId);
            if (spec == null) throw new IllegalArgumentException("Agent not registered: " + agentId);
            if (scopedSessions() && registeredRuntime(tenant, namespace, agentId, owner) != chosen)
                throw new IllegalArgumentException("Invalid binding");
        }
        if (chosen != RuntimeKind.AGENTSCOPE && officialWorkspace(tenant, namespace, spec))
            throw new IllegalArgumentException("Workspace requires AgentScope");
        // Only authenticated, shared registrations may supply a creation key. Keep exec_ random.
        String chatId = null;
        if (registration != null && registration.has("creationKey")) {
            String key = registration.path("creationKey").textValue();
            if (!"execution".equals(sessionMode()) || key == null || !key.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid creation key");
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    ("experience-chat/v1/" + owner + "/" + key).getBytes(StandardCharsets.UTF_8));
            chatId = "chat_" + HexFormat.of().formatHex(digest, 0, 16);
            if (sessionsByChatId.containsKey(chatId)) throw new DuplicateChat();
        }
        AgentRuntimeEngine engine = engine(chosen);
        RuntimeChatSession session = engine instanceof IsolatedRuntimeEngine sandbox
                ? sandbox.open(tenant, namespace, spec, title, explicitRuntime, owner, chatId)
                : engine.createChat(tenant, namespace, spec, title);
        if (persistence != null) {
            try {
                ((IsolatedRuntimeEngine) engine).prepareNewChat(session);
                persistence.journal.create(new RuntimeJournal.Binding(session, owner, spec));
            } catch (RuntimeException failed) {
                ((IsolatedRuntimeEngine) engine).destroy(session, owner);
                // uk_runtime_chat also fences different gateway processes and restarts.
                if (chatId != null && persistence.journal.find(chatId, owner) != null)
                    throw new DuplicateChat();
                throw failed;
            }
        } else if (chatId != null && sessionsByChatId.putIfAbsent(chatId, session) != null) {
            ((IsolatedRuntimeEngine) engine).destroy(session, owner);
            throw new DuplicateChat();
        }
        return remember(session);
    }

    // A reference authorizes a new private session only. Never install the publisher's
    // registration or workspace in the consumer's namespace, or persist the reference.
    private RuntimeAgentSpec sharedSpec(String tenant, String namespace, String agentId,
            String owner, RuntimeKind runtime, JsonNode registration) {
        String source = registration.path("registrationNamespace").textValue();
        String ref = registration.path("registrationRef").textValue();
        if (!scopedSessions() || !registrationEpoch.equals(registration.path("registrationEpoch").textValue())
                || source == null || !source.matches("[A-Za-z0-9_-]{1,128}")
                || ref == null || ref.length() != 36 || !agentId.matches("[A-Za-z0-9_-]{1,128}")
                || owner == null || !owner.matches("[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Invalid binding");
        var binding = frozen.get(agentScopeKey(tenant, source, agentId));
        if (binding == null || binding.runtime() != runtime || binding.ref() == null
                || !MessageDigest.isEqual(binding.ref().getBytes(StandardCharsets.UTF_8), ref.getBytes(StandardCharsets.UTF_8))
                || binding.owner().equals(owner)
                || !binding.owner().startsWith(owner.substring(0, owner.lastIndexOf('/') + 1)))
            throw new IllegalArgumentException("Invalid binding");
        var spec = binding.spec();
        return new RuntimeAgentSpec(spec.id(), spec.tenant(), namespace, spec.agentKey(), spec.displayName(),
                spec.modelId(), spec.systemPrompt(), spec.maxIters(), spec.workspaceId(),
                spec.skills(), spec.mcpServers(), spec.definitionFiles(), spec.rawDefinition());
    }

    // The platform chooses the current saved or published revision. Never mutate a registered spec.
    RuntimeChatSession rebind(String chatId, String owner, String previousAgentId, String agentId) throws Exception {
        if (!durable() || owner == null || previousAgentId == null || agentId == null)
            throw new IllegalArgumentException();
        var chat = resolve(chatId, owner, true);
        if (chat == null) throw new IllegalArgumentException();
        var source = (IsolatedRuntimeEngine) engine(chat.runtimeKind());
        var target = frozen.get(agentScopeKey(chat.tenant(), chat.namespace(), agentId));
        if (!source.owns(chat, owner) || target == null || !target.owner().equals(owner)
                || TeamBinding.from(target.spec()) == null)
            throw new IllegalArgumentException();
        var next = (IsolatedRuntimeEngine) engine(target.runtime());
        synchronized (chat) {
            var binding = persistence.journal.rebind(chat.sessionId(), owner, previousAgentId,
                    target.spec(), target.runtime(), next.engineId());
            if (!chat.equals(binding.chat())) {
                if (source.owns(chat, owner)) source.destroy(chat, owner);
                forgetSession(chat);
                next.attach(binding);
            }
            return remember(binding.chat());
        }
    }

    // Refresh only on an authenticated version mismatch, never on every turn.
    RuntimeChatSession refresh(RuntimeChatSession cached, String owner) throws Exception {
        if (!durable()) return cached;
        synchronized (cached) {
            var current = persistence.journal.find(cached.sessionId(), owner);
            if (current == null || !current.chat().chatId().equals(cached.chatId())) throw new IllegalArgumentException();
            if (current.chat().equals(cached)) return cached;
            var source = (IsolatedRuntimeEngine) engine(cached.runtimeKind());
            if (source.owns(cached, owner)) source.destroy(cached, owner);
            forgetSession(cached);
            ((IsolatedRuntimeEngine) engine(current.chat().runtimeKind())).attach(current);
            return remember(current.chat());
        }
    }

    private RuntimeChatSession remember(RuntimeChatSession session) {
        sessionsByChatId.put(session.chatId(), session);
        sessionsBySessionId.put(session.sessionId(), session);
        sessionsByRuntimeSessionId.put(session.runtimeSessionId(), session);
        return session;
    }

    // Reload only the authenticated actor's frozen binding, never the latest agent revision.
    RuntimeChatSession resolve(String id, String owner, boolean byChat) throws Exception {
        RuntimeChatSession cached = byChat ? sessionByChatId(id) : sessionBySessionId(id);
        if (persistence == null) return cached;
        if (cached != null) {
            var local = (IsolatedRuntimeEngine) engine(cached.runtimeKind());
            if (local.owns(cached, owner)) return cached;
            // An idle eviction can detach the engine before removing the routing indexes.
            // Recheck ownership through the journal, never through the requested ID alone.
        }
        if (owner == null || !id.matches(byChat ? "chat_[a-f0-9]{32}" : "exec_[a-f0-9]{32}")) return null;
        var binding = persistence.journal.find(id, owner);
        if (binding == null) return null;
        var chat = binding.chat();
        if (!(byChat ? chat.chatId() : chat.sessionId()).equals(id)
                || !chat.runtimeSessionId().equals(chat.sessionId())) return null;
        requireEnabled(chat.runtimeKind());
        var scoped = (IsolatedRuntimeEngine) engine(chat.runtimeKind());
        scoped.attach(binding);
        return remember(chat);
    }

    RuntimeChatSession resolveRuntime(String id, String owner) throws Exception {
        return persistence == null ? sessionByRuntimeSessionId(id) : resolve(id, owner, false);
    }

    RuntimeAgentSpec sessionSpec(RuntimeChatSession chat) {
        return !scopedSessions() ? findAgentSpec(chat.tenant(), chat.namespace(), chat.agentId())
                : ((IsolatedRuntimeEngine) engine(chat.runtimeKind())).sessionSpec(chat);
    }

    boolean durable() { return persistence != null; }

    RuntimeJournal historyStore() {
        if (!durable()) throw new IllegalStateException("DURABLE_HISTORY_DISABLED");
        return persistence.journal;
    }
    boolean notificationsReady() { return persistence != null && persistence.notificationsReady(); }

    public RuntimeChatSession sessionByChatId(String chatId) {
        return sessionsByChatId.get(chatId);
    }

    public RuntimeChatSession sessionBySessionId(String sessionId) {
        return sessionsBySessionId.get(sessionId);
    }

    public RuntimeChatSession sessionByRuntimeSessionId(String runtimeSessionId) {
        return sessionsByRuntimeSessionId.get(runtimeSessionId);
    }

    void closeSession(RuntimeChatSession session, String owner) {
        var sandbox = (IsolatedRuntimeEngine) engine(session.runtimeKind());
        if (persistence != null) persistence.journal.closeSession(session.sessionId(), owner);
        sandbox.destroy(session, owner);
        forgetSession(session);
    }

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(RuntimeRegistry.class);

    void expireIdle(long now) {
        for (RuntimeChatSession session : sessionsBySessionId.values()) {
            try {
                if (engine(session.runtimeKind()) instanceof IsolatedRuntimeEngine scoped && scoped.expire(session, now))
                    forgetSession(session);
            } catch (IsolatedRuntimeEngine.Unavailable failed) {
                LOG.warn("SESSION_CLEANUP_UNCONFIRMED");
            }
        }
    }

    private void forgetSession(RuntimeChatSession session) {
        sessionsByChatId.remove(session.chatId(), session);
        sessionsBySessionId.remove(session.sessionId(), session);
        sessionsByRuntimeSessionId.remove(session.runtimeSessionId(), session);
        if (eventStore instanceof InMemoryEventStore ephemeral) ephemeral.forget(session.sessionId());
    }

    private void requireEnabled(RuntimeKind kind) {
        if (!enabledRuntimes.contains(kind)) {
            throw new IllegalArgumentException("Runtime is disabled at startup: " + kind.id());
        }
    }

    private static String agentScopeKey(String tenant, String namespace, String agentId) {
        return tenant + "/" + namespace + "/" + agentId;
    }

    @Override
    public void close() {
        if (reaper != null) reaper.shutdownNow();
        for (AgentRuntimeEngine engine : engines.values()) {
            try {
                engine.close();
            } catch (Exception cleanup) {
                org.slf4j.LoggerFactory.getLogger(RuntimeRegistry.class)
                        .warn("runtime_shutdown_incomplete engine={}", engine.kind());
            }
        }
        if (mcp != null) mcp.close();
        if (persistence != null) persistence.close();
    }
}
