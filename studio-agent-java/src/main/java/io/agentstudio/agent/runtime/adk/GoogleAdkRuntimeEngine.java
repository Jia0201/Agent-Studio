package io.agentstudio.agent.runtime.adk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.apps.App;
import com.google.adk.events.Event;
import com.google.adk.flows.llmflows.AutoFlow;
import com.google.adk.runner.Runner;
import com.google.adk.sessions.Session;
import com.google.adk.summarizer.EventsCompactionConfig;
import com.google.adk.summarizer.LlmEventSummarizer;
import com.google.adk.tools.BaseTool;
import com.google.genai.types.Content;
import com.google.genai.types.FunctionCall;
import com.google.genai.types.FunctionResponse;
import com.google.genai.types.Part;

import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEventSink;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.spi.RuntimeModelConfig;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.SkillCatalogSupport;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;
import io.reactivex.rxjava3.disposables.Disposable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Official Google Agent Development Kit (ADK) for Java runtime engine (com.google.adk:google-adk).
 * ADK controls its own LlmAgent invocations, event summaries and subsequent model context.
 */
public final class GoogleAdkRuntimeEngine implements AgentRuntimeEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private record AdkSessionState(
            Runner runner,
            String appName,
            String userId,
            String adkSessionId,
            AtomicBoolean cancelFlag) {}

    private record ActiveRun(AtomicBoolean cancelFlag, Disposable disposable) {}

    /** The window is measured in ADK invocations. Summary requests have no tool grants. */
    public record Compaction(int compactionInterval, int overlapSize,
                             StudioPinnedBaseLlm.ModelInvoker summarizer, boolean paused) {
        public Compaction(int interval, int overlap, StudioPinnedBaseLlm.ModelInvoker summarizer) {
            this(interval, overlap, summarizer, false);
        }

        public Compaction {
            if (summarizer == null || compactionInterval < 1 || compactionInterval > 100
                    || overlapSize < 0 || overlapSize >= compactionInterval) {
                throw new IllegalArgumentException("Invalid ADK compaction parameters");
            }
        }
    }

    private final PinnedModelResolver modelResolver;
    private final StudioPinnedBaseLlm.ModelInvoker modelInvoker;
    private final Compaction compaction;
    private final boolean planning;
    private final MemberTools memberTools;

    @FunctionalInterface
    public interface MemberTools {
        List<? extends BaseTool> bind(RuntimeModelConfig model, AtomicBoolean cancelled);
    }
    private final StudioMcpToolClient mcpClient;
    private final ExecutorService executor;
    private final Map<String, RuntimeAgentSpec> agents = new ConcurrentHashMap<>();
    private final Map<String, AdkSessionState> sessions = new ConcurrentHashMap<>();
    private final Map<String, ActiveRun> activeRuns = new ConcurrentHashMap<>();

    public GoogleAdkRuntimeEngine(PinnedModelResolver modelResolver) {
        this(
                modelResolver,
                new OpenAiCompatibleClient()::complete,
                new StudioMcpToolClient());
    }

    public GoogleAdkRuntimeEngine(
            PinnedModelResolver modelResolver,
            StudioPinnedBaseLlm.ModelInvoker modelInvoker,
            StudioMcpToolClient mcpClient) {
        this(modelResolver, modelInvoker, mcpClient, null);
    }

    public GoogleAdkRuntimeEngine(
            PinnedModelResolver modelResolver,
            StudioPinnedBaseLlm.ModelInvoker modelInvoker,
            StudioMcpToolClient mcpClient, Compaction compaction) {
        this(modelResolver, modelInvoker, mcpClient, compaction, false, (config, cancel) -> List.of());
    }

    public GoogleAdkRuntimeEngine(PinnedModelResolver modelResolver,
            StudioPinnedBaseLlm.ModelInvoker modelInvoker, StudioMcpToolClient mcpClient,
            Compaction compaction, boolean planning, MemberTools memberTools) {
        this.planning = planning;
        this.memberTools = memberTools;
        this.modelResolver = modelResolver;
        this.modelInvoker = modelInvoker;
        this.mcpClient = mcpClient;
        this.compaction = compaction;
        this.executor =
                Executors.newCachedThreadPool(
                        r -> {
                            Thread t = new Thread(r, "studio-google-adk-runtime");
                            t.setDaemon(true);
                            return t;
                        });
    }

    @Override
    public RuntimeKind kind() {
        return RuntimeKind.GOOGLE_ADK;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public String availabilityDetail() {
        return "Google ADK Java " + RuntimeKind.GOOGLE_ADK.version() + " (LlmAgent + Runner + BaseLlm)";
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
        String chatId = "adk_chat_" + UUID.randomUUID();
        String sessionId = "adk_sess_" + UUID.randomUUID();
        return new RuntimeChatSession(
                chatId,
                sessionId,
                sessionId,
                spec.id(),
                tenant,
                namespace,
                title == null || title.isBlank() ? spec.displayName() : title,
                RuntimeKind.GOOGLE_ADK,
                Instant.now());
    }

    @Override
    public JsonNode submitTurn(
            RuntimeChatSession session,
            RuntimeAgentSpec spec,
            String message,
            RuntimeEventSink sink) {
        RuntimeModelConfig modelConfig = modelResolver.resolve(spec.modelId());
        String runId = UUID.randomUUID().toString();

        AdkSessionState state =
                sessions.computeIfAbsent(
                        session.sessionId(),
                        id -> createAdkSession(session, spec, modelConfig));
        state.cancelFlag().set(false);

        executor.submit(() -> executeAdkTurn(session, spec, modelConfig, state, runId, message, sink));

        ObjectNode receipt = JSON.createObjectNode();
        receipt.put("accepted", true);
        receipt.put("chatId", session.chatId());
        receipt.put("sessionId", session.sessionId());
        receipt.put("runId", runId);
        receipt.put("runtime", RuntimeKind.GOOGLE_ADK.id());
        receipt.put("engine", RuntimeKind.GOOGLE_ADK.engineId());
        return receipt;
    }

    private AdkSessionState createAdkSession(
            RuntimeChatSession session, RuntimeAgentSpec spec, RuntimeModelConfig modelConfig) {
        return createAdkSession(session, spec, modelConfig, null);
    }

    private AdkSessionState createAdkSession(RuntimeChatSession session, RuntimeAgentSpec spec,
            RuntimeModelConfig modelConfig, Session restored) {
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        StudioPinnedBaseLlm baseLlm =
                new StudioPinnedBaseLlm(modelConfig, modelInvoker, cancelFlag);

        List<BaseTool> adkTools = new ArrayList<>();
        if (SkillCatalogSupport.hasSkills(spec)) {
            adkTools.add(new StudioAdkSkillTool(spec));
        }
        for (StudioMcpToolClient.DiscoveredTool discovered :
                mcpClient.discoverTools(spec.mcpServers())) {
            adkTools.add(new StudioAdkMcpTool(mcpClient, discovered));
        }

        adkTools.addAll(memberTools.bind(modelConfig, cancelFlag));
        LlmAgent.Builder builder =
                LlmAgent.builder()
                        .name(adkAgentName(spec.displayName(), spec.id()))
                        .description(spec.displayName() == null ? "Studio Agent" : spec.displayName())
                        .model(baseLlm)
                        .planning(planning)
                        .instruction(spec.systemPrompt() == null ? "" : spec.systemPrompt())
                        .maxSteps(Math.max(1, Math.min(spec.maxIters(), 32)));
        if (!adkTools.isEmpty()) {
            builder.tools(adkTools);
        }
        LlmAgent agent = builder.build();

        String appName = "studio_" + session.namespace().replaceAll("[^A-Za-z0-9_]", "_");
        String userId = session.tenant() + ":" + session.namespace();
        if (restored != null && (!appName.equals(restored.appName()) || !userId.equals(restored.userId())
                || !restored.id().matches("adk_sess_[0-9a-f-]{36}"))) {
            throw new IllegalArgumentException("Unexpected ADK session identity");
        }
        Runner runner = newRunner(appName, agent, modelConfig, cancelFlag, compaction, restored);
        Session adkSession = restored != null ? restored :
                runner.sessionService().createSession(appName, userId, Map.of(), session.sessionId()).blockingGet();
        return new AdkSessionState(runner, appName, userId, adkSession.id(), cancelFlag);
    }

    private static Runner newRunner(String appName, LlmAgent agent, RuntimeModelConfig modelConfig,
            AtomicBoolean cancelFlag, Compaction compaction, Session restored) {
        // Paused sessions can still restore prior authenticated summaries. Only disable
        // creation of new summaries; a legacy runner may not import them at all.
        var runner = Runner.builder().sessionService(new JournalSessionService(restored));
        if (compaction == null || compaction.paused()) return runner.agent(agent).appName(appName).build();
        var summaryModel = new StudioPinnedBaseLlm(modelConfig, compaction.summarizer(), cancelFlag);
        var config = new EventsCompactionConfig(compaction.compactionInterval(), compaction.overlapSize(),
                new LlmEventSummarizer(summaryModel));
        var app = App.builder().name(appName).rootAgent(agent).eventsCompactionConfig(config).build();
        return runner.app(app).build();
    }

    /** Initialize SDK factories, processors and codecs without opening a session or running a turn. */
    public static void prewarm() {
        String pin = "studio:" + "0".repeat(64);
        var config = PinnedModelResolver.isolated(pin).resolve(pin);
        StudioPinnedBaseLlm.ModelInvoker offline = (model, messages, tools, stream, cancelled, listener) -> {
            throw new IllegalStateException("ADK warmup must not call a model");
        };
        var flag = new AtomicBoolean();
        var agent = LlmAgent.builder().name("studio_bootstrap")
                .model(new StudioPinnedBaseLlm(config, offline, flag)).maxSteps(1).build();
        var runner = newRunner("studio_bootstrap", agent, config, flag, new Compaction(8, 0, offline), null);
        try {
            new AutoFlow();
            RunConfig.builder().setStreamingMode(RunConfig.StreamingMode.SSE).setMaxLlmCalls(1).build();
            var content = Content.fromParts(Part.fromText(""));
            Event.fromJson(Event.builder().author("user").invocationId("bootstrap").content(content).build().toJson());
        } finally {
            runner.close().blockingAwait();
        }
    }

    private static Session nativeSession(AdkSessionState state) {
        return state.runner().sessionService()
                .getSession(state.appName(), state.userId(), state.adkSessionId(), Optional.empty())
                .blockingGet();
    }

    /** Preserve ADK's history including compaction markers. ADK chooses the effective context. */
    public Session checkpointSession(RuntimeChatSession session) {
        var state = sessions.get(session.sessionId());
        if (state == null || session.runtimeKind() != kind()) throw new IllegalStateException();
        return nativeSession(state);
    }

    /** Restore into a fresh isolated runner via ADK's session service, without running the model. */
    public void restoreEvents(RuntimeChatSession session, RuntimeAgentSpec spec, List<Event> history) {
        restore(session, spec, history, null);
    }

    public void restoreSession(RuntimeChatSession session, RuntimeAgentSpec spec, Session committed) {
        restore(session, spec, committed.immutableEvents(), committed);
    }

    private void restore(RuntimeChatSession session, RuntimeAgentSpec spec, List<Event> history, Session committed) {
        if (session.runtimeKind() != kind() || !session.agentId().equals(spec.id())
                || !session.tenant().equals(spec.tenant()) || !session.namespace().equals(spec.namespace())
                || !spec.mcpServers().isEmpty() || history.isEmpty() || !"user".equals(history.get(0).author())) {
            throw new IllegalArgumentException("Invalid ADK session");
        }
        String agentName = adkAgentName(spec.displayName(), spec.id());
        // A summary may follow a complete response, but cannot itself complete an unfinished turn.
        int last = history.size() - 1;
        if (isSummary(history.get(last))) last--;
        if (last < 0 || !completed(history.get(last), agentName)) throw new IllegalArgumentException("Incomplete ADK turn");
        var state = createAdkSession(session, spec, modelResolver.resolve(spec.modelId()), committed);
        try {
            Session target = nativeSession(state);
            var service = state.runner().sessionService();
            Event previous = null;
            for (var event : history) {
                if ((!agentName.equals(event.author()) && !"user".equals(event.author()))
                        || event.partial().orElse(false) || event.errorCode().isPresent()) {
                    throw new IllegalArgumentException("Invalid ADK event");
                }
                if (isSummary(event)) {
                    var summary = event.actions().compaction().orElseThrow();
                    var content = summary.compactedContent();
                    if (compaction == null || !"user".equals(event.author()) || event.content().isPresent()
                            || previous == null || !completed(previous, agentName)
                            || summary.endTimestamp() < summary.startTimestamp()
                            || !"model".equals(content.role().orElse(""))
                            || content.parts().orElse(List.of()).isEmpty()
                            || content.parts().orElseThrow().stream().anyMatch(part ->
                                    part.text().orElse("").isBlank() || part.functionCall().isPresent()
                                            || part.functionResponse().isPresent())) {
                        throw new IllegalArgumentException("Invalid ADK compaction event");
                    }
                }
                // Legacy records contain events only. A native Session already includes the
                // reduced state and all events, so applying deltas again would corrupt it.
                if (committed == null) service.appendEvent(target, event).blockingGet();
                previous = event;
            }
            if (sessions.putIfAbsent(session.sessionId(), state) != null) throw new IllegalStateException();
        } catch (RuntimeException rejected) {
            state.runner().close().blockingAwait();
            throw rejected;
        }
    }

    private static boolean isSummary(Event event) {
        return event.actions() != null && event.actions().compaction().isPresent();
    }

    private static boolean completed(Event event, String agentName) {
        return agentName.equals(event.author()) && event.finalResponse() && event.functionCalls().isEmpty();
    }

    private void executeAdkTurn(
            RuntimeChatSession session,
            RuntimeAgentSpec spec,
            RuntimeModelConfig modelConfig,
            AdkSessionState state,
            String runId,
            String message,
            RuntimeEventSink sink) {
        String source = "google-adk:" + spec.id();
        String replyId = "adk_reply_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

        ObjectNode started = JSON.createObjectNode();
        started.put("run_id", runId);
        started.put("engine", RuntimeKind.GOOGLE_ADK.engineId());
        started.put("runtime", RuntimeKind.GOOGLE_ADK.id());
        started.put("model", modelConfig.modelName());
        sink.emit(session.sessionId(), "session.run_started", runId, null, source, started);

        Content userContent = Content.fromParts(Part.fromText(message));
        RunConfig runConfig =
                RunConfig.builder()
                        .setStreamingMode(RunConfig.StreamingMode.SSE)
                        .setMaxLlmCalls(Math.max(1, Math.min(spec.maxIters(), 32)))
                        .build();

        StringBuilder finalAnswer = new StringBuilder();
        try {
            var flow =
                    state.runner()
                            .runAsync(state.userId(), state.adkSessionId(), userContent, runConfig);
            // A disposed subscription can mean completion, cancellation OR error. Wait for
            // ADK's terminal callback before reporting success or taking a history snapshot.
            var settled = new CountDownLatch(1);
            var failure = new AtomicReference<Throwable>();
            Disposable disposable =
                    flow.doFinally(settled::countDown).subscribe(
                            event -> handleAdkEvent(session, runId, replyId, source, event, finalAnswer, sink),
                            failure::set);
            activeRuns.put(runId, new ActiveRun(state.cancelFlag(), disposable));
            try {
                settled.await();
            } finally {
                disposable.dispose();
            }
            if (state.cancelFlag().get()) {
                emitCancelled(session, runId, source, sink);
                return;
            }
            if (failure.get() != null) {
                emitFailed(session, runId, source, failure.get(), sink);
                return;
            }
            String answer = finalAnswer.toString();
            ObjectNode finished = JSON.createObjectNode();
            finished.put("run_id", runId);
            finished.put("status", "succeeded");
            finished.put("output", answer);
            finished.put("engine", RuntimeKind.GOOGLE_ADK.engineId());
            finished.put("runtime", RuntimeKind.GOOGLE_ADK.id());
            sink.emit(session.sessionId(), "session.run_finished", runId, null, source, finished);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            emitCancelled(session, runId, source, sink);
        } catch (Exception error) {
            emitFailed(session, runId, source, error, sink);
        } finally {
            activeRuns.remove(runId);
        }
    }

    private void handleAdkEvent(
            RuntimeChatSession session,
            String runId,
            String replyId,
            String source,
            Event event,
            StringBuilder finalAnswer,
            RuntimeEventSink sink) {
        for (FunctionCall fc : event.functionCalls()) {
            ObjectNode callPayload = JSON.createObjectNode();
            callPayload.put("tool_call_id", fc.id().orElse(""));
            callPayload.put("toolName", fc.name().orElse(""));
            callPayload.set("arguments", JSON.valueToTree(fc.args().orElse(Map.of())));
            sink.emit(session.sessionId(), "tool.call", runId, replyId, source, callPayload);
        }
        for (FunctionResponse fr : event.functionResponses()) {
            ObjectNode resPayload = JSON.createObjectNode();
            resPayload.put("tool_call_id", fr.id().orElse(""));
            resPayload.put("toolName", fr.name().orElse(""));
            resPayload.set("output", JSON.valueToTree(fr.response().orElse(Map.of())));
            resPayload.put("isError", false);
            sink.emit(session.sessionId(), "tool.result", runId, replyId, source, resPayload);
        }
        boolean isPartial = event.partial().orElse(false);
        String text = event.content().map(Content::text).orElse("");
        if (text != null && !text.isEmpty()) {
            if (isPartial) {
                ObjectNode deltaPayload = JSON.createObjectNode();
                deltaPayload.put("delta", text);
                deltaPayload.put("reply_id", replyId);
                deltaPayload.put("runtime", RuntimeKind.GOOGLE_ADK.id());
                sink.emit(
                        session.sessionId(),
                        "agent.output.delta",
                        runId,
                        replyId,
                        source,
                        deltaPayload);
            } else if (event.finalResponse() || event.functionCalls().isEmpty()) {
                finalAnswer.setLength(0);
                finalAnswer.append(text);
                ObjectNode msgPayload = JSON.createObjectNode();
                msgPayload.put("content", text);
                msgPayload.put("text", text);
                msgPayload.put("reply_id", replyId);
                msgPayload.put("runtime", RuntimeKind.GOOGLE_ADK.id());
                sink.emit(session.sessionId(), "agent.message", runId, replyId, source, msgPayload);
            }
        }
    }

    @Override
    public JsonNode interrupt(RuntimeChatSession session, String runId, RuntimeEventSink sink) {
        ActiveRun active = activeRuns.get(runId);
        boolean found = active != null;
        if (found) {
            active.cancelFlag().set(true);
            active.disposable().dispose();
        }
        ObjectNode ack = JSON.createObjectNode();
        ack.put("accepted", true);
        ack.put("runId", runId);
        ack.put("active", found);
        ack.put("runtime", RuntimeKind.GOOGLE_ADK.id());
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
        sessions.values().forEach(state -> state.runner().close().blockingAwait());
        sessions.clear();
    }

    static String adkAgentName(String displayName, String id) {
        String candidate =
                (displayName == null || displayName.isBlank() ? "studio_agent" : displayName)
                        .replaceAll("[^A-Za-z0-9_]", "_");
        if (candidate.isEmpty() || !Character.isLetter(candidate.charAt(0))) {
            candidate = "agent_" + candidate;
        }
        if (candidate.length() > 48) {
            candidate = candidate.substring(0, 48);
        }
        return candidate.isBlank()
                ? "studio_agent_" + id.replaceAll("[^A-Za-z0-9_]", "_")
                : candidate;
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
        agent.put("runtime", RuntimeKind.GOOGLE_ADK.id());
        agent.put("engine", RuntimeKind.GOOGLE_ADK.engineId());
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

    private static void emitCancelled(
            RuntimeChatSession session, String runId, String source, RuntimeEventSink sink) {
        ObjectNode payload = JSON.createObjectNode();
        payload.put("run_id", runId);
        payload.put("status", "cancelled");
        payload.put("engine", RuntimeKind.GOOGLE_ADK.engineId());
        sink.emit(session.sessionId(), "session.run_cancelled", runId, null, source, payload);
    }

    private static void emitFailed(
            RuntimeChatSession session,
            String runId,
            String source,
            Throwable error,
            RuntimeEventSink sink) {
        ObjectNode err = JSON.createObjectNode();
        err.put("run_id", runId);
        err.put("status", "failed");
        err.put("code", "GOOGLE_ADK_EXECUTION_ERROR");
        err.put("message", "Google ADK execution failed");
        err.put("engine", RuntimeKind.GOOGLE_ADK.engineId());
        sink.emit(session.sessionId(), "session.run_failed", runId, null, source, err);
    }
}
