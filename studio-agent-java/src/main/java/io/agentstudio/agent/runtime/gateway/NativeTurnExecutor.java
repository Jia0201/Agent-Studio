package io.agentstudio.agent.runtime.gateway;

import static io.agentstudio.agent.runtime.gateway.SessionNode.JSON;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Run;
import io.agentstudio.agent.runtime.gateway.IsolatedRuntimeState.Session;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.StreamListener;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ToolCall;
import io.agentstudio.agent.runtime.support.SandboxReply;
import io.agentstudio.agent.runtime.support.SessionCall;
import io.agentstudio.agent.runtime.support.SkillCatalogSupport;
import io.agentstudio.sandbox.worker.SessionConversation;
import java.util.*;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Adapts native SDK callbacks for one turn. Admission, recovery and final commit stay with the engine. */
final class NativeTurnExecutor {
    private static final Logger LOG = LoggerFactory.getLogger(NativeTurnExecutor.class);
    private final RuntimeKind kind;
    private final SessionNode node;
    private final SessionPermissions permissions;
    private final PiNativeWorker pi;
    private final boolean requirePiSdk;
    private final ScheduledExecutorService previewTimer;
    private final Supplier<ObjectNode> metadata;

    NativeTurnExecutor(RuntimeKind kind, SessionNode node, SessionPermissions permissions,
            PiNativeWorker pi, boolean requirePiSdk, ScheduledExecutorService previewTimer,
            Supplier<ObjectNode> metadata) {
        this.kind = kind;
        this.node = node;
        this.permissions = permissions;
        this.pi = pi;
        this.requirePiSdk = requirePiSdk;
        this.previewTimer = previewTimer;
        this.metadata = metadata;
    }

    record Result(String answer, byte[] piState) {
        @Override public String toString() { return "NativeTurnExecutor.Result[redacted]"; }
    }

    Result execute(Session state, Run run, String reply, RuntimeEventSink sink,
            ObjectNode request, byte[] restored) throws Exception {
        var exchange = new TurnExchange(state, run, request.required("id").textValue(), null, reply, sink, null);
        String answer = exchange.execute(request, restored);
        return new Result(answer, exchange.piState);
    }

    private static String uuid() { return UUID.randomUUID().toString().replace("-", ""); }

    /** A single source of truth for model grants, tool arguments and the verified final answer. */
    private final class TurnExchange {
        private final Session state;
        private final Run run;
        private final String id, turn, source, reply;
        private final RuntimeEventSink sink;
        private final List<ToolCall> pending = new ArrayList<>();
        private final Set<String> calls = new HashSet<>();
        private final long deadline;
        private final String instance;
        private final SessionCall transport;
        private final Map<String, ToolCall> grants = new LinkedHashMap<>();
        private boolean failed;
        private boolean stalled;
        private boolean limitReported;
        private boolean replan;
        private final TurnFiles files;
        private final TurnPython pythonGrant;
        private int budget, summaries, iteration;
        private String executionRequest;
        private String answer;

        TurnExchange(Session state, Run run, String turn, String source, String reply, RuntimeEventSink sink,
                String instance) {
            this.state = state;
            this.run = run;
            this.id = state.chat.sessionId();
            this.turn = turn;
            this.source = source;
            this.reply = reply;
            this.sink = sink;
            this.budget = state.spec.maxIters();
            this.instance = instance;
            this.deadline = run.deadline;
            this.files = instance == null ? run.files : new TurnFiles(state.owner, id, null);
            this.pythonGrant = instance == null ? run.python : null;
            this.transport = instance == null ? run.transport : new SessionCall();
            transport.deadline(deadline);
            node.modelPolicy.bind(transport);
        }

