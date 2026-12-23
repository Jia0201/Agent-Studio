package io.agentstudio.sandbox.worker;

import static io.agentstudio.sandbox.worker.SessionConversation.JSON;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentstudio.agent.runtime.spi.RuntimeKind;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.JsonFileAgentStateStore;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/** A single controlled session. The Harness owns the history and supplies it to the model. */
final class HarnessConversation implements Conversation {
    private static final String USER = "studio";
    private final JsonFileAgentStateStore store;
    private final HarnessAgent agent;
    private final String slot;
    private final Duration timeout;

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
                .disableSubagents()
                .disableDefaultWorkspaceSkills()
                .disableDynamicSkills()
                .disableMemoryTools()
                .disableMemoryHooks()
                .disableWorkspaceContext()
                .disableAtPathExpansion()
                .disableTranscript()
                .enableAgentTracingLog(false);
        if (rpc != null && rpc.nativeCompaction() && !rpc.compactionPaused()) {
            // Let the SDK choose the threshold, safe tool-call boundaries and summary prompt.
            // A gateway workspace lasts one turn. Never offload history to a transient file
            // or grant a memory-writing capability as a side effect of summarizing.
            var config = CompactionConfig.builder()
                    .model(new HarnessRpcModel.Summary(rpc))
                    .offloadBeforeCompact(false)
                    .flushBeforeCompact(false);
            if (rpc.harnessTriggerMessages() != null) config.triggerMessages(rpc.harnessTriggerMessages());
            builder.disableToolResultEviction().compaction(config.build());
        } else {
            builder.disableCompaction();
        }
        if (rpc != null) builder.sysPrompt(rpc.prompt()).maxIters(rpc.maxIters()).maxRetries(1);
        agent = builder.build();
        // Harness 2.0.5 registers this tool whenever the workspace supplies a message bus.
        agent.getToolkit().removeTool("wait_async_results");
        if (rpc != null) {
            try {
                if (!agent.getToolkit().getToolNames().isEmpty()) throw new SecurityException();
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
    public String turn(String input) {
        var context = RuntimeContext.builder().userId(USER).sessionId(slot).build();
        return agent.call(input, context).blockOptional(timeout)
                .orElseThrow().getTextContent();
    }

    @Override
    public ConversationCheckpoint checkpoint() throws IOException {
        var state = store.get(USER, slot, "agent_state", AgentState.class).orElseThrow();
        if (state.isShutdownInterrupted()) throw new IllegalStateException();
        // Tool grants, activated tools and working directories belong to this invocation only.
        var durable = AgentState.builder().userId(USER).sessionId(slot)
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
        if (state != null) restored.summary(state.getSummary()).tasksContext(state.getTasksContext())
                .planModeContext(state.getPlanModeContext()).curIter(state.getCurIter()).replyId(state.getReplyId());
        store.save(USER, slot, "agent_state", restored.build());
    }

    @Override
    public void close() {
        agent.close();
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
