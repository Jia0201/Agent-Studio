package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.adk.GoogleAdkRuntimeEngine;
import io.agentstudio.agent.runtime.spi.*;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Run;
import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Session;
import io.agentstudio.sandbox.worker.SessionConversation;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** One authenticated actor per session and one fixed revision per turn. Both modes share the same permission checks. */
final class IsolatedRuntimeEngine implements AgentRuntimeEngine {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(IsolatedRuntimeEngine.class);

    // FutureTask runs at most once per JVM. The request path never waits on it, even on failure.
    static final FutureTask<Boolean> ADK_WARMUP = new FutureTask<>(() -> {
        try {
            GoogleAdkRuntimeEngine.prewarm();
            return true;
        } catch (RuntimeException | LinkageError failure) {
            LOG.warn("ADK warmup skipped ({})", failure.getClass().getSimpleName());
            return false;
        }
    });

    static final class Unavailable extends IllegalStateException {
        Unavailable(String code) { super(code); }
    }

    private final RuntimeKind kind;
    private final SessionNode node;
    // Bound idle SDKs independently of the durable session count. Active turns never wait for a slot.
    private final Semaphore warmSlots;
    private final NativeTurnExecutor turns;
    private final PiNativeWorker pi;
    private final boolean requirePiSdk;
    private final SessionPermissions permissions;
    // Runners are session-bound. The journal owns committed history and turn ordering.
    private final Map<String,Session> sessions = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor previewTimer;
    private final ExecutorService preparation;
    private final ExecutorService pool;

