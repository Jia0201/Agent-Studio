package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.adk.GoogleAdkRuntimeEngine;
import io.agentstudio.agent.runtime.spi.*;
import io.agentstudio.agent.runtime.gateway.storage.RuntimeJournal;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.*;
import io.agentstudio.sandbox.worker.SessionConversation;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** One authenticated actor and one fixed revision per session. Both modes share the same permission checks. */
final class IsolatedRuntimeEngine implements AgentRuntimeEngine {
    // FutureTask runs at most once per JVM. The request path never waits on it, even on failure.
    static final FutureTask<Boolean> ADK_WARMUP = new FutureTask<>(() -> {
        try {
            GoogleAdkRuntimeEngine.prewarm();
            return true;
        } catch (RuntimeException | LinkageError failure) {
            System.err.println("ADK warmup skipped (" + failure.getClass().getSimpleName() + ")");
            return false;
        }
    });

    static final class Unavailable extends IllegalStateException {
        Unavailable(String code) { super(code); }
    }

    private static final class Run {
        final String id;
        final TurnFiles files;
        final TurnPython python;
        final CompletableFuture<RuntimeEvent> admitted = new CompletableFuture<>();

        Run(TurnFiles files, TurnPython python) {
            this.files = files;
            this.python = python;
            this.id = python == null ? files.runId() : python.runId();
        }
        final SessionCall transport = new SessionCall();
        final AtomicBoolean cancelled = transport.cancelled();
        boolean finished;
        volatile Thread worker;

        void cancel() {
            transport.cancel();
            if (python != null) python.cancel();
            Thread thread = worker;
            if (thread != null) thread.interrupt();
        }
    }

    private static final class Session {
        final String slot;
        final String owner;
        final RuntimeAgentSpec spec;
        final RuntimeChatSession chat;
        volatile boolean closed;
        boolean initialized;
        long idleSince = System.nanoTime();
        SessionConversation conversation;
        SessionPermissions.Catalog catalog;
        long catalogAt;
        long warmSequence;
        final Set<String> admittedIds = new HashSet<>();
        Run active;

        Session(String owner, RuntimeAgentSpec spec, RuntimeChatSession chat) throws Exception {
            this.owner = owner;
            this.spec = spec;
            this.chat = chat;
            String key = String.join("/", owner, chat.tenant(), chat.namespace(), spec.id(),
                    chat.sessionId(), chat.runtimeKind().id());
            slot = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        }
    }

    private final RuntimeKind kind;
    private final SessionNode node;
    private final PiNativeWorker pi;
    private final boolean requirePiSdk;
    private final SessionPermissions permissions;
    // Bound the number of ADK runners kept between turns. Other sessions restore from MySQL.
    private final Semaphore warmSlots = new Semaphore(32);
    private final Map<String,Session> sessions = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor previewTimer = new ScheduledThreadPoolExecutor(2, task -> {
        Thread t = new Thread(task, "studio-reply-preview");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService pool = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
                Thread t = new Thread(task, "studio-sandbox-turn");
                t.setDaemon(true);
                return t;
            });

    IsolatedRuntimeEngine(RuntimeKind kind, SessionNode node, SessionPermissions permissions) {
        this(kind, node, permissions, null, false);
    }

    IsolatedRuntimeEngine(RuntimeKind kind, SessionNode node, SessionPermissions permissions,
            PiNativeWorker nativePi, boolean useSdk) {
        previewTimer.setRemoveOnCancelPolicy(true);
        this.pi = kind == RuntimeKind.PI && node.executionOnly() ? nativePi : null;
        this.requirePiSdk = kind == RuntimeKind.PI && node.executionOnly() && useSdk;
        this.kind = kind;
        this.node = node;
        this.permissions = permissions;
        if (kind == RuntimeKind.GOOGLE_ADK && node.executionOnly() && !ADK_WARMUP.isDone()) {
            previewTimer.execute(ADK_WARMUP);
        }
        if (this.pi != null) this.pi.prewarm();
    }

    @Override public RuntimeKind kind() { return kind; }
    String sessionMode() { return node.executionOnly() ? "execution" : "required"; }
    String isolation() { return node.executionOnly() ? "execution" : "session"; }
    boolean pythonEnabled() { return node.scriptsEnabled(); }
    String engineId() { return requirePiSdk ? RuntimeKind.NATIVE_PI : kind.engineId(); }
    @Override public boolean isAvailable() { return (!requirePiSdk || pi != null) && node.ready(); }
    @Override public String availabilityDetail() { return node.executionOnly() ? "In-process agent, sandboxed scripts" : "Isolated session worker"; }

