package io.agentstudio.agent.runtime.adk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.agents.LlmAgent;
import com.google.adk.agents.RunConfig;
import com.google.adk.events.Event;
import com.google.adk.runner.InMemoryRunner;
import com.google.adk.sessions.Session;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Official Google Agent Development Kit (ADK) for Java runtime engine (com.google.adk:google-adk).
 * Runs LlmAgent instances via ADK InMemoryRunner and bridges ADK Events into Studio's event log.
 */
public final class GoogleAdkRuntimeEngine implements AgentRuntimeEngine {
    private static final ObjectMapper JSON = new ObjectMapper();

    private record AdkSessionState(
            InMemoryRunner runner,
            String appName,
            String userId,
            String adkSessionId,
            AtomicBoolean cancelFlag) {}

    private record ActiveRun(AtomicBoolean cancelFlag, Disposable disposable) {}

    private final PinnedModelResolver modelResolver;
    private final StudioPinnedBaseLlm.ModelInvoker modelInvoker;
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
        this.modelResolver = modelResolver;
        this.modelInvoker = modelInvoker;
        this.mcpClient = mcpClient;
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
        return "Google ADK Java " + RuntimeKind.GOOGLE_ADK.version() + " (LlmAgent + InMemoryRunner + BaseLlm)";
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

        LlmAgent.Builder builder =
                LlmAgent.builder()
                        .name(adkAgentName(spec.displayName(), spec.id()))
                        .description(spec.displayName() == null ? "Studio Agent" : spec.displayName())
                        .model(baseLlm)
                        .instruction(spec.systemPrompt() == null ? "" : spec.systemPrompt())
                        .maxSteps(Math.max(1, Math.min(spec.maxIters(), 32)));
        if (!adkTools.isEmpty()) {
            builder.tools(adkTools);
        }
        LlmAgent agent = builder.build();

        String appName = "studio_" + session.namespace().replaceAll("[^A-Za-z0-9_]", "_");
        String userId = session.tenant() + ":" + session.namespace();
        InMemoryRunner runner = new InMemoryRunner(agent, appName);
        Session adkSession =
                runner.sessionService()
                        .createSession(appName, userId, Map.of(), session.sessionId())
                        .blockingGet();
        return new AdkSessionState(runner, appName, userId, adkSession.id(), cancelFlag);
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
            Disposable disposable =
                    flow.subscribe(
                            event -> handleAdkEvent(session, runId, replyId, source, event, finalAnswer, sink),
                            error -> {
                                if (state.cancelFlag().get()) {
                                    emitCancelled(session, runId, source, sink);
                                } else {
                                    emitFailed(session, runId, source, error, sink);
                                }
                            });
            activeRuns.put(runId, new ActiveRun(state.cancelFlag(), disposable));
            // Wait synchronously inside this worker thread until ADK flow terminates or is disposed.
            while (!disposable.isDisposed()) {
                if (state.cancelFlag().get()) {
                    disposable.dispose();
                    emitCancelled(session, runId, source, sink);
                    return;
                }
                Thread.sleep(20);
            }
            if (state.cancelFlag().get()) {
                emitCancelled(session, runId, source, sink);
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