    private static ThreadFactory daemonThreads(String name) {
        return task -> {
            var thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    IsolatedRuntimeEngine(RuntimeKind kind, SessionNode node, SessionPermissions permissions) {
        this(kind, node, permissions, null, false);
    }

    IsolatedRuntimeEngine(RuntimeKind kind, SessionNode node, SessionPermissions permissions,
            PiNativeWorker nativePi, boolean useSdk) {
        var limits = node.limits;
        warmSlots = new Semaphore(limits.warmSlots());
        previewTimer = new ScheduledThreadPoolExecutor(limits.previewThreads(), daemonThreads("studio-reply-preview"));
        previewTimer.setRemoveOnCancelPolicy(true);
        pool = new ThreadPoolExecutor(0, limits.turnThreads(), limits.workerIdleSeconds(), TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemonThreads("studio-sandbox-turn"));
        preparation = new ThreadPoolExecutor(0, limits.prepareThreads(), limits.workerIdleSeconds(), TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemonThreads("studio-sdk-preparation"));
        this.pi = kind == RuntimeKind.PI && node.executionOnly() ? nativePi : null;
        this.requirePiSdk = kind == RuntimeKind.PI && node.executionOnly() && useSdk;
        this.kind = kind;
        this.node = node;
        this.permissions = permissions;
        this.turns = new NativeTurnExecutor(kind, node, permissions, pi, requirePiSdk, previewTimer, this::metadata);
        if (kind == RuntimeKind.GOOGLE_ADK && node.executionOnly() && !ADK_WARMUP.isDone()) {
            preparation.execute(ADK_WARMUP);
        }
        if (this.pi != null) this.pi.prewarm();
    }

    @Override public RuntimeKind kind() { return kind; }
    String sessionMode() { return node.executionOnly() ? "execution" : "required"; }
    int sessionScanSeconds() { return node.limits.sessionScanSeconds(); }
    String isolation() { return node.executionOnly() ? "execution" : "session"; }
    boolean pythonEnabled() { return node.scriptsEnabled(); }
    String engineId() { return requirePiSdk ? RuntimeKind.NATIVE_PI : kind.engineId(); }
    @Override public boolean isAvailable() {
        return requirePiSdk ? pi != null && pi.isReady() : node.ready();
    }
    @Override public String availabilityDetail() { return node.executionOnly() ? "In-process agent, sandboxed scripts" : "Isolated session worker"; }

    @Override public JsonNode registerAgent(String tenant, String namespace, RuntimeAgentSpec spec) {
        var team = permissions.validate(spec);
        if (kind == RuntimeKind.GOOGLE_ADK && TaskAcceptance.read(spec, team).requiresPlan())
            throw new Unavailable("PLAN_RECEIPT_UNAVAILABLE");
        if (kind == RuntimeKind.PI && pi == null && team != null
                && (!team.members().isEmpty() || "plan".equals(team.mode()))) throw new Unavailable("PI_SDK_UNAVAILABLE");
        ObjectNode result = JSON.createObjectNode();
        result.putObject("agent").put("id", spec.id()).put("tenant", tenant).put("namespace", namespace)
                .put("agentKey", spec.agentKey()).put("displayName", spec.displayName())
                .put("status", "active").put("runtime", kind.id()).put("engine", engineId());
        result.set("definition", receipt(spec));
        return result;
    }

    // The platform compares this receipt against the frozen definition. Do not echo MCP credentials.
    static ObjectNode receipt(RuntimeAgentSpec spec) {
        ObjectNode definition = spec.rawDefinition() != null && spec.rawDefinition().isObject()
                ? (ObjectNode) spec.rawDefinition().deepCopy() : JSON.createObjectNode();
        definition.remove(SessionPermissions.MODEL_PINS);
        for (var server : definition.path("mcpServers")) {
            if (server instanceof ObjectNode object) object.remove("headers");
        }
        if (definition.path("definitionFiles") instanceof ObjectNode files)
            files.remove(List.of("studio/fixed-team.json", "studio/model-roles.json"));
        return definition.put("version", 1);
    }

    @Override public JsonNode getAgent(String tenant, String namespace, String id) {
        throw new UnsupportedOperationException("Use the scoped gateway registry");
    }

    @Override public RuntimeChatSession createChat(String tenant, String namespace,
            RuntimeAgentSpec spec, String title) {
        throw new Unavailable("SESSION_OWNER_REQUIRED");
    }

    RuntimeChatSession open(String tenant, String namespace, RuntimeAgentSpec spec,
            String title, String runtime, String owner) throws Exception {
        return open(tenant, namespace, spec, title, runtime, owner, null);
    }

    RuntimeChatSession open(String tenant, String namespace, RuntimeAgentSpec spec,
            String title, String runtime, String owner, String chatId) throws Exception {
        if (owner == null || !kind.id().equals(runtime) || !tenant.equals(spec.tenant())
                || !namespace.equals(spec.namespace())) throw new Unavailable("SESSION_SCOPE_INVALID");
        var team = permissions.validate(spec);
        if (requirePiSdk && (pi == null || !pi.awaitAvailable())) throw new Unavailable("PI_SDK_UNAVAILABLE");
        if (!node.ready()) throw new Unavailable("SANDBOX_UNAVAILABLE");
        String id = (node.executionOnly() ? "exec_" : "sbx_") + uuid();
        var chat = new RuntimeChatSession(chatId == null ? "chat_" + uuid() : chatId, id, id, spec.id(),
                tenant, namespace, title, kind, Instant.now(), engineId());
        sessions.put(id, new Session(owner, spec, chat, team));
        return chat;
    }

    // Build the real chat's SDK while its binding is being persisted. Do not discover
    // remote tools, manufacture a chat, or start a model call as part of preparation.
    void prepareNewChat(RuntimeChatSession chat) {
        var state = sessions.get(chat.sessionId());
        if (state == null || !node.executionOnly() || kind != RuntimeKind.AGENTSCOPE
                || !state.spec.mcpServers().isEmpty() || !warmSlots.tryAcquire()) return;
        state.reserved = true;
        try {
            state.prepareAgentScope(permissions, preparation);
        } catch (RejectedExecutionException full) {
            // Optional warmup never competes with a turn or queues behind another initializer.
            state.releaseSlot(warmSlots);
            LOG.debug("RUNTIME_PREPARATION_CAPACITY");
        }
    }

    void attach(RuntimeJournal.Binding binding) throws Exception {
        RuntimeChatSession chat = binding.chat();
        if (!node.executionOnly() || chat.runtimeKind() != kind) throw new IllegalArgumentException();
        if (!chat.engineId().equals(engineId()) || (requirePiSdk && pi == null))
            throw new Unavailable("RUNTIME_ENGINE_VERSION_MISMATCH");
        var candidate = new Session(binding.owner(), binding.spec(), chat, permissions.validate(binding.spec()));
        var existing = sessions.putIfAbsent(chat.sessionId(), candidate);
        if (existing != null && (!existing.chat.equals(chat) || !existing.owner.equals(binding.owner())
                || !existing.spec.equals(binding.spec()))) throw new Unavailable("SESSION_BINDING_CHANGED");
    }

    RuntimeAgentSpec sessionSpec(RuntimeChatSession chat) {
        var state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat)) throw new Unavailable("SESSION_BINDING_MISSING");
        return state.spec;
    }