        // Each SDK callback must consume a single grant issued by this model response.
        private void authorize(ToolCall call) throws Exception {
            if (!state.nativeTeam.owns(call.name())) {
                pending.add(call);
                return;
            }
            var args = JSON.readTree(call.argumentsJson());
            var target = state.nativeTeam.target(call.name(), args);
            if (target == null) {
                var tasks = args.get("todos");
                try {
                    if (run.guard.plan(source, tasks)) {
                        intervention(toolEvent(call), "replan");
                        replan = true;
                    }
                } catch (LoopGuard.Halt stopped) {
                    intervention(toolEvent(call), "blocked");
                    throw stopped;
                }
                run.acceptance.proposePlan(call.id(), call.name(), tasks);
                return; // The SDK maintains the task list.
            }
            if (instance != null || run.team == null || grants.putIfAbsent(target.key(), call) != null)
                throw new SecurityException();
        }

        private ObjectNode toolEvent(ToolCall call) {
            return evidence().put("toolName", call.name()).put("toolCallId", call.id())
                    .put("execution_request_id", executionRequest).put("iteration", iteration);
        }

        private void intervention(ObjectNode event, String action) {
            sink.emit(id, "span.loop_intervention", run.id, reply, source, event.put("loop_action", action));
        }

        private boolean skip(String key, boolean write, ObjectNode event) {
            try {
                if (!run.guard.skip(source, key, write)) return false;
            } catch (LoopGuard.Halt stopped) {
                intervention(event, "blocked");
                throw stopped;
            }
            intervention(event, "blocked");
            if (instance != null) throw new LoopGuard.Halt("RUNTIME_LOOP_STALLED");
            return true;
        }

        private String openMember(String key) throws Exception {
            var call = grants.remove(key);
            if (call == null || instance != null || state.team == null) throw new SecurityException();
            var args = JSON.readTree(call.argumentsJson());
            String field = call.name().equals("agent_send") ? "message" : args.has("request") ? "request" : "task";
            String task = args.get(field).textValue();
            String signature = LoopGuard.signature("member:" + key, args.get(field));
            var event = toolEvent(call).put("member_key", key);
            if (skip(signature, false, event)) return LoopGuard.BLOCKED;
            String response = invokeMember(key, task, call);
            String observation = run.guard.observe(source, signature, response, limitReported, event);
            if (event.has("loop_action")) intervention(event, event.get("loop_action").asText());
            return observation;
        }

        // Only a consumed native delegation or peer tool may enter this path. Resume the member's
        // native SDK history with its own grants, model and workspace. Never submit a second Turn.
        private String invokeMember(String key, String task, ToolCall call) throws Exception {
            checkActive();
            var team = run.team;
            if (team.exhausted()) {
                if (limitReported) throw new LoopGuard.Halt("RUNTIME_MEMBER_LIMIT");
                limitReported = true;
                return "Member budget exhausted. Do not delegate again. Summarize verified results and explain any gaps.";
            }
            int step = team.enter(key);
            var spec = team.root.team.members().get(key);
            var member = new Session(state.owner, spec, state.chat, null);
            var childId = uuid();
            var child = new TurnExchange(member, run, childId, key, uuid(), sink, childId);
            var span = child.evidence().put("span_id", childId).put("toolCallId", call.id())
                    .put("execution_request_id", executionRequest).put("step", step);
            if (instance == null) span.remove("parent_span_id");
            else span.put("parent_span_id", instance);
            run.events.emit("span.agent.start", reply, key, span, task);
            run.memberCalls.add(child.transport);
            String result = null;
            try {
                byte[] previous = team.checkpoint.history(key);
                var request = team.prepare(member, childId, task, permissions, pi != null, previous,
                        sink instanceof GatewayPersistence, run.compaction.enabled(), child.transport);
                String answer;
                try {
                    answer = child.execute(request, previous);
                } catch (Exception rejected) {
                    if (run.acceptance.writePending()) throw new LoopGuard.Halt("RUNTIME_TOOL_UNKNOWN");
                    if (!child.stalled) throw rejected;
                    checkActive();
                    span.put("loop_action", "return_to_lead");
                    if (instance != null) throw new LoopGuard.Halt("RUNTIME_LOOP_STALLED");
                    return LoopGuard.TAKEOVER;
                }
                if (answer.isBlank() || answer.length() > 131072) throw new SecurityException();
                team.checkpoint.save(key, pi == null ? member.conversation.checkpoint() : child.piState);
                run.acceptance.member(key);
                result = answer;
                return answer;
            } finally {
                team.leave(key);
                run.memberCalls.remove(child.transport);
                child.transport.cancel();
                if (member.conversation != null) member.conversation.close();
                run.events.emit("span.agent.end", reply, key, span.put("status", result != null ? "succeeded" : "failed"), result);
            }
        }

