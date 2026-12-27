package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.harness.agent.tool.AgentSpawnTool;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.state.ToolContextState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.gateway.SessionIdUtils;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.stream.Collectors;
import reactor.core.publisher.Flux;

/** A single controlled session. The Harness owns the history and supplies it to the model. */
final class HarnessConversation implements Conversation {
    private static final String USER = "studio";
    private final JsonFileAgentStateStore store;
    private final HarnessAgent agent;
    private final String slot;
    private final Duration timeout;
    private final Set<String> members;

    HarnessConversation(Path workspace, String slot, Function<List<String>, String> model)
            throws Exception {
        this(workspace, slot, new ControlledModel(model), null);
    }

    HarnessConversation(Path workspace, String slot, SessionConversation rpc) throws Exception {
        this(workspace, slot, new HarnessRpcModel(rpc), rpc);
    }

    private HarnessConversation(Path workspace, String slot, Model model, SessionConversation rpc)
            throws Exception {
        this.slot = slot;
        members = rpc == null ? Set.of() : rpc.team().members().stream()
                .map(member -> member.key()).collect(Collectors.toUnmodifiableSet());
        // SDK working files are private to this turn. Only the encrypted runtime transaction
        // can promote a completed state. SessionConversation removes the entire working tree.
        store = new JsonFileAgentStateStore(workspace.resolve(".state"));
        timeout = rpc == null ? Duration.ofSeconds(30) : Duration.ofMinutes(30);
        var builder = HarnessAgent.builder()
                .name("studio")
                .workspace(workspace)
                .model(model)
                .stateStore(store)
                .disableFilesystemTools()
                .disableShellTool()
                .disableWebTools()
                .disableToolsConfig()
                .disableDynamicSubagents()
                .disableDefaultWorkspaceSkills()
                .disableDynamicSkills()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableWorkspaceContext()
                .disableAtPathExpansion()
                .disableTranscript()
                .disableToolResultEviction()
                .enableAgentTracingLog(false);
        if (rpc != null && rpc.nativeCompaction() && !rpc.compactionPaused()) {
            // Let the SDK choose the threshold, safe tool-call boundaries and summary prompt.
            // A gateway workspace belongs to one session. Never offload history to a transient file
            // or grant a memory-writing capability as a side effect of summarizing.
            var config = CompactionConfig.builder()
                    .model(new HarnessRpcModel.Summary(rpc))
                    .offloadBeforeCompact(false)
                    .flushBeforeCompact(false);
            if (rpc.harnessTriggerMessages() != null) config.triggerMessages(rpc.harnessTriggerMessages());
            builder.compaction(config.build());
        } else {
            builder.disableCompaction();
        }
        if (rpc != null) builder.sysPrompt(rpc.prompt()).maxIters(rpc.maxIters()).maxRetries(1);
        if (members.isEmpty()) {
            builder.disableSubagents();
        } else {
            builder.fixedSubagents(rpc.team().members().stream()
                    .map(member -> HarnessMember.entry(member, rpc, USER, slot)).toList());
        }
        if (rpc != null && rpc.team().plan()) builder.enableTaskList();
        agent = builder.build();
        // Harness 2.0.5 registers this tool whenever the workspace supplies a message bus.
        agent.getToolkit().removeTool("wait_async_results");
        if (rpc != null) {
            try {
                // The Harness installs companion tools for asynchronous and cross-session work.
                // A Studio turn only exposes synchronous fixed members and the native task list.
                for (var name : List.copyOf(agent.getToolkit().getToolNames()))
                    if (!rpc.team().owns(name)) agent.getToolkit().removeTool(name);
                if (!agent.getToolkit().getToolNames().containsAll(
                        rpc.team().tools().stream().map(t -> t.name()).toList())) throw new SecurityException();
                for (var tool : rpc.tools()) {
                    agent.getToolkit().registerTool(new HarnessRpcModel.ProxyTool(tool, rpc));
                }
            } catch (RuntimeException rejected) {
                agent.close();
                throw rejected;
            }
        }
    }