    boolean owns(RuntimeChatSession chat, String owner) {
        var state = sessions.get(chat.sessionId());
        return state != null && state.chat.equals(chat) && state.owner.equals(owner);
    }

    @Override public JsonNode submitTurn(RuntimeChatSession chat, RuntimeAgentSpec spec,
            String message, RuntimeEventSink sink) {
        return submitTurn(chat, spec, message, sink, null);
    }

    JsonNode submitTurn(RuntimeChatSession chat, RuntimeAgentSpec spec, String message,
            RuntimeEventSink sink, JsonNode fileContext) {
        return submitTurn(chat, spec, message, sink, fileContext, null);
    }

    JsonNode submitTurn(RuntimeChatSession chat, RuntimeAgentSpec spec, String message,
            RuntimeEventSink sink, JsonNode fileContext, JsonNode scriptContext) {
        return submitTurn(chat, spec, message, sink, fileContext, scriptContext, null);
    }

    JsonNode submitTurn(RuntimeChatSession chat, RuntimeAgentSpec spec, String message,
            RuntimeEventSink sink, JsonNode fileContext, JsonNode scriptContext, String applicationVersionId) {
        return submitTurn(chat, spec, message, sink, fileContext, scriptContext, applicationVersionId, TurnEvents.Policy.METADATA);
    }

    JsonNode submitTurn(RuntimeChatSession chat, RuntimeAgentSpec spec, String message,
            RuntimeEventSink sink, JsonNode fileContext, JsonNode scriptContext, String applicationVersionId,
            TurnEvents.Policy policy) {
        return submitTurn(chat, spec, message, sink, fileContext, scriptContext, applicationVersionId,
                policy, System.nanoTime(), null);
    }