        private ObjectNode evidence() {
            var event = metadata.get().put("run_id", run.id);
            if (instance != null) event.put("member_key", source).put("member_instance_id", instance)
                    .put("parent_span_id", instance);
            return event;
        }

        private CompletionResult model(JsonNode input) throws Exception {
            if (instance == null) run.acceptance.confirmPlan(input);
            if (--budget < 0) throw new SecurityException();
            executionRequest = uuid();
            var event = evidence().put("request_id", executionRequest).put("iteration", ++iteration);
            if (state.team != null || instance != null) event.put("model_role", "execution");
            return run.events.model(transport, reply, source, event, deadline, () -> {
                try (var previews = new TurnPreviewPublisher(previewTimer, sink, id, run.id, reply, source,
                        run.cancelled, metadata, () -> {
                            if (instance == null && run.firstPreview.compareAndSet(false, true))
                                LOG.info("gateway_first_preview engine={} elapsedMs={}", kind.id(),
                                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - run.receivedAt));
                        })) {
                    var catalog = state.catalog.withNativeTools(state.nativeTeam);
                    var reminder = instance == null ? run.acceptance.reminder() : null;
                    if (instance == null && replan) {
                        reminder += "\n" + LoopGuard.REPLAN;
                        replan = false;
                    }
                    // Consume streaming progress but withhold provisional success claims until the
                    // registered delivery conditions are met. Children never stream to the user.
                    StreamListener listener = instance != null ? null
                            : reminder.isEmpty() ? previews : new StreamListener() {};
                    var result = permissions.model(state.spec, kind, catalog, input, files, pythonGrant,
                            budget, transport, listener, instance == null ? run.builderContext : null, reminder);
                    checkActive();
                    if (budget == 0 && !result.toolCalls().isEmpty())
                        throw new LoopGuard.Halt(run.guard.stalled(source)
                                ? "RUNTIME_LOOP_STALLED" : "RUNTIME_BUDGET_EXHAUSTED");
                    previews.flush();
                    return result;
                }
            });
        }

        private byte[] piState;
        private void engineStarted() {
            if (instance != null || run.admittedAt == 0) return;
            long now = System.nanoTime();
            LOG.info("gateway_to_engine engine={} admissionMs={} preparationMs={} totalMs={} reused={}",
                    kind.id(), TimeUnit.NANOSECONDS.toMillis(run.admittedAt - run.receivedAt),
                    TimeUnit.NANOSECONDS.toMillis(now - run.admittedAt),
                    TimeUnit.NANOSECONDS.toMillis(now - run.receivedAt), run.reused);
        }

        String execute(ObjectNode request, byte[] restored) throws Exception {
            try {
                return executeSdk(request, restored);
            } catch (SessionConversation.ContextLimitException limit) {
                run.contextLimit = true;
                throw limit;
            } finally {
                synchronized (this) { failed = true; }
            }
        }

        private String executeSdk(ObjectNode request, byte[] restored) throws Exception {
            checkActive();
            JsonNode result;
            if (pi != null) {
                engineStarted();
                var done = pi.turn(request, restored, this::respond, run.cancelled, deadline);
                piState = PiNativeWorker.checkpoint(done);
                result = done;
            } else if (node.executionOnly()) {
                if (requirePiSdk) throw new IsolatedRuntimeEngine.Unavailable("PI_SDK_UNAVAILABLE");
                if (state.conversation == null)
                    state.conversation = state.newConversation();
                result = state.conversation.turn(request, this::respond, this::engineStarted);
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
                    || failed || !settled() || !answer.equals(result.path("output").textValue()))
                throw new SecurityException();
            return answer;
        }