    @Override public JsonNode registerAgent(String tenant, String namespace, RuntimeAgentSpec spec) {
        permissions.validate(spec);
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
        for (var server : definition.path("mcpServers")) {
            if (server instanceof ObjectNode object) object.remove("headers");
        }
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
        if (owner == null || !kind.id().equals(runtime) || !tenant.equals(spec.tenant())
                || !namespace.equals(spec.namespace())) throw new Unavailable("SESSION_SCOPE_INVALID");
        permissions.validate(spec);
        if (!isAvailable()) throw new Unavailable("SANDBOX_UNAVAILABLE");
        String id = (node.executionOnly() ? "exec_" : "sbx_") + uuid();
        var chat = new RuntimeChatSession("chat_" + uuid(), id, id, spec.id(),
                tenant, namespace, title, kind, Instant.now(), engineId());
        sessions.put(id, new Session(owner, spec, chat));
        return chat;
    }

    void attach(RuntimeJournal.Binding binding) throws Exception {
        RuntimeChatSession chat = binding.chat();
        if (!node.executionOnly() || chat.runtimeKind() != kind) throw new IllegalArgumentException();
        if (!chat.engineId().equals(engineId()) || (requirePiSdk && pi == null))
            throw new Unavailable("RUNTIME_ENGINE_VERSION_MISMATCH");
        var candidate = new Session(binding.owner(), binding.spec(), chat);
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
        Session state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat) || !state.spec.equals(spec)
                || message.isBlank() || message.length() > 131072) throw new IllegalArgumentException();
        if (fileContext != null && !node.filesEnabled()) throw new Unavailable("SESSION_FILES_DISABLED");
        Run run = new Run(new TurnFiles(state.owner, chat.sessionId(), fileContext),
                TurnPython.parse(scriptContext, spec, state.owner, node, fileContext));
        synchronized (state) {
            if (state.closed) throw new Unavailable("SANDBOX_SESSION_CLOSED");
            if (state.active != null) throw new Unavailable("SANDBOX_SESSION_BUSY");
            // The journal fences attempts across processes, including after eviction.
            if (!(sink instanceof GatewayPersistence) && !state.admittedIds.add(run.id))
                throw new IllegalArgumentException();
            state.active = run;
            try {
                pool.execute(() -> execute(state, run, message, sink));
            } catch (RejectedExecutionException full) {
                state.active = null;
                state.admittedIds.remove(run.id);
                throw new Unavailable("SANDBOX_AT_CAPACITY");
            }
        }
        RuntimeEvent input;
        try {
            input = run.admitted.get(5, TimeUnit.SECONDS);
        } catch (Exception unknown) {
            if (unknown instanceof ExecutionException && unknown.getCause() instanceof IllegalStateException failed
                    && List.of("RUNTIME_SESSION_BUSY", "RUNTIME_SESSION_CLOSED", "RUNTIME_RUN_DUPLICATE")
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

    private void execute(Session state, Run run, String message, RuntimeEventSink sink) {
        run.worker = Thread.currentThread();
        // A source identifies a child agent in the platform's event projection.
        String source = null;
        String id = state.chat.sessionId();
        String reply = uuid();
        String status = "failed";
        ObjectNode terminal = metadata().put("run_id", run.id);
        GatewayPersistence durable = sink instanceof GatewayPersistence p ? p : null;
        byte[] restored = null, checkpoint = null;
        JsonNode answerEvent = null;
        var correlation = metadata().put("run_id", run.id).put("turn_id", run.id);
        var inputPayload = run.files.input(correlation.deepCopy().put("text", message));
        boolean reuse = false;
        if (durable != null) {
            try {
                permissions.validate(state.spec);
                // Cache the schema only within this actor's immutable session. Every invocation
                // still uses its current grants and the MCP server authorizes each tools/call.
                if (state.catalog != null && !state.spec.mcpServers().isEmpty()
                        && System.nanoTime() - state.catalogAt >= TimeUnit.SECONDS.toNanos(30)) {
                    state.catalog = null;
                }
                var admission = durable.admit(id, state.owner, run.id, inputPayload, correlation,
                        state.catalog == null ? 0 : state.warmSequence);
                reuse = admission.reusable();
                restored = admission.checkpoint();
                run.admitted.complete(admission.input());
            } catch (RuntimeException rejected) {
                synchronized (state) {
                    state.active = null;
                    run.worker = null;
                    run.admitted.completeExceptionally(rejected);
                }
                return;
            }
        }
        try {
            if (durable == null) {
                var input = sink.emit(id, "user.message", run.id, null, source, inputPayload);
                sink.emit(id, "session.run_started", run.id, null, source, correlation);
                run.admitted.complete(input);
            } else if (!reuse) {
                if (state.warmSequence != 0) {
                    state.catalog = null;
                    release(state);
                }
                if (pi == null) {
                    if (requirePiSdk) throw new Unavailable("PI_SDK_UNAVAILABLE");
                    state.conversation = new SessionConversation(Path.of(System.getProperty("java.io.tmpdir")));
                    if (restored != null) state.conversation.restore(restored);
                }
            }
            var request = JSON.createObjectNode().put("op","turn").put("id",run.id.replace("-", ""))
                    .put("runtime",kind.id()).put("text",run.files.prompt(message));
            if (!state.initialized) {
                if (state.catalog == null) {
                    state.catalog = permissions.catalog(state.spec);
                    state.catalogAt = System.nanoTime();
                }
                var init = request.putObject("init").put("systemPrompt",state.spec.systemPrompt())
                        .put("maxIters",state.spec.maxIters());
                init.set("tools", JSON.valueToTree(state.catalog.tools()));
                if (durable != null && kind != RuntimeKind.PI) init.put("nativeCompaction", true);
                String selected = switch (kind) {
                    case AGENTSCOPE -> "harnessCompaction";
                    case GOOGLE_ADK -> "adkCompaction";
                    case PI -> "piCompaction";
                };
                for (String key : List.of("harnessCompaction", "adkCompaction", "piCompaction")) {
                    var setting = state.spec.definitionFiles().get("studio/" + key + ".json");
                    if (setting == null) continue;
                    if (!selected.equals(key) || durable == null || (kind == RuntimeKind.PI && pi == null))
                        throw new Unavailable("NATIVE_COMPACTION_UNSUPPORTED");
                    init.set(key, JSON.readTree(setting));
                }
            }
            var dialogue = new TurnExchange(state, run, request.get("id").textValue(), source, reply, sink);
            String answer = dialogue.execute(request, restored);
            if (durable != null) checkpoint = pi == null ? state.conversation.checkpoint() : dialogue.piState;
            synchronized (state) {
                if (run.cancelled.get()) throw new InterruptedException();
                state.initialized = true;
                answerEvent = run.files.output(metadata().put("run_id", run.id).put("reply_id", reply)
                        .put("text", answer).put("content", answer));
                if (durable == null) sink.emit(id, "agent.message", run.id, reply, source, answerEvent);
                terminal.put("output", answer);
                status = "succeeded";
                run.finished = true;
                run.worker = null;
            }
        } catch (Exception | LinkageError rejected) {
            run.admitted.completeExceptionally(rejected);
            state.closed = durable == null;
            Thread.interrupted();
            try {
                release(state);
                if (run.cancelled.get()) status = "cancelled";
                else terminal.put("code", rejected instanceof SessionConversation.ContextLimitException
                        ? "RUNTIME_CONTEXT_LIMIT" : "SANDBOX_EXECUTION_FAILED");
            } catch (Exception cleanup) {
                terminal.put("code", "SANDBOX_CLEANUP_UNCONFIRMED");
            }
        } finally {
            if (restored != null) Arrays.fill(restored, (byte) 0);
            synchronized (state) {
                String event = status.equals("succeeded") ? "finished" : status;
                state.idleSince = System.nanoTime();
                state.active = null;
                var outcome = metadata().put("run_id", run.id);
                String outcomeType = "session.status_idle";
                if ("failed".equals(status)) {
                    String code = terminal.path("code").asText("SANDBOX_EXECUTION_FAILED");
                    outcomeType = "session.error";
                    outcome.putObject("error").put("code", code).put("message", "RUNTIME_CONTEXT_LIMIT".equals(code)
                            ? "会话已超出上下文限制，已保留历史记录。请新建会话。"
                            : "会话执行失败，未自动重试。");
                } else if ("cancelled".equals(status)) {
                    outcomeType = "session.interrupted";
                    outcome.put("status", "interrupted");
                }
                terminal.put("status",status);
                boolean keepRunner = false;
                try {
                    if (durable == null) {
                        sink.emit(id, outcomeType, run.id, null, source, outcome);
                        sink.emit(id, "session.run_" + event, run.id, null, source, terminal);
                    } else {
                        boolean success = "succeeded".equals(status);
                        long version = durable.complete(id, run.id, reply, success ? answerEvent : null, outcomeType, outcome,
                                "session.run_" + event, terminal, success ? checkpoint : null);
                        if (success && kind == RuntimeKind.GOOGLE_ADK
                                && (state.warmSequence != 0 || warmSlots.tryAcquire())) {
                            state.warmSequence = version;
                            keepRunner = true;
                        }
                    }
                } catch (RuntimeException unconfirmed) {
                    // A DB timeout may have committed. Never issue another terminal write or replay.
                    state.catalog = null;
                    System.err.println("RUNTIME_TERMINAL_UNCONFIRMED");
                } finally {
                    if (durable != null && !keepRunner) {
                        if (!"succeeded".equals(status)) state.catalog = null;
                        try { release(state); }
                        catch (Exception cleanup) { System.err.println("RUNTIME_TURN_CLEANUP_FAILED"); }
                    }
                    if (checkpoint != null) Arrays.fill(checkpoint, (byte) 0);
                    run.worker = null;
                }
            }
        }
    }

    /** A single source of truth for model grants, tool arguments and the verified final answer. */
    private final class TurnExchange {
        private final Session state;
        private final Run run;
        private final String id, turn, source, reply;
        private final RuntimeEventSink sink;
        private final List<ToolCall> pending = new ArrayList<>();
        private final Set<String> calls = new HashSet<>();
        private final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(10);
        private int budget;
        private int summaries;
        private String answer;

        TurnExchange(Session state, Run run, String turn, String source, String reply, RuntimeEventSink sink) {
            this.state = state;
            this.run = run;
            this.id = state.chat.sessionId();
            this.turn = turn;
            this.source = source;
            this.reply = reply;
            this.sink = sink;
            this.budget = state.spec.maxIters();
        }

        byte[] piState;
        String execute(ObjectNode request, byte[] restored) throws Exception {
            checkActive();
            JsonNode result;
            if (pi != null) {
                var done = pi.turn(request, restored, this::respond, run.cancelled, deadline);
                piState = PiNativeWorker.checkpoint(done);
                result = done;
            } else if (node.executionOnly()) {
                if (requirePiSdk) throw new Unavailable("PI_SDK_UNAVAILABLE");
                if (state.conversation == null)
                    state.conversation = new SessionConversation(Path.of(System.getProperty("java.io.tmpdir")));
                result = state.conversation.turn(request, this::respond);
            } else {
                while (true) {
                    checkActive();
                    result = node.step(state.slot, request, run.transport);
                    if ("done".equals(result.path("op").textValue())) break;
                    request = respond(result);
                }
            }
            checkActive();
            if (result.size() != 3 || !turn.equals(result.path("id").textValue())
                    || !"done".equals(result.path("op").textValue()) || answer == null
                    || !pending.isEmpty() || !answer.equals(result.path("output").textValue()))
                throw new SecurityException();
            return answer;
        }

        private void checkActive() throws InterruptedException {
            if (run.cancelled.get() || System.nanoTime() >= deadline) throw new InterruptedException();
        }

        private ObjectNode respond(JsonNode result) throws Exception {
            checkActive();
            if (!turn.equals(result.path("id").textValue())) throw new SecurityException();
            var request = JSON.createObjectNode().put("op","result").put("id",turn);
            switch (result.path("op").asText()) {
                case "summarize" -> {
                    if (!(sink instanceof GatewayPersistence) || result.size() != 3 || !pending.isEmpty()
                            || ++summaries > state.spec.maxIters()) throw new SecurityException();
                    var evidence = metadata().put("run_id", run.id).put("request_id", uuid())
                            .put("purpose", "context_compaction");
                    sink.emit(id, "span.model_request_start", run.id, reply, source, evidence);
                    var summary = permissions.summarize(state.spec, kind, result.path("messages"), run.transport);
                    checkActive();
                    sink.emit(id, "span.model_request_end", run.id, reply, source, evidence);
                    request.set("value", JSON.valueToTree(summary));
                }
                case "model" -> {
                    if (result.size() != 3 || !pending.isEmpty() || answer != null || --budget < 0)
                        throw new SecurityException();
                    var modelEvent = metadata().put("run_id",run.id).put("request_id",uuid());
                    sink.emit(id, "span.model_request_start", run.id, reply, source, modelEvent);
                    CompletionResult value;
                    try (var previews = new Previews()) {
                        value = permissions.model(state.spec, kind, state.catalog, result.path("messages"),
                                run.files, run.python, run.transport, previews);
                        previews.flush();
                    }
                    sink.emit(id, "span.model_request_end", run.id, reply, source, modelEvent);
                    for (ToolCall call : value.toolCalls()) {
                        if (call.id().isBlank() || !calls.add(call.id())) throw new SecurityException();
                        pending.add(call);
                    }
                    if (pending.isEmpty()) answer = value.text();
                    request.set("value", JSON.valueToTree(value));
                }
                case "tool" -> {
                    if (result.size() != 4 || pending.isEmpty()) throw new SecurityException();
                    String name = result.path("name").textValue();
                    var args = result.path("arguments");
                    ToolCall call = null;
                    for (ToolCall allowed : pending) {
                        if (allowed.name().equals(name) && args.equals(JSON.readTree(allowed.argumentsJson()))) {
                            call = allowed;
                            break;
                        }
                    }
                    if (call == null || !pending.remove(call)) throw new SecurityException();
                    var event = metadata().put("run_id",run.id).put("toolName",name).put("toolCallId",call.id());
                    sink.emit(id, "tool.call", run.id, reply, source, event);
                    if (run.cancelled.get()) throw new InterruptedException();
                    boolean python = TurnPython.NAME.equals(name);
                    String text;
                    if (python) {
                        if (run.python == null) throw new SecurityException();
                        text = run.python.invoke(state.owner, id, call, args, node, sink, run.transport,
                                run.files, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    } else {
                        text = permissions.invoke(state.catalog, state.spec, state.owner, id, run.id,
                                call, args, run.transport, run.files);
                    }
                    if (run.cancelled.get()) throw new InterruptedException();
                    sink.emit(id, "tool.result", run.id, reply, source,
                            event.deepCopy().put("isError", python && run.python.rejected()));
                    request.put("value", text);
                }
                default -> throw new SecurityException();
            }
            return request;
        }

        // Publish the first fragment immediately. Bound the wait for the rest even if the
        // provider pauses, without creating one transaction per token or writing after the turn.
        private final class Previews implements StreamListener, AutoCloseable {
            private static final long INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
            private final StringBuilder buffer = new StringBuilder();
            private long sent;
            private ScheduledFuture<?> timer;
            private RuntimeException failure;
            private boolean closed;

            @Override public synchronized void onTextDelta(String text) {
                if (closed || run.cancelled.get() || text == null || text.isEmpty()) return;
                if (failure != null) throw failure;
                buffer.append(text);
                long wait = INTERVAL_NANOS - (System.nanoTime() - sent);
                if (!(sink instanceof GatewayPersistence) || sent == 0 || buffer.length() >= 4096 || wait <= 0) {
                    flush();
                } else if (timer == null) {
                    timer = previewTimer.schedule(this::publish, wait, TimeUnit.NANOSECONDS);
                }
            }

            private synchronized void publish() {
                timer = null;
                if (closed) return;
                try { flush(); }
                catch (RuntimeException rejected) { failure = rejected; }
            }

            synchronized void flush() {
                if (failure != null) throw failure;
                if (buffer.isEmpty() || run.cancelled.get()) return;
                sink.emit(id, "agent.output.delta", run.id, reply, source,
                        metadata().put("run_id",run.id).put("delta",buffer.toString()).put("reply_id",reply));
                buffer.setLength(0);
                sent = System.nanoTime();
            }

            @Override public synchronized void close() {
                closed = true;
                if (timer != null) timer.cancel(false);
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
        state.initialized = false;
        if (state.warmSequence != 0) {
            state.warmSequence = 0;
            warmSlots.release();
        }
        if (!node.executionOnly()) node.destroy(state.slot);
        else if (state.conversation != null) {
            var previous = state.conversation;
            state.conversation = null;
            previous.close();
        }
    }

    // Same 30-minute idle lifetime as the container worker. Never expire an in-flight turn.
    boolean expire(RuntimeChatSession chat, long now) {
        Session state = sessions.get(chat.sessionId());
        if (!node.executionOnly() || state == null || !state.chat.equals(chat)) return false;
        synchronized (state) {
            // A user-initiated close may have removed this session while the reaper waited.
            if (sessions.get(chat.sessionId()) != state || state.active != null
                    || now - state.idleSince < TimeUnit.MINUTES.toNanos(30)) return false;
            destroy(chat, state.owner);
            return true;
        }
    }

    void destroy(RuntimeChatSession chat, String owner) {
        Session state = sessions.get(chat.sessionId());
        if (state == null || !state.chat.equals(chat) || !state.owner.equals(owner))
            throw new IllegalArgumentException();
        synchronized (state) {
            if (state.active != null) throw new Unavailable("SANDBOX_SESSION_BUSY");
            if (state.initialized || state.closed) {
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
        if (pi != null) pi.close();
        previewTimer.shutdownNow();
        try { pool.awaitTermination(22, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        for (Session session : sessions.values()) {
            try { destroy(session.chat, session.owner); }
            catch (Unavailable e) { System.err.println(e.getMessage()); }
        }
    }
    private static String uuid() { return UUID.randomUUID().toString().replace("-", ""); }
}