    JsonNode submitTurn(RuntimeChatSession chat, RuntimeAgentSpec spec, String message,
            RuntimeEventSink sink, JsonNode fileContext, JsonNode scriptContext, String applicationVersionId,
            TurnEvents.Policy policy, long receivedAt, String builderContext) {
        if (message.isBlank() || message.length() > 131072) throw new IllegalArgumentException();
        Session state = forSubmission(chat, spec);
        if (fileContext != null && !node.filesEnabled()) throw new Unavailable("SESSION_FILES_DISABLED");
        Run run = new Run(new TurnFiles(state.owner, chat.sessionId(), fileContext),
                TurnPython.parse(scriptContext, spec, state.owner, node, fileContext),
                chat.sessionId(), sink, policy, receivedAt, builderContext, node.loopPolicy);
        synchronized (state) {
            if (state.closed || sessions.get(chat.sessionId()) != state) throw new Unavailable("SANDBOX_SESSION_CLOSED");
            if (state.active != null) throw new Unavailable("SANDBOX_SESSION_BUSY");
            // The journal fences attempts across processes, including after eviction.
            if (!(sink instanceof GatewayPersistence) && !state.admittedIds.add(run.id))
                throw new IllegalArgumentException();
            state.active = run;
            try {
                pool.execute(() -> execute(state, run, message, sink, applicationVersionId));
            } catch (RejectedExecutionException full) {
                state.active = null;
                state.admittedIds.remove(run.id);
                throw new Unavailable("SANDBOX_AT_CAPACITY");
            }
        }
        RuntimeEvent input;
        try {
            input = run.admitted.get(node.limits.admissionTimeoutMs(), TimeUnit.MILLISECONDS);
        } catch (Exception unknown) {
            if (unknown instanceof ExecutionException && unknown.getCause() instanceof IllegalStateException failed
                    && List.of("RUNTIME_SESSION_BUSY", "RUNTIME_SESSION_CLOSED", "RUNTIME_RUN_DUPLICATE",
                            "RUNTIME_BINDING_MISMATCH")
                            .contains(String.valueOf(failed.getMessage()))) throw new Unavailable(failed.getMessage());
            if (unknown instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new Unavailable("SANDBOX_ADMISSION_UNKNOWN");
        }
        return metadata().put("accepted", true).put("chatId", chat.chatId())
                .put("inputEventSeq", Long.toString(input.seq())).put("inputEventId", input.id())
                .put("sessionId", chat.sessionId()).put("runtimeSessionId", chat.runtimeSessionId())
                .put("runId", run.id);
    }

    private ObjectNode metadata() {
        return JSON.createObjectNode().put("runtime", kind.id()).put("engine", engineId())
                .put("isolation", isolation());
    }

    // A blocked SDK can outlive its cancelled turn and the database reaper. Never reuse
    // its mutable SDK or clear the active flag on a worker which has not actually returned.
    private Session forSubmission(RuntimeChatSession chat, RuntimeAgentSpec spec) {
        var state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat) || !state.spec.equals(spec)) throw new IllegalArgumentException();
        synchronized (state) {
            if (state.closed || !reclaimed(state)) return state;
            Session next;
            try { next = new Session(state.owner, spec, chat, state.team); }
            catch (Exception failed) {
                LOG.warn("RUNTIME_SESSION_REBUILD_FAILED");
                throw new Unavailable("SANDBOX_UNAVAILABLE");
            }
            if (!sessions.replace(chat.sessionId(), state, next)) throw new Unavailable("SANDBOX_SESSION_BUSY");
            detach(state);
            return next;
        }
    }

    private boolean reclaimed(Session state) {
        var active = state.active;
        if (active == null || active.journal == null
                || !active.admitted.isDone() || active.admitted.isCompletedExceptionally()) return false;
        active.cancelIfExpired();
        if (!active.cancelled.get()) return false;
        try {
            return !active.journal.unresolved(state.chat.sessionId(), state.owner, active.id);
        } catch (RuntimeException unavailable) {
            LOG.warn("RUNTIME_RECOVERY_UNCONFIRMED");
            return false;
        }
    }

    private void detach(Session state) {
        state.closed = true;
        state.releaseSlot(warmSlots);
        LOG.warn("RUNTIME_INTERRUPTED_WORKER_DETACHED");
    }

    private void execute(Session state, Run run, String message, RuntimeEventSink sink, String applicationVersionId) {
        run.worker = Thread.currentThread();
        // A source identifies a child agent in the platform's event projection.
        String source = null;
        String id = state.chat.sessionId();
        String reply = uuid();
        ObjectNode terminal = metadata().put("run_id", run.id);
        GatewayPersistence durable = sink instanceof GatewayPersistence p ? p : null;
        byte[] restored = null, checkpoint = null;
        JsonNode answerEvent = null;
        var correlation = metadata().put("run_id", run.id).put("turn_id", run.id);
        var inputPayload = run.files.input(correlation.deepCopy().put("text", message));
        // The admission event alone records the version. Never add it to a message or model input.
        if (applicationVersionId != null) correlation.put("application_version_id", applicationVersionId);
        run.acceptance = TaskAcceptance.read(state.spec, state.team);
        ScheduledFuture<?> timeout = null, heartbeat = null;
        long budgetMs = node.limits.turnTimeoutMs();
        if (state.team != null) budgetMs = Math.min(budgetMs, state.team.timeoutMs());
        if (durable != null) {
            try {
                // open/attach already validated this immutable spec, including all team members.
                // Cache the schema only within this actor's immutable session. Every invocation
                // still uses its current grants and the MCP server authorizes each tools/call.
                if (state.catalog != null && !state.spec.mcpServers().isEmpty()
                        && System.nanoTime() - state.catalogAt >= TimeUnit.SECONDS.toNanos(node.limits.catalogTtlSeconds())) {
                    state.catalog = null;
                }
                // The transaction is authoritative even for a warm SDK instance.
                var admission = durable.admit(id, state.owner, run.id, inputPayload, correlation, 0, state.spec.id());
                run.admittedAt = System.nanoTime();
                run.startBudget(run.admittedAt, budgetMs);
                run.compaction = admission.compaction();
                // Another gateway may have committed with different grants. Reuse only
                // metadata from the immediately preceding successful local turn.
                if (state.catalogSequence + 1 != admission.input().seq()) {
                    state.catalog = null;
                    state.discardPreparation();
                }
                restored = admission.checkpoint();
                run.admitted.complete(admission.input());
            } catch (RuntimeException rejected) {
                synchronized (state) {
                    state.active = null;
                    run.worker = null;
                    // Another gateway rebound the chat. Never replay the rejected request.
                    // A later resolve must re-read the actor's current binding and grants.
                    if ("RUNTIME_BINDING_MISMATCH".equals(rejected.getMessage())) {
                        state.closed = true;
                        sessions.remove(id, state);
                        try { release(state); }
                        catch (Exception cleanup) { LOG.warn("RUNTIME_TURN_CLEANUP_FAILED"); }
                    }
                    run.admitted.completeExceptionally(rejected);
                }
                return;
            }
        }
        try {
            if (durable == null) run.startBudget(System.nanoTime(), budgetMs);
            if (state.team != null) {
                if (!state.team.members().isEmpty()) {
                    run.team = new TeamConversation(state);
                    restored = run.team.checkpoint.restore(restored, state.team.members().keySet());
                }
            }
            if (durable != null) {
                heartbeat = durable.heartbeat(id, run.id, run::renewable, () -> {
                    synchronized (state) {
                        if (state.active == run && !run.finished && !run.cancelled.get()) {
                            run.fail("RUNTIME_RUN_INTERRUPTED");
                            run.cancel();
                        }
                    }
                });
                synchronized (state) {
                    run.heartbeat = heartbeat;
                    if (!run.renewable()) heartbeat.cancel(false);
                }
            }
            timeout = previewTimer.schedule(() -> {
                synchronized (state) {
                    if (state.active == run) run.cancelIfExpired();
                }
            }, Math.max(0, run.deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (durable == null) {
                var input = sink.emit(id, "user.message", run.id, null, source, inputPayload);
                sink.emit(id, "session.run_started", run.id, null, source, correlation);
                run.admitted.complete(input);
            } else {
                if (pi == null) {
                    if (requirePiSdk) throw new Unavailable("PI_SDK_UNAVAILABLE");
                    // A different writer, policy change or refreshed tool catalogue invalidates
                    // this session's SDK. Never carry another turn's callback or grants forward.
                    boolean prepared = state.awaitPreparation(run, node.limits.prepareTimeoutMs());
                    boolean sameHistory = restored == null ? prepared && state.catalogSequence == 0
                            : state.committedDigest != null && MessageDigest.isEqual(state.committedDigest,
                                    MessageDigest.getInstance("SHA-256").digest(restored));
                    if (state.conversation != null && (state.catalog == null || !sameHistory
                            || state.compactionEnabled != run.compaction.enabled())) release(state);
                    if (state.conversation == null) {
                        state.conversation = state.newConversation();
                        if (restored != null) state.conversation.restore(restored);
                        state.compactionEnabled = run.compaction.enabled();
                    } else {
                        if (restored != null) state.conversation.resumeCommitted(restored);
                        state.initialized = true;
                        run.reused = true;
                    }
                }
            }
            var request = JSON.createObjectNode().put("op","turn").put("id",run.id.replace("-", ""))
                    .put("runtime",kind.id()).put("text",run.files.workerMessage(message, run.python));
            if (!state.initialized)
                request.set("init", state.initialization(permissions, pi != null, durable != null,
                        run.compaction.enabled(), state.spec.definitionFiles(), run.transport));
            var dialogue = turns.execute(state, run, reply, sink, request, restored);
            String answer = dialogue.answer();
            run.acceptance.check(terminal);
            if (durable != null) {
                checkpoint = pi == null ? state.conversation.checkpoint() : dialogue.piState();
                if (pi == null) {
                    state.conversation.clearTurnState();
                    state.committedDigest = MessageDigest.getInstance("SHA-256").digest(checkpoint);
                }
                if (run.team != null) checkpoint = run.team.checkpoint.encode(checkpoint);
            }
            answerEvent = run.files.output(metadata().put("run_id", run.id).put("reply_id", reply)
                    .put("text", answer).put("content", answer));
        } catch (Exception | LinkageError rejected) {
            run.admitted.completeExceptionally(rejected);
            if (rejected instanceof LoopGuard.Halt halt) run.fail(halt.getMessage());
            if (rejected instanceof SessionConversation.ContextLimitException) run.contextLimit = true;
        } finally {
            if (timeout != null) timeout.cancel(false);
            if (heartbeat != null) heartbeat.cancel(false);
            run.memberCalls.forEach(SessionCall::cancel);
            if (run.team != null) run.team.checkpoint.clear();
            run.transport.clearAttachments();
            if (restored != null) Arrays.fill(restored, (byte) 0);
            synchronized (state) {
                // The SDK's last callback predates checkpoint encoding and may race a delayed
                // timer. Claim success only now, with cancellation and renewal loss serialized.
                String status = run.finish(answerEvent != null, terminal);
                Thread.interrupted();
                boolean success = "succeeded".equals(status);
                if (success) {
                    state.initialized = true;
                    terminal.put("output", answerEvent.path("text").asText());
                } else if (durable == null) {
                    state.closed = true;
                    try { release(state); }
                    catch (Exception cleanup) {
                        LOG.warn("RUNTIME_TURN_CLEANUP_FAILED");
                        terminal.put("code", "SANDBOX_CLEANUP_UNCONFIRMED");
                        status = "failed";
                    }
                }
                String event = status.equals("succeeded") ? "finished" : status;
                state.idleSince = System.nanoTime();
                state.active = null;
                var outcome = metadata().put("run_id", run.id);
                String outcomeType = "session.status_idle";
                if ("failed".equals(status)) {
                    String code = terminal.path("code").asText("SANDBOX_EXECUTION_FAILED");
                    outcomeType = "session.error";
                    outcome.putObject("error").put("code", code).put("message", switch (code) {
                        case "RUNTIME_CONTEXT_LIMIT" -> "会话已超出上下文限制，已保留历史记录。请新建会话。";
                        case "TEAM_EXECUTION_TIMEOUT" -> "本轮已超时，未自动重试。";
                        default -> LoopGuard.failureMessage(code);
                    });
                } else if ("cancelled".equals(status)) {
                    outcomeType = "session.interrupted";
                    outcome.put("status", "interrupted");
                }
                terminal.put("status",status);
                if (!"succeeded".equals(status)) run.acceptance.failed(terminal, status);
                try {
                    if (durable == null) {
                        if (success) sink.emit(id, "agent.message", run.id, reply, source, answerEvent);
                        sink.emit(id, outcomeType, run.id, null, source, outcome);
                        sink.emit(id, "session.run_" + event, run.id, null, source, terminal);
                    } else if (!state.closed) {
                        state.catalogSequence = durable.complete(id, run.id, reply, success ? answerEvent : null, outcomeType, outcome,
                                "session.run_" + event, terminal, success ? checkpoint : null);
                    }
                } catch (RuntimeException unconfirmed) {
                    // A DB timeout may have committed. Never issue another terminal write or replay.
                    state.catalog = null;
                    LOG.warn("RUNTIME_TERMINAL_UNCONFIRMED");
                } finally {
                    if (durable != null && pi == null && state.catalog != null && success
                            && !state.reserved) state.reserved = warmSlots.tryAcquire();
                    if (durable != null && (!state.reserved || state.catalog == null || !success)) {
                        if (!success) state.catalog = null;
                        try { release(state); }
                        catch (Exception cleanup) { LOG.warn("RUNTIME_TURN_CLEANUP_FAILED"); }
                    }
                    if (checkpoint != null) Arrays.fill(checkpoint, (byte) 0);
                    run.worker = null;
                }
            }
        }
    }

    JsonNode decide(RuntimeChatSession chat, String owner, JsonNode payload, RuntimeEventSink sink) {
        return withCurrentPython(chat, owner, python -> python.decide(chat.sessionId(), payload, sink));
    }

    JsonNode previewPython(RuntimeChatSession chat, String owner, String runId, String approvalId) {
        return withCurrentPython(chat, owner, python -> python.preview(chat.sessionId(), runId, approvalId));
    }

    private JsonNode withCurrentPython(RuntimeChatSession chat, String owner,
            java.util.function.Function<TurnPython, JsonNode> action) {
        Session state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat) || !state.owner.equals(owner))
            throw new TurnPython.Stale();
        synchronized (state) {
            var run = state.active;
            if (state.closed || run == null || run.finished || run.cancelled.get() || run.python == null)
                throw new TurnPython.Stale();
            return action.apply(run.python);
        }
    }

    @Override public JsonNode interrupt(RuntimeChatSession chat, String runId, RuntimeEventSink sink) {
        Session state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat)) throw new IllegalArgumentException();
        synchronized (state) {
            var active = state.active;
            boolean found = active != null && !active.finished && active.id.equals(runId) && !state.closed;
            if (found) {
                active.cancel();
            } else if (sink instanceof GatewayPersistence store
                    && store.journal.unresolved(chat.sessionId(), state.owner, runId)) {
                // The owner process may still be running. Never confirm a remote cancellation.
                throw new Unavailable("RUNTIME_CANCELLATION_UNCONFIRMED");
            }
            return metadata().put("accepted",found).put("active",found).put("runId",runId);
        }
    }

    @Override public JsonNode listEvents(RuntimeChatSession session, long after, int limit, RuntimeEventSink sink) {
        var out = JSON.createObjectNode();
        var events = out.putArray("events");
        for (var event : sink.list(session.sessionId(), after, limit))
            events.add(InMemoryEventStore.toControlPlaneJson(event));
        return out;
    }

    @Override public JsonNode listRuntimeEvents(RuntimeChatSession session, long after, RuntimeEventSink sink) {
        var events = sink.sessionTranscript(session.sessionId(), after);
        return InMemoryEventStore.toRuntimeEventArray(events);
    }

    private void release(Session state) throws Exception {
        state.release(node, warmSlots);
    }

    // Never expire an in-flight turn.
    boolean expire(RuntimeChatSession chat, long now) {
        Session state = sessions.get(chat.sessionId());
        if (!node.executionOnly() || state == null || !state.chat.equals(chat)) return false;
        synchronized (state) {
            // A user-initiated close may have removed this session while the reaper waited.
            if (sessions.get(chat.sessionId()) != state
                    || now - state.idleSince < TimeUnit.MINUTES.toNanos(node.limits.sessionIdleMinutes()))
                return false;
            if (state.active != null) {
                if (!reclaimed(state)) return false;
                detach(state);
                return sessions.remove(chat.sessionId(), state);
            }
            destroy(chat, state.owner);
            return true;
        }
    }

    void destroy(RuntimeChatSession chat, String owner) {
        Session state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat) || !state.owner.equals(owner))
            throw new IllegalArgumentException();
        synchronized (state) {
            if (state.active != null) {
                if (!reclaimed(state)) throw new Unavailable("SANDBOX_SESSION_BUSY");
                detach(state);
                sessions.remove(chat.sessionId(), state);
                return;
            }
            if (state.initialized || state.closed || state.conversation != null || state.preparing != null) {
                state.closed = true;
                try { release(state); }
                catch (Exception e) { throw new Unavailable("SANDBOX_CLEANUP_UNCONFIRMED"); }
            }
            state.closed = true;
            sessions.remove(chat.sessionId(), state);
        }
    }

    @Override public void close() {
        for (Session session : sessions.values()) {
            synchronized (session) {
                if (session.active != null) session.active.cancel();
            }
        }
        pool.shutdownNow();
        preparation.shutdownNow();
        if (pi != null) pi.close();
        previewTimer.shutdownNow();
        try { pool.awaitTermination(node.limits.shutdownSeconds(), TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        for (Session session : sessions.values()) {
            try { destroy(session.chat, session.owner); }
            catch (Unavailable e) { LOG.warn("{}", e.getMessage()); }
            catch (IllegalArgumentException ignored) { }
        }
        node.close();
    }
    private static String uuid() { return UUID.randomUUID().toString().replace("-", ""); }
}