        private void checkActive() throws InterruptedException {
            if (!run.cancelled.get() && System.nanoTime() >= deadline) run.timedOut = true;
            if (run.cancelled.get() || run.timedOut) throw new InterruptedException();
            if (run.failureCode != null) throw new LoopGuard.Halt(run.failureCode);
        }

        private boolean settled() {
            return pending.isEmpty() && grants.isEmpty();
        }

        private synchronized ObjectNode respond(JsonNode result) throws Exception {
            if (failed) throw new SecurityException();
            try {
                return handle(result);
            } catch (Exception rejected) {
                if (rejected instanceof SessionConversation.ContextLimitException) run.contextLimit = true;
                if (rejected instanceof io.agentstudio.agent.model.ModelFailure model)
                    run.fail(model.code());
                if (rejected instanceof LoopGuard.Halt halt) {
                    if (instance != null && ("RUNTIME_LOOP_STALLED".equals(halt.getMessage())
                            || "RUNTIME_BUDGET_EXHAUSTED".equals(halt.getMessage()))) stalled = true;
                    else run.fail(halt.getMessage());
                }
                failed = true; // Frameworks may convert a rejected callback into a tool observation.
                throw rejected;
            }
        }

        private ObjectNode handle(JsonNode result) throws Exception {
            checkActive();
            if (!turn.equals(result.path("id").textValue())) throw new SecurityException();
            var request = JSON.createObjectNode().put("op","result").put("id",turn);
            switch (result.path("op").asText()) {
                case "member" -> {
                    if (result.size() != 3 || !result.path("key").isTextual()) throw new SecurityException();
                    request.put("value", openMember(result.get("key").textValue()));
                }
                case "summarize" -> {
                    if (!(sink instanceof GatewayPersistence durable) || !run.compaction.enabled()
                            || (instance != null && !run.memberCalls.contains(transport))
                            || result.size() != 3 || !settled()
                            || ++summaries > state.spec.maxIters()) throw new SecurityException();
                    var start = evidence().put("request_id", uuid()).put("purpose", "context_compaction");
                    if (run.compaction.tracked())
                        durable.startCompaction(id, state.owner, run.id, kind, reply, start);
                    else sink.emit(id, "span.model_request_start", run.id, reply, source, start);
                    var evidence = start.deepCopy().put("status", "failed");
                    var timing = io.agentstudio.agent.model.SessionModelProxy.observe(transport, deadline);
                    try {
                        var summary = permissions.summarize(state.spec, kind, result.path("messages"), transport);
                        checkActive();
                        request.set("value", JSON.valueToTree(summary));
                        evidence.put("status", "succeeded");
                    } finally {
                        timing.writeTo(evidence);
                        sink.emit(id, "span.model_request_end", run.id, reply, source, evidence);
                    }
                }
                case "model" -> {
                    if (result.size() != 3 || !settled() || answer != null)
                        throw new SecurityException();
                    CompletionResult value = model(result.path("messages"));
                    for (ToolCall call : value.toolCalls()) {
                        if (call.id().isBlank() || !calls.add(call.id())) throw new SecurityException();
                        authorize(call);
                    }
                    if (value.toolCalls().isEmpty()) answer = value.text();
                    request.set("value", JSON.valueToTree(value));
                }
                case "tool" -> {
                    ToolCall call = SessionPermissions.consume(pending, result);
                    String name = call.name();
                    var args = result.path("arguments");
                    var event = toolEvent(call);
                    String key = LoopGuard.signature(name, args);
                    boolean write = state.catalog.mayWrite(name);
                    if (skip(key, write, event)) {
                        request.put("value", LoopGuard.BLOCKED);
                        break;
                    }
                    long started = System.nanoTime();
                    run.events.emit("tool.call", reply, source, event, args);
                    checkActive();
                    boolean isError = false;
                    String text;
                    if (run.team != null && TeamConversation.SEND.equals(name)) {
                        if (run.team.exhausted()) throw new LoopGuard.Halt("RUNTIME_LOOP_STALLED");
                        var message = run.team.message(source, args, deadline, node.limits.mailboxMs());
                        text = invokeMember(message.to(), message.task(), call);
                    } else if (run.team != null && (TeamConversation.PUT.equals(name) || TeamConversation.GET.equals(name))) {
                        text = run.team.state(source, name, args);
                    } else if (TurnPython.isScript(name)) {
                        if (pythonGrant == null) throw new SecurityException();
                        try {
                            text = pythonGrant.invoke(state.owner, id, call, args, node, sink, transport,
                                    files, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()),
                                    run.acceptance::dispatchingWrite);
                        } catch (TimeoutException timeout) {
                            throw new LoopGuard.Halt(run.acceptance.writePending()
                                    ? "RUNTIME_TOOL_TIMEOUT" : "RUNTIME_APPROVAL_TIMEOUT");
                        } catch (SandboxReply.Busy capacity) {
                            text = SandboxReply.BUSY_MESSAGE;
                            isError = true;
                        } catch (java.io.InterruptedIOException timeout) {
                            if (!run.acceptance.writePending()) throw timeout;
                            throw new LoopGuard.Halt("RUNTIME_TOOL_TIMEOUT");
                        } catch (java.io.IOException unknown) {
                            if (!run.acceptance.writePending()) throw unknown;
                            throw new LoopGuard.Halt("RUNTIME_TOOL_UNKNOWN");
                        }
                        if (run.acceptance.writePending()) run.acceptance.writeReturned();
                        isError |= pythonGrant.failed();
                    } else {
                        try {
                            if (write) run.acceptance.dispatchingWrite();
                            text = permissions.invoke(state.catalog, state.spec, state.owner, id, run.id,
                                    call, args, transport, files);
                        } catch (SandboxReply.Busy capacity) {
                            text = SandboxReply.BUSY_MESSAGE;
                            isError = true;
                        } catch (java.io.InterruptedIOException timeout) {
                            throw new LoopGuard.Halt("RUNTIME_TOOL_TIMEOUT");
                        } catch (java.io.IOException unknown) {
                            throw new LoopGuard.Halt("RUNTIME_TOOL_UNKNOWN");
                        } catch (IllegalStateException problem) {
                            if (!state.catalog.servers().containsKey(name)) throw problem;
                            if (!"MCP_TOOL_FAILED".equals(problem.getMessage()))
                                throw new LoopGuard.Halt("MCP_TIMEOUT".equals(problem.getMessage())
                                        ? "RUNTIME_TOOL_TIMEOUT" : "RUNTIME_TOOL_UNKNOWN");
                            text = "MCP tool reported a failure. Verify the input and choose a different approach.";
                            isError = true;
                        } catch (SkillCatalogSupport.MissingAttachment missing) {
                            text = missing.getMessage();
                            isError = true;
                        }
                        if (write) run.acceptance.writeReturned();
                    }
                    if (run.cancelled.get()) throw new InterruptedException();
                    var outcome = isError ? LoopGuard.Outcome.FAILED : LoopGuard.Outcome.UNSPECIFIED;
                    if (!isError && instance == null) {
                        outcome = run.acceptance.result(name, text);
                        run.acceptance.artifacts(files.generated());
                    }
                    event.put("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    text = run.guard.observe(source, key, text, outcome, event);
                    run.events.emit("tool.result", reply, source, event.put("isError", isError), text);
                    request.put("value", text);
                }
                default -> throw new SecurityException();
            }
            return request;
        }
    }
}
