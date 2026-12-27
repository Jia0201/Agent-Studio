package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.adk.events.Event;
import io.agentstudio.agent.runtime.adk.GoogleAdkRuntimeEngine;
import io.agentstudio.agent.runtime.pi.PiRuntimeEngine;
import io.agentstudio.agent.runtime.pi.PiSessionTree;
import io.agentstudio.agent.runtime.spi.AgentRuntimeEngine;
import io.agentstudio.agent.runtime.spi.RuntimeAgentSpec;
import io.agentstudio.agent.runtime.spi.RuntimeChatSession;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.ChatMessage;
import io.agentstudio.agent.runtime.support.OpenAiCompatibleClient.CompletionResult;
import io.agentstudio.agent.runtime.support.PinnedModelResolver;
import io.agentstudio.agent.runtime.support.StudioMcpToolClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** One Pi or ADK native chat per session. Model and tool transports never use HTTP here. */
final class StudioConversation implements Conversation {
    static final String AGENT_NAME = "Studio";
    private final AgentRuntimeEngine engine;
    private final RuntimeAgentSpec spec;
    private final RuntimeChatSession session;
    private final long timeoutSeconds;

    StudioConversation(
            RuntimeKind kind, Path workspace, String slot, Function<List<String>, String> model)
            throws Exception {
        this(kind, slot, "Offline session", 2,
                StudioMcpToolClient.isolated(List.of(), (name, args) -> {
                    throw new SecurityException();
                }),
                messages -> reply(model, messages), 30, null, null);
    }

    StudioConversation(RuntimeKind kind, String slot, SessionConversation rpc) throws Exception {
        this(kind, slot, rpc.prompt(), rpc.maxIters(),
                StudioMcpToolClient.isolated(rpc.tools(), rpc::tool), rpc::model, 1800,
                kind == RuntimeKind.GOOGLE_ADK && rpc.nativeCompaction()
                        ? new GoogleAdkRuntimeEngine.Compaction(rpc.adkCompactionInterval(), rpc.adkOverlapSize(),
                            (pin, messages, tools, stream, cancel, listener) -> {
                                if (!tools.isEmpty() || cancel.get()) throw new SecurityException();
                                return rpc.summarize(messages);
                            }, rpc.compactionPaused())
                        : null, rpc);
    }

    private StudioConversation(RuntimeKind kind, String slot, String prompt, int maxIters,
            StudioMcpToolClient mcp, Function<List<ChatMessage>, CompletionResult> model,
            long timeoutSeconds, GoogleAdkRuntimeEngine.Compaction compaction, SessionConversation rpc) throws Exception {
        this.timeoutSeconds = timeoutSeconds;
        String modelId = "studio:" + (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "");
        var resolver = PinnedModelResolver.isolated(modelId);
        spec = new RuntimeAgentSpec("isolated", "isolated", slot, "isolated", AGENT_NAME,
                modelId, prompt, maxIters, "", List.of(), List.of(), Map.of(), null);
        engine = switch (kind) {
            case PI -> new PiRuntimeEngine(resolver,
                    (pin, messages, tools, cancel, listener) -> model.apply(messages),
                    mcp, List.of(), null);
            case GOOGLE_ADK -> new GoogleAdkRuntimeEngine(resolver,
                    (pin, messages, tools, stream, cancel, listener) -> model.apply(messages), mcp, compaction,
                    rpc != null && rpc.team().plan(), (config, cancel) -> rpc == null ? List.of()
                            : rpc.team().members().stream().map(m -> new AdkMembers(rpc, m, cancel)).toList());
            default -> throw new IllegalArgumentException("Expected Pi or Google ADK");
        };
        try {
            engine.registerAgent(spec.tenant(), slot, spec);
            session = engine.createChat(spec.tenant(), slot, spec, "Studio session");
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    private static CompletionResult reply(
            Function<List<String>, String> model, List<ChatMessage> messages) {
        var users = messages.stream().filter(m -> "user".equals(m.role())).map(ChatMessage::content).toList();
        return new CompletionResult(model.apply(users), "", List.of(), "stop");
    }

    @Override
    public synchronized String turn(String input) throws Exception {
        var events = new InMemoryEventStore();
        var result = new CompletableFuture<RuntimeEvent>();
        String run = engine.submitTurn(session, spec, input, events).path("runId").asText();
        // Subscription replays events already emitted by a fast in-process model.
        try (var subscription = events.subscribe(session.sessionId(), 0, event -> {
            if (!run.equals(event.runId())) return;
            switch (event.type()) {
                case "session.run_finished", "session.run_cancelled", "session.run_failed" ->
                        result.complete(event);
            }
        })) {
            var terminal = result.get(timeoutSeconds, TimeUnit.SECONDS);
            if (!"session.run_finished".equals(terminal.type())) {
                throw new IllegalStateException("Turn did not finish");
            }
            return terminal.payload().path("output").asText();
        } catch (TimeoutException | InterruptedException failure) {
            engine.interrupt(session, run, events);
            throw failure;
        }
    }

    @Override
    public ConversationCheckpoint checkpoint() throws IOException {
        if (engine instanceof PiRuntimeEngine pi) {
            return new ConversationCheckpoint(RuntimeKind.PI.engineId(),
                    JSON.valueToTree(pi.sessionTree(session.sessionId()).activeBranchEntries()));
        }
        var nativeSession = ((GoogleAdkRuntimeEngine) engine).checkpointSession(session);
        return ConversationCheckpoint.nativeState(RuntimeKind.GOOGLE_ADK,
                (ObjectNode) JSON.readTree(nativeSession.toJson()));
    }

    @Override
    public void restore(ConversationCheckpoint checkpoint) {
        var history = checkpoint.history();
        if (engine instanceof PiRuntimeEngine pi) {
            List<PiSessionTree.Entry> chain = JSON.convertValue(history, new TypeReference<>() {});
            pi.sessionTree(session.sessionId()).restoreActiveBranch(chain);
            return;
        }
        var adk = (GoogleAdkRuntimeEngine) engine;
        if (checkpoint.nativeState() != null) {
            adk.restoreSession(session, spec, com.google.adk.sessions.Session.fromJson(checkpoint.nativeState().toString()));
            return;
        }
        List<Event> events = new ArrayList<>(history.size());
        history.forEach(record -> events.add(Event.fromJson(record.toString())));
        adk.restoreEvents(session, spec, events);
    }

    @Override
    public void close() throws Exception {
        engine.close();
    }
}