    @Override
    public String turn(String input) throws Exception {
        var context = RuntimeContext.builder().userId(USER).sessionId(slot)
                .put(AgentSpawnTool.CTX_FORCE_SYNC, true)
                .put(AgentSpawnTool.CTX_FORCE_SYNC_TIMEOUT_SECONDS, 300).build();
        // Keep the subscriber attached while AgentScope delivers its cancellation signal.
        var run = agent.prepareCall(List.of(new UserMessage(input)), context);
        var result = run.stream().single().toFuture();
        try {
            return result.get(timeout.toMillis(), TimeUnit.MILLISECONDS).getTextContent();
        } catch (InterruptedException interrupted) {
            try { run.cancel(); }
            finally { Thread.currentThread().interrupt(); }
            throw interrupted;
        } catch (TimeoutException expired) {
            run.cancel();
            throw expired;
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw failure;
        }
    }

    // AgentScope resolves agent_send from the spawn registry after a cold restore.
    // Never copy activated tool groups, file caches or grants across turns.
    private ToolContextState handles(AgentState state) {
        var clean = ToolContextState.builder().build();
        state.getToolContext().getSpawnRegistry().forEach((key, entry) -> {
            if (!members.contains(entry.agentId())) return;
            var hash = SessionIdUtils.deterministicHash(slot, entry.agentId());
            if (entry.label() != null || entry.depth() != 1 || !key.equals(entry.key())
                    || !key.equals("agent:" + entry.agentId() + ":" + hash)
                    || !("sub-" + hash).equals(entry.sessionId())) throw new SecurityException();
            clean.putSpawnEntry(key, entry);
        });
        return clean;
    }

    @Override
    public ConversationCheckpoint checkpoint() throws IOException {
        var state = store.get(USER, slot, "agent_state", AgentState.class).orElseThrow();
        if (state.isShutdownInterrupted()) throw new IllegalStateException();
        // Tool grants, activated tools and working directories belong to this invocation only.
        var durable = AgentState.builder().userId(USER).sessionId(slot)
                .toolContext(handles(state))
                .context(state.getContext()).summary(state.getSummary())
                .replyId(state.getReplyId()).curIter(state.getCurIter())
                .tasksContext(state.getTasksContext()).planModeContext(state.getPlanModeContext()).build();
        return ConversationCheckpoint.nativeState(RuntimeKind.AGENTSCOPE, (ObjectNode) JSON.readTree(durable.toJson()));
    }

    @Override
    public void restore(ConversationCheckpoint checkpoint) {
        AgentState state = checkpoint.nativeState() == null ? null
                : AgentState.fromJsonString(checkpoint.nativeState().toString());
        List<Msg> messages = state == null
                ? JsonUtils.getJsonCodec().fromJson(checkpoint.history().toString(), new TypeReference<>() {})
                : state.getContext();
        Msg last = messages.get(messages.size() - 1);
        if (store.exists(USER, slot) || messages.get(0).getRole() != MsgRole.USER
                || messages.stream().anyMatch(msg -> msg.getRole() == MsgRole.SYSTEM)
                || last.getRole() != MsgRole.ASSISTANT || !last.getContentBlocks(ToolUseBlock.class).isEmpty()
                || state != null && (state.isShutdownInterrupted() || !USER.equals(state.getUserId()))) {
            throw new IllegalArgumentException("Incomplete Harness turn");
        }
        var restored = AgentState.builder().userId(USER).sessionId(slot).context(messages);
        if (state != null) restored.toolContext(handles(state)).summary(state.getSummary()).tasksContext(state.getTasksContext())
                .planModeContext(state.getPlanModeContext()).curIter(state.getCurIter()).replyId(state.getReplyId());
        store.save(USER, slot, "agent_state", restored.build());
    }

    @Override
    public void close() {
        agent.close();
    }

    void clearTurnState() {
        store.delete(USER, slot);
    }

    private record ControlledModel(Function<List<String>, String> reply) implements Model {
        @Override
        public String getModelName() {
            return "studio-controlled";
        }

        @Override
        public Flux<ChatResponse> stream(
                List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
            if (tools != null && !tools.isEmpty()) {
                throw new IllegalStateException("Controlled session must not expose tools");
            }
            var turns = messages.stream().filter(msg -> msg.getRole() == MsgRole.USER)
                    .map(Msg::getTextContent).toList();
            var text = TextBlock.builder().text(reply.apply(turns)).build();
            return Flux.just(ChatResponse.builder().content(List.of(text)).finishReason("stop").build());
        }
    }
}
